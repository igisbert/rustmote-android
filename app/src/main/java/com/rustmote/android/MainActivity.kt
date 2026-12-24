package com.rustmote.android

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var maxRefreshRate = 60f
    private var frameBoostActive = false

    /** Bridge read by the web UI so it does not also download file offers. */
    class RustmoteNative(context: Context) {
        private val appContext = context.applicationContext

        @JavascriptInterface
        fun autoReceive(): Boolean = Prefs.autoReceive(appContext)

        @JavascriptInterface
        fun setAutoReceive(value: Boolean) {
            Prefs.setAutoReceive(appContext, value)
        }

        /** The web UI accepted or dismissed the offer: drop the kept copy. */
        @JavascriptInterface
        fun discardPendingOffer() {
            Prefs.clearPendingOffer(appContext)
            try {
                appContext.getSystemService(NotificationManager::class.java)
                    .cancel(RustmoteService.OFFER_NOTIFICATION_ID)
            } catch (ignored: Exception) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Prefs.isPaired(this)) {
            startActivity(Intent(this, PairActivity::class.java))
            finish()
            return
        }
        requestNotificationsOnce()
        setContentView(R.layout.activity_main)
        findViewById<android.view.View>(R.id.mainRoot).applySystemBarsPadding()
        webView = findViewById(R.id.webView)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
        }
        // Default client: same-view navigation, and SSL errors cancel
        // (onReceivedSslError is intentionally not overridden).
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                dispatchPendingOffer(view)
            }
        }
        // Without this, <input type=file> clicks (the paperclip button in
        // the web UI) silently do nothing in a WebView.
        webView.webChromeClient = object : WebChromeClient() {
            @Suppress("DEPRECATION")
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val callback = filePathCallback ?: return false
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = fileChooserParams?.acceptTypes
                        ?.firstOrNull { it.isNotBlank() } ?: "*/*"
                    putExtra(
                        Intent.EXTRA_ALLOW_MULTIPLE,
                        fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    )
                }
                return try {
                    this@MainActivity.startActivityForResult(intent, REQUEST_FILE_CHOOSER)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }
        // Touchmove events are delivered frame-aligned, so the panel rate
        // sets the touchpad's step cadence. A per-View frame-rate vote only
        // counts while the view redraws (the stationary touchpad barely
        // does), so ask at window level instead: maximum panel rate only
        // while a finger is down, released on lift so LTPO can drop again.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            maxRefreshRate = display?.supportedModes
                ?.maxByOrNull { it.refreshRate }?.refreshRate ?: 60f
            fun setWindowRefreshRate(rate: Float) {
                val attrs = window.attributes
                attrs.preferredRefreshRate = rate
                window.attributes = attrs
            }
            webView.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                        if (!frameBoostActive) {
                            frameBoostActive = true
                            setWindowRefreshRate(maxRefreshRate)
                        }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        if (frameBoostActive) {
                            frameBoostActive = false
                            setWindowRefreshRate(0f)
                        }
                }
                false
            }
        }
        webView.addJavascriptInterface(RustmoteNative(this), "RustmoteNative")

        findViewById<ImageButton>(R.id.gearBtn).setOnClickListener {
            startActivity(Intent(this, PairActivity::class.java))
        }

        loadRemote()
        startServiceSafe()
        // Refresh the PC's display name for the share screen (background).
        Thread { RustmoteService.fetchPcName(applicationContext) }.start()
    }

    override fun onStart() {
        super.onStart()
        RustmoteService.webViewVisible = true
    }

    override fun onStop() {
        RustmoteService.webViewVisible = false
        super.onStop()
    }

    /** Ask once for notification permission (file-offer alerts need it on 13+). */
    private fun requestNotificationsOnce() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            !Prefs.notifRequested(this)
        ) {
            Prefs.setNotifRequested(this)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE_CHOOSER) return
        val callback = fileCallback ?: return
        fileCallback = null
        if (resultCode != RESULT_OK || data == null) {
            callback.onReceiveValue(null)
            return
        }
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris += it }
            }
        } else {
            data.data?.let { uris += it }
        }
        callback.onReceiveValue(uris.toTypedArray())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::webView.isInitialized && Prefs.isPaired(this)) {
            loadRemote()
            startServiceSafe()
        }
    }

    /**
     * An offer that arrived while the web UI was not visible (kept by the
     * service, notified) is re-dispatched to the page when it finishes
     * loading, so tapping the notification body still lands on its popup.
     */
    private fun dispatchPendingOffer(view: WebView) {
        if (Prefs.autoReceive(this)) return
        val pending = Prefs.pendingOffer(this) ?: return
        view.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('rustmote:file_offer',{detail:$pending}))",
            null
        )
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

    companion object {
        private const val REQUEST_FILE_CHOOSER = 100
    }
}
