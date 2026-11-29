package app.tvremote

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {

    private companion object {
        const val START_URL = "https://appassets.androidplatform.net/assets/index.html"
        const val IDLE_DISCONNECT_MS = 15_000L
        const val VOLUME_REPEAT_MS = 80L
    }

    private lateinit var webView: WebView
    private lateinit var bridge: Bridge

    private val handler = Handler(Looper.getMainLooper())
    private val idleDisconnect = Runnable { bridge.client.disconnect() }
    private var lastVolumeAt = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#F2EBDD"))
        setContentView(webView)

        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.setSupportZoom(false)

        bridge = Bridge(webView)
        webView.addJavascriptInterface(bridge, "TVBridge")

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val local = u.scheme == "https" && u.host == WebViewAssetLoader.DEFAULT_DOMAIN
                return !local
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                bridge.pageStarted()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val js = "(function(){try{return window.onNativeBack?window.onNativeBack():false}catch(e){return false}})()"
                webView.evaluateJavascript(js) { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        webView.loadUrl(START_URL)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(idleDisconnect)
        webView.onResume()
        val ip = bridge.client.savedIp()
        if (ip != null) bridge.client.connect(ip)
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        handler.postDelayed(idleDisconnect, IDLE_DISCONNECT_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleDisconnect)
        bridge.client.shutdown()
        webView.removeJavascriptInterface("TVBridge")
        webView.destroy()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val now = System.currentTimeMillis()
                if (now - lastVolumeAt >= VOLUME_REPEAT_MS) {
                    lastVolumeAt = now
                    bridge.client.sendKey(
                        if (code == KeyEvent.KEYCODE_VOLUME_UP) "KEY_VOLUP" else "KEY_VOLDOWN"
                    )
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
