package app.tvremote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposed to the page as `window.TVBridge`.
 * @JavascriptInterface methods run on a WebView background thread, so anything that
 * touches the WebView or the keyboard is posted to the main thread.
 */
class Bridge(private val webView: WebView) : TvClient.Listener {

    val client = TvClient(webView.context, this)

    private val ui = Handler(Looper.getMainLooper())
    private val remembered = LinkedHashMap<String, String>()

    @Volatile
    private var ready = false

    // ---------------------------------------------------------------- JS -> Kotlin

    @JavascriptInterface
    fun ready() {
        ready = true
        val snapshot: List<String> = synchronized(remembered) { remembered.values.toList() }
        for (s in snapshot) push(s)
    }

    @JavascriptInterface
    fun getSettings(): String = client.settingsJson()

    @JavascriptInterface
    fun saveSettings(ip: String, mac: String) = client.saveSettings(ip, mac)

    @JavascriptInterface
    fun connect(ip: String) = client.connect(ip)

    @JavascriptInterface
    fun disconnect() = client.disconnect()

    @JavascriptInterface
    fun sendKey(key: String) = client.sendKey(key)

    @JavascriptInterface
    fun sendText(text: String) = client.sendText(text)

    @JavascriptInterface
    fun endText() = client.endText()

    @JavascriptInterface
    fun launchApp(appId: String, actionType: String) = client.launchApp(appId, actionType)

    @JavascriptInterface
    fun wake() = client.wake()

    @JavascriptInterface
    fun showKeyboard() {
        ui.postDelayed({
            webView.requestFocus()
            val imm = webView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(webView, 0)
        }, 120)
    }

    @JavascriptInterface
    fun hideKeyboard() {
        ui.post {
            val imm = webView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(webView.windowToken, 0)
        }
    }

    @JavascriptInterface
    fun haptic() {
        ui.post { webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
    }

    // ---------------------------------------------------------------- page lifecycle

    /** Called from the UI thread when a page starts loading: JS must call ready() again. */
    fun pageStarted() {
        ready = false
    }

    // ---------------------------------------------------------------- Kotlin -> JS

    private fun emit(o: JSONObject, remember: Boolean) {
        val s = o.toString()
        if (remember) synchronized(remembered) { remembered[o.optString("type")] = s }
        if (ready) push(s)
    }

    private fun push(json: String) {
        val js = "window.onTvEvent&&window.onTvEvent(" + JSONObject.quote(json) + ")"
        ui.post { webView.evaluateJavascript(js, null) }
    }

    override fun onState(state: String, detail: String) {
        emit(JSONObject().put("type", "state").put("state", state).put("detail", detail), true)
    }

    override fun onInfo(name: String, model: String, mac: String) {
        emit(
            JSONObject().put("type", "info").put("name", name).put("model", model).put("mac", mac),
            true
        )
    }

    override fun onIme(state: String) {
        emit(JSONObject().put("type", "ime").put("state", state).put("text", ""), false)
    }

    override fun onApps(apps: List<Pair<String, String>>) {
        val arr = JSONArray()
        for (a in apps) arr.put(JSONObject().put("id", a.first).put("name", a.second))
        emit(JSONObject().put("type", "apps").put("list", arr), true)
    }

    override fun onSent(key: String, ok: Boolean) {
        emit(JSONObject().put("type", "sent").put("key", key).put("ok", ok), false)
    }

    override fun onError(message: String) {
        emit(JSONObject().put("type", "error").put("message", message), false)
    }
}
