package com.rustmote.android

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import org.json.JSONObject
import java.lang.ref.WeakReference

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var loadSpinner: ProgressBar
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var maxRefreshRate = 60f
    private var frameBoostActive = false
    private var pendingCacheClear = false
    private var showingErrorPage = false

    /** Bridge read by the web UI so it does not also download file offers. */
    class RustmoteNative(context: Context) {
        private val appContext = context.applicationContext
        private val activityRef = WeakReference<Activity?>(context as? Activity)

        @JavascriptInterface
        fun autoReceive(): Boolean = Prefs.autoReceive(appContext)

        @JavascriptInterface
        fun setAutoReceive(value: Boolean) {
            Prefs.setAutoReceive(appContext, value)
        }

        /** Error-page buttons (called from the local data: page). */
        @JavascriptInterface
        fun openSettings() {
            val target = activityRef.get() ?: return
            if (target is Activity) {
                target.runOnUiThread {
                    target.startActivity(Intent(target, PairActivity::class.java))
                }
            } else {
                target.startActivity(
                    Intent(target, PairActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        @JavascriptInterface
        fun retryLoad() {
            val main = activityRef.get() as? MainActivity ?: return
            main.runOnUiThread { main.reloadFromErrorPage() }
        }

        /**
         * The web popup accepted the offer: hand the kept pending offer to
         * the native service, which downloads it to MediaStore (WebView
         * cannot materialize blob: downloads). False when nothing pending.
         */
        @JavascriptInterface
        fun receivePendingOffer(): Boolean {
            if (Prefs.pendingOffer(appContext) == null) return false
            return try {
                RustmoteService.startWithAction(
                    appContext, RustmoteService.ACTION_DOWNLOAD_PENDING
                )
                true
            } catch (e: Exception) {
                false
            }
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
        // The web UI now pads its own header/nav with env(safe-area-inset-*),
        // so the root must NOT also pad: that double-counted the status
        // bar and pushed the web header below the native gear. Only the
        // gear's top margin follows the system-bar inset (API 30+).
        val gearBtn = findViewById<ImageButton>(R.id.gearBtn)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val baseTopMargin = (9 * resources.displayMetrics.density).toInt()
            findViewById<View>(R.id.mainRoot).setOnApplyWindowInsetsListener { _, insets ->
                val top = insets.getInsets(WindowInsets.Type.systemBars()).top
                val params = gearBtn.layoutParams as FrameLayout.LayoutParams
                params.topMargin = baseTopMargin + top
                gearBtn.layoutParams = params
                insets
            }
        }
        webView = findViewById(R.id.webView)
        loadSpinner = findViewById(R.id.loadSpinner)
        // The web UI is black: avoid a white flash while the first frame
        // (or a cached shell) is still on its way.
        webView.setBackgroundColor(Color.BLACK)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
        }
        // Default client: same-view navigation, and SSL errors cancel
        // (onReceivedSslError is intentionally not overridden).
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // Never resurrect the spinner for our own error page: its
                // start callback may report the original failing URL and
                // its finish may never arrive. The showingErrorPage flag
                // (set in showErrorPage, cleared in loadRemote) is the
                // reliable signal, not the URL string.
                if (!showingErrorPage && !url.startsWith("data:")) {
                    loadSpinner.visibility = View.VISIBLE
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (pendingCacheClear) {
                    // Deep clear requested from native settings: drop the
                    // service-worker caches, then reload fresh (the page
                    // re-registers the SW and re-caches from the server).
                    pendingCacheClear = false
                    view.evaluateJavascript(DEEP_CLEAR_JS, null)
                    return
                }
                loadSpinner.visibility = View.GONE
                if (showingErrorPage) return
                // A fresh successful load of the remote root drops any
                // error/failed entries from history, so Back cannot land
                // on a blank failed navigation.
                val rootUrl = "${Prefs.baseUrl(this@MainActivity)}/?t=" +
                    Uri.encode(Prefs.token(this@MainActivity))
                if (url == rootUrl) {
                    view.clearHistory()
                }
                dispatchPendingOffer(view)
            }

            // Only the paired PC's origin (and our local error page) may
            // load inside the WebView, where RustmoteNative is exposed.
            // Everything else goes to the user's browser instead.
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url ?: return false
                val scheme = url.scheme
                if (scheme == "data" || scheme == "about") return false
                val base = Uri.parse(Prefs.baseUrl(this@MainActivity))
                fun effectivePort(uri: Uri): Int =
                    if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
                if (scheme == base.scheme && url.host == base.host &&
                    effectivePort(url) == effectivePort(base)
                ) {
                    return false
                }
                try {
                    this@MainActivity.startActivity(Intent(Intent.ACTION_VIEW, url))
                } catch (ignored: Exception) {
                }
                return true
            }

            // Only fires when there is no cached response to show (bad
            // address, cache cleared...). With a cached shell the service
            // worker answers the navigation, so this never runs and the
            // app simply shows its UI with the connection failing inside.
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                if (request.url.toString().startsWith("data:")) return
                showErrorPage(view, (error.description ?: "").toString())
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

        gearBtn.setOnClickListener {
            startActivity(Intent(this, PairActivity::class.java))
        }

        consumeCacheClearRequest()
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
            consumeCacheClearRequest()
            loadRemote()
            startServiceSafe()
        }
    }

    /** "Borrar caché y recargar" in native settings arms this one-shot flag. */
    private fun consumeCacheClearRequest() {
        if (!Prefs.clearWebCache(this)) return
        Prefs.setClearWebCache(this, false)
        webView.clearCache(true)
        pendingCacheClear = true
    }

    fun reloadFromErrorPage() {
        if (Prefs.isPaired(this)) loadRemote()
    }

    /** Local stand-in for Chromium's own (unstylable) network-error page. */
    private fun showErrorPage(view: WebView, description: String) {
        showingErrorPage = true
        loadSpinner.visibility = View.GONE
        val safeDescription = description
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val html = """
            <!doctype html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
            body{margin:0;background:#000;color:#F0F0F0;font-family:sans-serif;
            display:flex;min-height:100vh;align-items:center;justify-content:center;
            text-align:center;padding:24px;box-sizing:border-box}
            .wrap{max-width:420px}
            h1{color:#fff;font-size:22px;margin:0 0 12px}
            p{color:#A1A4A5;font-size:14px;line-height:1.5;margin:0 0 8px}
            .code{font-family:monospace;font-size:12px;color:#6E727A}
            button{display:block;width:100%;min-height:48px;margin:20px auto 0;
            background:#0B0E14;border:1px solid #292D30;border-radius:6px;
            color:#fff;font-size:15px}
            button.secondary{background:transparent;border-color:transparent;color:#A1A4A5}
            </style></head><body><div class="wrap">
            <h1>Sin conexión con el PC</h1>
            <p>Comprueba que la IP y el puerto son correctos, que el móvil está
            en la misma WiFi y que Rustmote está abierto en el PC.</p>
            <p class="code">$safeDescription</p>
            <button onclick="window.RustmoteNative&&RustmoteNative.openSettings()">Ir a ajustes</button>
            <button class="secondary" onclick="window.RustmoteNative&&RustmoteNative.retryLoad()">Reintentar</button>
            </div></body></html>
        """.trimIndent()
        view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        // Hide again once the data: navigation has started/finished:
        // callback order for loads issued from onReceivedError varies.
        view.post { loadSpinner.visibility = View.GONE }
        view.postDelayed({ loadSpinner.visibility = View.GONE }, 300)
    }

    /**
     * An offer that arrived while the web UI was not visible (kept by the
     * service, notified) is re-dispatched to the page when it finishes
     * loading, so tapping the notification body still lands on its popup.
     */
    private fun dispatchPendingOffer(view: WebView) {
        if (Prefs.autoReceive(this)) return
        val pending = Prefs.pendingOffer(this) ?: return
        val quoted = JSONObject.quote(pending)
        view.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('rustmote:file_offer',{detail:JSON.parse($quoted)}))",
            null
        )
    }

    private fun loadRemote() {
        showingErrorPage = false
        loadSpinner.visibility = View.VISIBLE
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
            // Only traverse history within this PC's own pages. Failed or
            // error-page entries (blank documents) must never be landed
            // on: at the remote root, Back minimizes the app instead.
            val list = webView.copyBackForwardList()
            val prevIndex = list.currentIndex - 1
            val prevUrl = if (prevIndex >= 0) {
                list.getItemAtIndex(prevIndex)?.url.orEmpty()
            } else {
                ""
            }
            if (prevUrl.startsWith(Prefs.baseUrl(this))) {
                webView.goBack()
                return
            }
        }
        // Keep the process (and the service) alive; do not finish().
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("RustmoteNative")
            webView.destroy()
        }
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_FILE_CHOOSER = 100

        /** Unregisters the service worker, deletes its rustmote-* caches, reloads. */
        private const val DEEP_CLEAR_JS =
            "(async()=>{try{const rs=navigator.serviceWorker?" +
                "await navigator.serviceWorker.getRegistrations():[];" +
                "await Promise.all(rs.map(r=>r.unregister()));" +
                "if(window.caches){const ks=await caches.keys();" +
                "await Promise.all(ks.filter(k=>k.indexOf('rustmote')===0)" +
                ".map(k=>caches.delete(k)));}}catch(e){}location.reload();})()"
    }
}
