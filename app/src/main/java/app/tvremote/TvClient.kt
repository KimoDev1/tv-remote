package app.tvremote

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TvClient(context: Context, private val listener: Listener) {

    interface Listener {
        fun onState(state: String, detail: String)
        fun onInfo(name: String, model: String, mac: String)
        fun onIme(state: String)
        fun onApps(apps: List<Pair<String, String>>)
        fun onSent(key: String, ok: Boolean)
        fun onError(message: String)
    }

    companion object {
        private const val APP_NAME = "RemoteApp"
        private const val MAX_ATTEMPTS = 8
        private const val WAKE_WINDOW_MS = 30_000L
        private const val WATCHDOG_SECONDS = 45L
        private val KEY_RE = Regex("^KEY_[A-Z0-9_]{1,32}$")
        private val APP_ID_RE = Regex("^[A-Za-z0-9._-]{1,64}$")
        private val TOKEN_RE = Regex("^[0-9A-Za-z]{4,64}$")

        fun isPrivateIp(ip: String): Boolean {
            val p = ip.trim().split('.')
            if (p.size != 4) return false
            val n = IntArray(4)
            for (i in 0 until 4) {
                val v = p[i].toIntOrNull() ?: return false
                if (v !in 0..255) return false
                n[i] = v
            }
            return n[0] == 10 ||
                (n[0] == 172 && n[1] in 16..31) ||
                (n[0] == 192 && n[1] == 168)
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val lock = Any()

    // plain client, used only for GET /api/v2/ on the user's private IP
    private val plain: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    // everything below is guarded by `lock`
    private var ip: String? = null
    private var ws: WebSocket? = null
    private var http: OkHttpClient? = null
    private var httpIp: String? = null
    private var gen = 0
    private var connected = false
    private var wanted = false
    private var secure = true
    private var attempts = 0
    private var wakeUntil = 0L
    private var retryTask: ScheduledFuture<*>? = null
    private var watchdog: ScheduledFuture<*>? = null

    // ---------------------------------------------------------------- settings

    fun savedIp(): String? = prefs.getString("ip", null)?.takeIf { it.isNotBlank() }

    private fun savedMac(): String = prefs.getString("mac", "") ?: ""

    private fun tokenKey(ip: String) = "token_" + ip.replace('.', '_')

    private fun tokenFor(ip: String): String? =
        prefs.getString(tokenKey(ip), null)?.takeIf { TOKEN_RE.matches(it) }

    fun settingsJson(): String {
        val saved = savedIp()
        return JSONObject()
            .put("ip", saved ?: "")
            .put("mac", savedMac())
            .put("hasToken", saved != null && tokenFor(saved) != null)
            .toString()
    }

    fun saveSettings(ip: String, mac: String) {
        val e = prefs.edit()
        val i = ip.trim()
        if (isPrivateIp(i)) e.putString("ip", i)
        val m = mac.trim()
        if (m.isEmpty() || WakeOnLan.isValidMac(m)) e.putString("mac", m.uppercase())
        e.apply()
    }

    // ---------------------------------------------------------------- lifecycle

    private fun bg(block: () -> Unit) {
        try {
            exec.execute(Runnable {
                try {
                    block()
                } catch (e: Exception) {
                    listener.onError("حصل خطأ غير متوقع")
                }
            })
        } catch (e: Exception) {
            // executor already shut down
        }
    }

    fun connect(target: String) {
        val t = target.trim()
        if (!isPrivateIp(t)) {
            listener.onError("العنوان ده مش على شبكة البيت. اكتب IP زي 192.168.1.20")
            listener.onState("offline", "")
            return
        }
        bg {
            synchronized(lock) {
                if (wanted && ip == t && (connected || ws != null)) return@synchronized
                closeLocked()
                ip = t
                wanted = true
                attempts = 0
                secure = true
                wakeUntil = 0L
                openLocked()
            }
        }
    }

    fun disconnect() {
        bg {
            synchronized(lock) {
                wanted = false
                wakeUntil = 0L
                closeLocked()
            }
            listener.onState("offline", "")
        }
    }

    fun shutdown() {
        synchronized(lock) {
            wanted = false
            closeLocked()
        }
        try {
            exec.shutdownNow()
        } catch (e: Exception) {
        }
    }

    fun wake() {
        val mac = savedMac()
        if (!WakeOnLan.isValidMac(mac)) {
            listener.onError("اكتب عنوان MAC بتاع التلفزيون في نافذة الاتصال الأول")
            return
        }
        val target = savedIp()
        bg {
            WakeOnLan.send(mac, target)
            if (target != null && isPrivateIp(target)) {
                synchronized(lock) {
                    closeLocked()
                    ip = target
                    wanted = true
                    attempts = 0
                    secure = true
                    wakeUntil = System.currentTimeMillis() + WAKE_WINDOW_MS
                }
                listener.onState("connecting", "جاري تشغيل التلفزيون…")
                scheduleRetry(2000L)
            }
        }
    }

    // ---------------------------------------------------------------- sending

    private fun sendRaw(json: String): Boolean = synchronized(lock) {
        connected && ws?.send(json) == true
    }

    private fun control(params: JSONObject): String =
        JSONObject().put("method", "ms.remote.control").put("params", params).toString()

    fun sendKey(key: String) {
        if (!KEY_RE.matches(key)) {
            listener.onSent(key.take(40), false)
            return
        }
        val p = JSONObject()
            .put("Cmd", "Click")
            .put("DataOfCmd", key)
            .put("Option", "false")
            .put("TypeOfRemote", "SendRemoteKey")
        listener.onSent(key, sendRaw(control(p)))
    }

    fun sendText(text: String) {
        val t = if (text.length > 500) text.substring(0, 500) else text
        val b64 = Base64.encodeToString(t.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val p = JSONObject()
            .put("Cmd", b64)
            .put("DataOfCmd", "base64")
            .put("TypeOfRemote", "SendInputString")
        listener.onSent("TEXT", sendRaw(control(p)))
    }

    fun endText() {
        val p = JSONObject().put("TypeOfRemote", "SendInputEnd")
        listener.onSent("TEXT_END", sendRaw(control(p)))
    }

    fun launchApp(appId: String, actionType: String) {
        if (!APP_ID_RE.matches(appId)) {
            listener.onSent("LAUNCH_APP", false)
            return
        }
        val type = if (actionType == "NATIVE_LAUNCH") "NATIVE_LAUNCH" else "DEEP_LINK"
        val data = JSONObject()
            .put("action_type", type)
            .put("appId", appId)
            .put("metaTag", "")
        val params = JSONObject()
            .put("event", "ed.apps.launch")
            .put("to", "host")
            .put("data", data)
        val msg = JSONObject().put("method", "ms.channel.emit").put("params", params).toString()
        listener.onSent("LAUNCH_APP", sendRaw(msg))
    }

    private fun requestApps() {
        val params = JSONObject()
            .put("event", "ed.installedApp.get")
            .put("to", "host")
            .put("data", "")
        sendRaw(JSONObject().put("method", "ms.channel.emit").put("params", params).toString())
    }

    // ---------------------------------------------------------------- connection

    private fun clientFor(ip: String): OkHttpClient {
        val cached = http
        if (cached != null && httpIp == ip) return cached
        // The TV uses a self-signed certificate. This client trusts it, but only
        // for the exact IP the user typed (private ranges only) and is never used
        // for anything else.
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf<X509Certificate>()
        }
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        val built = OkHttpClient.Builder()
            .sslSocketFactory(sc.socketFactory, tm)
            .hostnameVerifier { host, _ -> host == ip }
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        http = built
        httpIp = ip
        return built
    }

    /** Caller must hold `lock`. */
    private fun openLocked() {
        val target = ip ?: return
        val myGen = ++gen
        val token = tokenFor(target)
        val name = Base64.encodeToString(APP_NAME.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val url = if (secure) {
            "wss://$target:8002/api/v2/channels/samsung.remote.control?name=$name" +
                (if (token != null) "&token=$token" else "")
        } else {
            "ws://$target:8001/api/v2/channels/samsung.remote.control?name=$name"
        }
        listener.onState(
            "connecting",
            if (token == null) "اقبل الطلب على شاشة التلفزيون" else ""
        )
        ws = clientFor(target).newWebSocket(Request.Builder().url(url).build(), Socket(myGen))
        watchdog?.cancel(false)
        watchdog = exec.schedule(Runnable {
            synchronized(lock) {
                if (gen == myGen && !connected) ws?.cancel()
            }
        }, WATCHDOG_SECONDS, TimeUnit.SECONDS)
    }

    /** Caller must hold `lock`. */
    private fun closeLocked() {
        gen++
        retryTask?.cancel(false)
        retryTask = null
        watchdog?.cancel(false)
        watchdog = null
        val s = ws
        ws = null
        connected = false
        try {
            s?.cancel()
        } catch (e: Exception) {
        }
    }

    private fun scheduleRetry(delayMs: Long) {
        try {
            synchronized(lock) {
                retryTask?.cancel(false)
                retryTask = exec.schedule(Runnable {
                    try {
                        synchronized(lock) {
                            if (wanted && ws == null && !connected) openLocked()
                        }
                    } catch (e: Exception) {
                        listener.onError("فشل الاتصال")
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            // executor shut down
        }
    }

    private fun lost(g: Int, detail: String) {
        var emitOffline = false
        var retryIn = -1L
        synchronized(lock) {
            if (g != gen) return
            ws = null
            val was = connected
            connected = false
            watchdog?.cancel(false)
            if (!wanted) return
            attempts++
            val waking = System.currentTimeMillis() < wakeUntil
            if (!was) secure = !secure
            retryIn = when {
                waking -> 2000L
                attempts > MAX_ATTEMPTS -> -1L
                else -> minOf(15000L, 1000L shl minOf(attempts - 1, 4))
            }
            if (retryIn < 0) wanted = false
            emitOffline = was || retryIn < 0
        }
        if (emitOffline) listener.onState("offline", detail)
        if (retryIn >= 0) scheduleRetry(retryIn)
    }

    private inner class Socket(private val g: Int) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) {
                if (g != gen) return
            }
            handle(g, text)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            lost(g, "اتقفل الاتصال بالتلفزيون")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            lost(g, "التلفزيون مش بيرد")
        }
    }

    // ---------------------------------------------------------------- incoming

    private fun handle(g: Int, text: String) {
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        when (o.optString("event")) {
            "ms.channel.connect" -> onConnected(g, o)
            "ms.channel.unauthorized" -> onUnauthorized(g)
            "ms.channel.timeOut" -> onTimeout(g)
            "ms.error" -> {
                val msg = o.optJSONObject("data")?.optString("message").orEmpty()
                listener.onError(if (msg.isNotEmpty() && msg != "null") msg else "التلفزيون رجّع خطأ")
            }
            "ms.remote.imeStart" -> listener.onIme("start")
            "ms.remote.imeUpdate" -> listener.onIme("update")
            "ms.remote.imeEnd" -> listener.onIme("end")
            "ed.installedApp.get" -> parseApps(o)
        }
    }

    private fun onConnected(g: Int, o: JSONObject) {
        val tok = o.optJSONObject("data")?.optString("token").orEmpty()
        var target: String? = null
        synchronized(lock) {
            if (g != gen) return
            connected = true
            attempts = 0
            wakeUntil = 0L
            watchdog?.cancel(false)
            target = ip
            val t = target
            if (t != null && tok != "null" && TOKEN_RE.matches(tok)) {
                prefs.edit().putString(tokenKey(t), tok).apply()
            }
        }
        listener.onState("connected", "")
        target?.let { fetchInfo(it) }
        requestApps()
    }

    private fun onUnauthorized(g: Int) {
        var retry = false
        synchronized(lock) {
            if (g != gen) return
            val cur = ip ?: return
            if (tokenFor(cur) != null) {
                // stale token: forget it and ask the TV again
                prefs.edit().remove(tokenKey(cur)).apply()
                retry = true
            } else {
                wanted = false
            }
            gen++
            val s = ws
            ws = null
            connected = false
            try {
                s?.cancel()
            } catch (e: Exception) {
            }
        }
        if (retry) {
            listener.onState("connecting", "اقبل الطلب على شاشة التلفزيون")
            scheduleRetry(300L)
        } else {
            listener.onState("offline", "التلفزيون رفض طلب الاتصال")
        }
    }

    private fun onTimeout(g: Int) {
        synchronized(lock) {
            if (g != gen) return
            wanted = false
            closeLocked()
        }
        listener.onState("offline", "انتهت مهلة قبول الطلب على التلفزيون")
    }

    private fun parseApps(o: JSONObject) {
        val arr = o.optJSONObject("data")?.optJSONArray("data") ?: return
        val list = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val id = a.optString("appId")
            if (!APP_ID_RE.matches(id)) continue
            val name = a.optString("name")
            list.add(Pair(id, if (name.isNotEmpty() && name != "null") name else id))
        }
        if (list.isNotEmpty()) listener.onApps(list)
    }

    private fun fetchInfo(target: String) {
        bg {
            val req = Request.Builder().url("http://$target:8001/api/v2/").build()
            val body = plain.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            } ?: return@bg
            val dev = JSONObject(body).optJSONObject("device") ?: return@bg
            val name = dev.optString("name")
            var model = dev.optString("modelName")
            if (model.isEmpty()) model = dev.optString("model")
            var mac = dev.optString("wifiMac")
            if (mac.isEmpty()) mac = dev.optString("WifiMac")
            if (WakeOnLan.isValidMac(mac) && savedMac().isEmpty()) {
                prefs.edit().putString("mac", mac.uppercase()).apply()
            } else if (!WakeOnLan.isValidMac(mac)) {
                mac = ""
            }
            listener.onInfo(name, model, mac)
        }
    }
}
