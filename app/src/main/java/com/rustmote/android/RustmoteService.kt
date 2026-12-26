package com.rustmote.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Permanent WebSocket while on WiFi (foreground service). On mobile data it
 * stays completely idle: no scans, no retries until a WiFi network appears.
 */
class RustmoteService : Service() {

    @Volatile private var destroyed = false
    private val stateLock = Object()
    private val wifiNetworks: MutableSet<Network> =
        Collections.synchronizedSet(mutableSetOf())
    @Volatile private var socketClosed = true
    @Volatile private var lastPongAt = 0L
    @Volatile private var reconnectRequested = false
    private val backoffMs = AtomicLong(2_000L)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var currentCall: Call? = null

    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var connectStarted = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloads = Executors.newSingleThreadExecutor()
    private val notificationManager: NotificationManager
        get() = getSystemService(NotificationManager::class.java)

    // Single keepalive: the app-level JSON ping in connectLoop (it also
    // proves the server's message loop is alive). No OkHttp pingInterval.
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun hasWifi(): Boolean = wifiNetworks.isNotEmpty()

    private fun signalStateChanged() {
        synchronized(stateLock) { stateLock.notifyAll() }
    }

    private fun executeGuarded(task: () -> Unit) {
        if (destroyed || downloads.isShutdown) return
        try {
            downloads.execute(task)
        } catch (ignored: RejectedExecutionException) {
        }
    }

    /** Interruptible-by-signal wait: returns early when state changes. */
    private fun waitInterruptibly(ms: Long) {
        if (ms <= 0) return
        synchronized(stateLock) {
            try {
                stateLock.wait(ms)
            } catch (ignored: InterruptedException) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // The foreground-service notification is unavoidable while the
            // service runs; keep it as unobtrusive as the platform allows.
            try {
                notificationManager.deleteNotificationChannel("rustmote")
            } catch (ignored: Exception) {
            }
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_MIN
            )
            notificationManager.createNotificationChannel(channel)
            val offers = NotificationChannel(
                OFFER_CHANNEL_ID, "Ofertas de archivos",
                NotificationManager.IMPORTANCE_HIGH
            )
            notificationManager.createNotificationChannel(offers)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Prefs.isPaired(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundWith(waitingText())
        if (intent?.action == ACTION_DOWNLOAD_PENDING) {
            try {
                notificationManager.cancel(OFFER_NOTIFICATION_ID)
            } catch (ignored: Exception) {
            }
            Prefs.pendingOffer(this)?.let { pending ->
                Prefs.clearPendingOffer(this)
                executeGuarded { downloadOffer(JSONObject(pending)) }
            }
        }
        if (intent?.action == ACTION_RECONNECT) {
            reconnectRequested = true
            socket?.cancel()
            currentCall?.cancel()
        }
        if (!connectStarted) {
            connectStarted = true
            registerWifiCallback()
            Thread {
                try {
                    connectLoop()
                } catch (e: Exception) {
                    // Never let the connection thread kill the whole process
                    // (the WebView remote must keep working on its own).
                    updateNotification(waitingText())
                } finally {
                    // Allow a later onStartCommand to restart the loop if
                    // this thread ever dies (e.g. after a settings fix).
                    connectStarted = false
                    signalStateChanged()
                }
            }.start()
        }
        signalStateChanged()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        synchronized(stateLock) {
            wifiNetworks.clear()
            stateLock.notifyAll()
        }
        socket?.cancel()
        currentCall?.cancel()
        downloads.shutdownNow()
        callback?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (ignored: Exception) {
            }
        }
        super.onDestroy()
    }

    // ── WiFi gating ──

    private fun registerWifiCallback() {
        val manager = getSystemService(ConnectivityManager::class.java)
        try {
            for (network in manager.allNetworks) {
                val caps = manager.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    synchronized(stateLock) { wifiNetworks.add(network) }
                }
            }
        } catch (ignored: Exception) {
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(stateLock) {
                    wifiNetworks.add(network)
                    stateLock.notifyAll()
                }
            }

            override fun onLost(network: Network) {
                // AP band/roamer switches deliver onAvailable(new) before
                // onLost(old): only tear down when no Wi-Fi remains.
                val noneLeft = synchronized(stateLock) {
                    wifiNetworks.remove(network)
                    stateLock.notifyAll()
                    wifiNetworks.isEmpty()
                }
                if (noneLeft) {
                    socket?.cancel()
                    currentCall?.cancel()
                }
            }
        }
        callback = cb
        try {
            manager.registerNetworkCallback(request, cb)
        } catch (e: Exception) {
            // No network callback available; loop stays idle.
        }
    }

    // ── Connection loop: backoff 2s → 60s, only while WiFi is present ──

    private fun connectLoop() {
        fun advanceBackoff() {
            backoffMs.updateAndGet { current -> (current * 2).coerceAtMost(60_000L) }
        }
        fun consumeReconnect(): Boolean {
            val was = reconnectRequested
            if (was) {
                reconnectRequested = false
                backoffMs.set(2_000L)
            }
            return was
        }
        while (!destroyed) {
            // Idle until paired and on Wi-Fi; callbacks signal stateLock.
            synchronized(stateLock) {
                while (!destroyed &&
                    !(Prefs.isPaired(this@RustmoteService) && hasWifi())
                ) {
                    try {
                        stateLock.wait()
                    } catch (ignored: InterruptedException) {
                    }
                }
            }
            if (destroyed) break
            consumeReconnect()
            socketClosed = false
            lastPongAt = System.currentTimeMillis()
            val baseHttp = Prefs.baseUrl(this).toHttpUrlOrNull()
            if (baseHttp == null) {
                // Malformed saved pairing: wait out the backoff
                // (signal-interruptible) and retry; fixing settings signals.
                waitInterruptibly(backoffMs.get())
                if (!consumeReconnect() && !destroyed && hasWifi() &&
                    Prefs.isPaired(this)
                ) {
                    advanceBackoff()
                }
                continue
            }
            // Keep the http/https scheme here: HttpUrl.Builder rejects
            // ws/wss, and newWebSocket upgrades an http(s) request anyway.
            val wsUrl = baseHttp.newBuilder()
                .addPathSegment("ws")
                .addQueryParameter("t", Prefs.token(this))
                .build()
            val request = Request.Builder().url(wsUrl).build()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastPongAt = System.currentTimeMillis()
                    backoffMs.set(2_000L)
                    updateNotification("Conectado a ${Prefs.host(this@RustmoteService)}")
                    executeGuarded { fetchPcName(this@RustmoteService) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val message = try {
                        JSONObject(text)
                    } catch (e: Exception) {
                        return
                    }
                    when (message.optString("t")) {
                        "pong" -> lastPongAt = System.currentTimeMillis()
                        "file_offer" -> {
                            // Auto-receive on: download in the background.
                            // Off: the visible web UI shows its popup; when it
                            // is not visible we keep the offer and notify with
                            // a "Recibir todo" action instead of losing it.
                            if (Prefs.autoReceive(this@RustmoteService)) {
                                Prefs.clearPendingOffer(this@RustmoteService)
                                executeGuarded { downloadOffer(message) }
                            } else {
                                // Always keep it: if the user later opens the
                                // app (e.g. tapping the notification body),
                                // MainActivity re-dispatches it to the web UI.
                                Prefs.savePendingOffer(this@RustmoteService, message.toString())
                                if (!webViewVisible) notifyOffer(message)
                            }
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    socketClosed = true
                    signalStateChanged()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    socketClosed = true
                    signalStateChanged()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    socketClosed = true
                    signalStateChanged()
                }
            }
            socket = wsClient.newWebSocket(request, listener)

            // Connected: sleep until the next ping deadline or a state
            // change (socket closed, Wi-Fi lost, reconnect requested).
            // Single keepalive: this JSON ping doubles as zombie check.
            var nextPingAt = System.currentTimeMillis() + 60_000L
            while (!destroyed && hasWifi() && !socketClosed && !reconnectRequested) {
                val waitMs = (nextPingAt - System.currentTimeMillis()).coerceAtLeast(0L)
                if (waitMs > 0) {
                    synchronized(stateLock) {
                        if (!destroyed && hasWifi() && !socketClosed &&
                            !reconnectRequested
                        ) {
                            try {
                                stateLock.wait(waitMs)
                            } catch (ignored: InterruptedException) {
                            }
                        }
                    }
                }
                if (destroyed || !hasWifi() || socketClosed || reconnectRequested) break
                val now = System.currentTimeMillis()
                if (now >= nextPingAt) {
                    if (now - lastPongAt > 90_000L) {
                        socket?.cancel()
                        break
                    }
                    socket?.send("{\"t\":\"ping\"}")
                    nextPingAt = now + 60_000L
                }
            }
            socket?.cancel()
            socket = null

            if (!destroyed && hasWifi() && Prefs.isPaired(this)) {
                updateNotification(waitingText())
                if (!consumeReconnect()) {
                    waitInterruptibly(backoffMs.get())
                    if (!consumeReconnect() && !destroyed && hasWifi() &&
                        Prefs.isPaired(this)
                    ) {
                        advanceBackoff()
                    }
                }
            }
        }
    }

    // ── Downloads (PC → phone): everything to Downloads/Rustmote ──

    private fun downloadOffer(offer: JSONObject) {
        val id = offer.optString("id")
        val files: JSONArray = offer.optJSONArray("files") ?: return
        if (id.isBlank() || files.length() == 0) return

        val totalBytes = (0 until files.length()).sumOf { i ->
            files.optJSONObject(i)?.optLong("size", 0L) ?: 0L
        }
        var receivedBytes = 0L
        var failed = 0
        var lastProgressAt = 0L
        var firstOpenUri: Uri? = null
        var firstOpenMime: String? = null

        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val index = file.optInt("index", i)
            val name = sanitize(file.optString("name"))
            if (name == null) {
                failed++
                continue
            }
            updateNotificationProgress(
                "Recibiendo ${i + 1}/${files.length()}: $name",
                if (totalBytes > 0) (receivedBytes * 100 / totalBytes).toInt() else -1
            )
            val result = downloadOne(id, index, name) { written ->
                receivedBytes += written
                val now = System.currentTimeMillis()
                if (now - lastProgressAt >= 1_000) {
                    lastProgressAt = now
                    updateNotificationProgress(
                        "Recibiendo ${i + 1}/${files.length()}: $name",
                        if (totalBytes > 0) (receivedBytes * 100 / totalBytes).toInt() else -1
                    )
                }
            }
            if (!result.success) {
                failed++
            } else if (firstOpenUri == null && result.uri != null) {
                firstOpenUri = result.uri
                firstOpenMime = mimeFromName(name)
            }
        }

        val done = files.length() - failed
        updateNotification(
            if (failed == 0) "Recibidos $done archivo(s) ✓"
            else "Error al recibir ($failed de ${files.length()})"
        )
        // Audible arrival notice on the HIGH-importance offers channel; the
        // persistent (MIN) notification above is silent by design.
        notifyReceived(done, files.length(), failed, firstOpenUri, firstOpenMime)
        mainHandler.postDelayed({
            updateNotification(
                if (!socketClosed) "Conectado a ${Prefs.host(this)}" else waitingText()
            )
        }, 4_000)
    }

    private data class DownloadResult(val success: Boolean, val uri: Uri?)

    private fun downloadOne(
        sessionId: String, index: Int, name: String, onProgress: (Long) -> Unit
    ): DownloadResult {
        val base = Prefs.baseUrl(this).toHttpUrlOrNull()
            ?: return DownloadResult(false, null)
        val url = base.newBuilder()
            .addPathSegments("api/files/$sessionId/$index")
            .addQueryParameter("t", Prefs.token(this))
            .build()
            .toString()
        val call = httpClient.newCall(Request.Builder().url(url).get().build())
        currentCall = call
        var pendingUri: Uri? = null
        var targetFile: File? = null
        var success = false
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) return DownloadResult(false, null)
                val body = response.body ?: return DownloadResult(false, null)
                val mime = mimeFromName(name)
                val dest = createDest(name, mime)
                pendingUri = dest.first
                targetFile = dest.second
                val out: OutputStream = when {
                    pendingUri != null ->
                        contentResolver.openOutputStream(pendingUri!!)
                            ?: throw IOException("MediaStore sin salida")
                    targetFile != null -> FileOutputStream(targetFile!!)
                    else -> throw IOException("Sin destino")
                }
                out.use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            onProgress(read.toLong())
                        }
                        output.flush()
                    }
                }
                success = true
            }
        } catch (e: Exception) {
            success = false
        } finally {
            currentCall = null
        }
        finishDest(pendingUri, targetFile, success)
        return DownloadResult(success, if (success) pendingUri else null)
    }

    /** Returns (MediaStore uri, file) — exactly one non-null. Requires API 29+ for Downloads. */
    private fun createDest(name: String, mime: String): Pair<Uri?, File?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection =
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueDisplayName(collection, name))
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/Rustmote"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(collection, values)
                ?: throw IOException("MediaStore rechazó la inserción")
            return uri to null
        }
        // API 26–28 fallback: app-private Downloads dir (no permission needed).
        val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "Rustmote")
        dir.mkdirs()
        val file = File(dir, uniqueFileName(dir, name))
        return null to file
    }

    private fun finishDest(uri: Uri?, file: File?, success: Boolean) {
        if (uri != null) {
            if (success) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                try {
                    contentResolver.update(uri, values, null, null)
                } catch (ignored: Exception) {
                }
            } else {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (ignored: Exception) {
                }
            }
        } else if (file != null && !success) {
            file.delete()
        }
    }

    private fun uniqueDisplayName(collection: Uri, name: String): String {
        val (stem, ext) = splitName(name)
        var candidate = name
        var n = 1
        while (displayNameExists(collection, candidate)) {
            candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
            n++
        }
        return candidate
    }

    private fun displayNameExists(collection: Uri, name: String): Boolean {
        return try {
            contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(name), null
            )?.use { it.moveToFirst() } ?: false
        } catch (e: Exception) {
            false
        }
    }

    private fun uniqueFileName(dir: File, name: String): String {
        val (stem, ext) = splitName(name)
        var candidate = name
        var n = 1
        while (File(dir, candidate).exists()) {
            candidate = if (ext.isEmpty()) "$stem ($n)" else "$stem ($n).$ext"
            n++
        }
        return candidate
    }

    private fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            name.substring(0, dot) to name.substring(dot + 1)
        } else {
            name to ""
        }
    }

    // ── Notifications ──

    private fun waitingText(): String =
        if (hasWifi()) "Esperando al PC" else "Esperando al PC (sin WiFi)"

    private fun startForegroundWith(text: String) {
        val notification = buildNotification(text, -1)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Type not allowed on this build: plain FGS start.
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (ignored: Exception) {
            }
        }
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_rustmote)
            .setContentTitle("Rustmote")
            .setContentText(text)
            .setContentIntent(openAppPendingIntent(OPEN_APP_REQUEST_CODE))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setShowWhen(false)
            .apply {
                if (percent >= 0) setProgress(100, percent.coerceIn(0, 100), false)
            }
            .build()
    }

    private fun updateNotification(text: String) {
        if (destroyed) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(text, -1))
        } catch (ignored: Exception) {
        }
    }

    private fun openAppPendingIntent(requestCode: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Offer arrived while the web UI was not visible: keep it and notify. */
    private fun notifyOffer(offer: JSONObject) {
        try {
            Prefs.savePendingOffer(this, offer.toString())
            val files = offer.optJSONArray("files")
            val count = files?.length() ?: 0
            val names = mutableListOf<String>()
            if (files != null) {
                for (i in 0 until files.length()) {
                    val name = files.optJSONObject(i)?.optString("name").orEmpty()
                    if (name.isNotBlank()) names += name
                }
            }
            val from = offer.optString("from").trim().ifBlank { "Tu ordenador" }
            val text = if (count == 1) {
                "$from quiere enviarte 1 archivo"
            } else {
                "$from quiere enviarte $count archivos"
            }
            val downloadIntent = PendingIntent.getForegroundService(
                this, DOWNLOAD_REQUEST_CODE,
                Intent(this, RustmoteService::class.java).setAction(ACTION_DOWNLOAD_PENDING),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, OFFER_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            @Suppress("DEPRECATION")
            val notification = builder
                .setSmallIcon(R.drawable.ic_stat_rustmote)
                .setContentTitle("Rustmote")
                .setContentText(text)
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        if (names.isEmpty()) text else text + "\n" + names.joinToString("\n")
                    )
                )
                .setContentIntent(openAppPendingIntent(OPEN_APP_REQUEST_CODE))
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_rustmote),
                        "Recibir todo",
                        downloadIntent
                    ).build()
                )
                .setAutoCancel(true)
                .build()
            notificationManager.notify(OFFER_NOTIFICATION_ID, notification)
        } catch (ignored: Exception) {
        }
    }

    /**
     * Completion notice the user actually hears (HIGH channel, auto-cancel).
     * Body tap opens the first received file when we have a viewable
     * content URI for it; an "Abrir app" action stays as the alternative.
     */
    private fun notifyReceived(
        done: Int,
        total: Int,
        failed: Int,
        openUri: Uri?,
        openMime: String?
    ) {
        try {
            val text = if (failed == 0) {
                "Recibidos $done archivo(s) ✓"
            } else {
                "Error al recibir ($failed de $total)"
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, OFFER_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val canOpenFile = failed == 0 && openUri != null &&
                !openMime.isNullOrBlank() && openMime != "application/octet-stream"
            if (canOpenFile) {
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(openUri, openMime)
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }
                val viewPendingIntent = PendingIntent.getActivity(
                    this, VIEW_FILE_REQUEST_CODE, viewIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.setContentIntent(viewPendingIntent)
                builder.addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_rustmote),
                        "Abrir app",
                        openAppPendingIntent(OPEN_APP_REQUEST_CODE)
                    ).build()
                )
            } else {
                builder.setContentIntent(openAppPendingIntent(OPEN_APP_REQUEST_CODE))
            }
            val notification = builder
                .setSmallIcon(R.drawable.ic_stat_rustmote)
                .setContentTitle("Rustmote")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            notificationManager.notify(OFFER_NOTIFICATION_ID, notification)
        } catch (ignored: Exception) {
        }
    }

    private fun updateNotificationProgress(text: String, percent: Int) {
        if (destroyed) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(text, percent))
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "rustmote_fg"
        private const val NOTIFICATION_ID = 1001
        private const val OFFER_CHANNEL_ID = "file_offers"
        const val OFFER_NOTIFICATION_ID = 1002
        private const val OPEN_APP_REQUEST_CODE = 3001
        private const val DOWNLOAD_REQUEST_CODE = 3002
        private const val VIEW_FILE_REQUEST_CODE = 3003
        const val ACTION_DOWNLOAD_PENDING = "com.rustmote.android.ACTION_DOWNLOAD_PENDING"
        const val ACTION_RECONNECT = "com.rustmote.android.ACTION_RECONNECT"

        /** True while MainActivity (the WebView) is started; the web popup
         *  owns file offers then, so the service must not also notify. */
        @Volatile
        var webViewVisible = false

        /** Mirror of the PC sanitizer: last segment only, no controls/reserved chars. */
        fun sanitize(raw: String): String? {
            val name = raw.trim().replace('\\', '/').substringAfterLast('/').trim()
            if (name.isEmpty() || name == "." || name == "..") return null
            if (name.any { it.isISOControl() || it in "<>:\"|?*" }) return null
            return name
        }

        fun mimeFromName(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }

        private val pcNameClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build()
        }

        /**
         * Learns the PC's name from GET /api/screen-info ("name" field,
         * may be absent). Same base URL/token as the pairing; certificate
         * validation stays at platform defaults (user-installed Rustmote CA
         * is trusted via network_security_config). Call from a background
         * thread/executor only.
         */
        fun fetchPcName(context: Context) {
            try {
                if (!Prefs.isPaired(context)) return
                val url = "${Prefs.baseUrl(context)}/api/screen-info?t=${Uri.encode(Prefs.token(context))}"
                val request = Request.Builder().url(url).get().build()
                pcNameClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    val name = JSONObject(body).optString("name").trim()
                    if (name.isNotEmpty()) Prefs.setPcName(context, name)
                }
            } catch (ignored: Exception) {
                // Old server build without "name" (or PC unreachable): keep
                // whatever we already had.
            }
        }

        /** Lets MainActivity/BootReceiver start the service uniformly. */
        fun start(context: Context) {
            startWithAction(context, null)
        }

        fun startWithAction(context: Context, action: String?) {
            val intent = Intent(context, RustmoteService::class.java)
            if (action != null) intent.action = action
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
