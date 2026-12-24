package com.rustmote.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button

class MainActivity : Activity() {

    private lateinit var webView: WebView

    /** Bridge read by the web UI so it does not also download file offers. */
    class RustmoteNative(context: Context) {
        private val appContext = context.applicationContext

        @JavascriptInterface
        fun autoReceive(): Boolean = Prefs.autoReceive(appContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.isPaired(this)) {
            startActivity(Intent(this, PairActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
        }
        // Default client: same-view navigation, and SSL errors cancel
        // (onReceivedSslError is intentionally not overridden).
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(RustmoteNative(this), "RustmoteNative")

        findViewById<Button>(R.id.gearBtn).setOnClickListener {
            startActivity(Intent(this, PairActivity::class.java))
        }

        loadRemote()
        startServiceSafe()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::webView.isInitialized && Prefs.isPaired(this)) {
            loadRemote()
            startServiceSafe()
        }
    }

    private fun loadRemote() {
        val url = "${Prefs.baseUrl(this)}/?t=${Uri.encode(Prefs.token(this))}"
        webView.loadUrl(url)
    }

    private fun startServiceSafe() {
        try {
            RustmoteService.start(this)
        } catch (e: Exception) {
            // OEMs may reject background FGS starts; MainActivity is foreground
            // here, but never let that break the remote itself.
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            // Keep the process (and the service) alive; do not finish().
            moveTaskToBack(true)
        }
    }
}
