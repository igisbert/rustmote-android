package com.rustmote.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

class ShareActivity : Activity() {

    private data class ShareItem(val uri: Uri, val name: String, val size: Long)

    private class RowHolder(val name: TextView, val size: TextView)

    private lateinit var statusText: TextView
    private lateinit var sendBtn: Button
    private val items = mutableListOf<ShareItem>()
    private var skippedInvalid = 0

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)
        findViewById<View>(R.id.shareRoot).applySystemBarsPadding()
        statusText = findViewById(R.id.statusText)
        sendBtn = findViewById(R.id.sendBtn)

        val pcName = Prefs.pcName(this)
        if (pcName.isNotBlank()) {
            findViewById<TextView>(R.id.shareTitle).text = "Enviar a $pcName"
        }

        collectItems()
        findViewById<ListView>(R.id.fileList).adapter =
            object : ArrayAdapter<ShareItem>(this, R.layout.share_item, items.toList()) {
                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: ViewGroup
                ): View {
                    val holder: RowHolder
                    val row: View
                    if (convertView == null) {
                        row = LayoutInflater.from(this@ShareActivity)
                            .inflate(R.layout.share_item, parent, false)
                        holder = RowHolder(
                            row.findViewById(R.id.nameText),
                            row.findViewById(R.id.sizeText)
                        )
                        row.tag = holder
                    } else {
                        row = convertView
                        holder = row.tag as RowHolder
                    }
                    val item = getItem(position)!!
                    holder.name.text = item.name
                    holder.size.text = formatSize(item.size)
                    return row
                }
            }

        if (!Prefs.isPaired(this)) {
            statusText.text = "Primero abre Rustmote y empareja el PC."
            sendBtn.isEnabled = false
        } else if (items.isEmpty()) {
            statusText.text = if (skippedInvalid > 0) {
                "Este contenido no trae archivos válidos para enviar."
            } else {
                "Este contenido no trae archivos para enviar."
            }
            sendBtn.isEnabled = false
        } else {
            val destination = if (pcName.isNotBlank()) "a $pcName" else "al PC"
            statusText.text = "${items.size} archivo(s) listos para enviar $destination." +
                if (skippedInvalid > 0) {
                    " ($skippedInvalid omitido(s) por no válido(s))."
                } else {
                    ""
                }
        }

        sendBtn.setOnClickListener {
            sendBtn.isEnabled = false
            Thread { uploadAll() }.start()
        }
    }

    private fun collectItems() {
        skippedInvalid = 0
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND_MULTIPLE -> intent.getUris()
            else -> listOfNotNull(intent?.getSingleUri())
        }
        for (uri in uris) {
            if (!isAllowedShareUri(uri)) {
                skippedInvalid++
                continue
            }
            val (name, size) = describe(uri)
            items += ShareItem(uri, name, size)
        }
    }

    /**
     * Only content:// URIs from other apps. This activity is exported, so
     * never let a caller hand us file:// paths into our own private data
     * (e.g. shared_prefs with the pairing token) to exfiltrate to the PC.
     */
    private fun isAllowedShareUri(uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        if (uri.authority == packageName) return false
        val path = uri.path ?: return false
        if (path.contains("/shared_prefs/")) return false
        val roots = listOfNotNull(
            applicationInfo.dataDir,
            filesDir.absolutePath,
            cacheDir.absolutePath
        )
        return roots.none { root -> path == root || path.startsWith("$root/") }
    }

    @Suppress("DEPRECATION")
    private fun android.content.Intent.getSingleUri(): Uri? =
        getParcelableExtra<Uri>(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun android.content.Intent.getUris(): List<Uri> =
        getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()

    private fun describe(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0)
                    if (!cursor.isNull(1)) size = cursor.getLong(1)
                }
            }
        } catch (e: Exception) {
            // Fall through to Uri-derived name.
        }
        return (name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment ?: "archivo") to size
    }

    private fun uploadAll() {
        val base = Prefs.baseUrl(this).toHttpUrlOrNull()
        if (base == null) {
            fail("Error: la dirección del PC no es válida.")
            return
        }
        val url = base.newBuilder()
            .addPathSegments("api/files/receive")
            .addQueryParameter("t", Prefs.token(this))
            .build()

        // Snapshot: completed items are removed from `items` as we go, so
        // a recreated activity cannot re-send what already arrived.
        val snapshot = items.toList()
        for ((index, item) in snapshot.withIndex()) {
            updateStatus("Enviando ${index + 1}/${snapshot.size}: ${item.name}")
            try {
                val body = object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
                    override fun contentLength(): Long =
                        if (item.size >= 0) item.size else -1L
                    override fun isOneShot(): Boolean = true
                    override fun writeTo(sink: BufferedSink) {
                        val input = contentResolver.openInputStream(item.uri)
                            ?: throw IOException("No se pudo abrir ${item.name}")
                        input.use { sink.writeAll(it.source()) }
                    }
                }
                val request = Request.Builder()
                    .url(url)
                    .addHeader("X-Filename", percentEncode(item.name))
                    .post(body)
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}")
                    }
                }
                items.remove(item)
            } catch (e: Exception) {
                fail("Error al enviar «${item.name}» (${snapshot.size} en total, " +
                    "sin reintentos: vuelve a Compartir).")
                return
            }
        }
        runOnUiThread {
            if (!isFinishing) {
                Toast.makeText(this, "Enviado al PC", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun updateStatus(message: String) {
        runOnUiThread {
            if (!isFinishing) {
                statusText.setTextColor(Color.parseColor("#A1A4A5"))
                statusText.text = message
            }
        }
    }

    private fun fail(message: String) {
        runOnUiThread {
            if (!isFinishing) {
                statusText.setTextColor(Color.parseColor("#FF9592"))
                statusText.text = message
                sendBtn.isEnabled = true
            }
        }
    }

    private fun formatSize(size: Long): String = when {
        size < 0 -> "Tamaño desconocido"
        size >= 1_000_000_000 ->
            String.format(Locale.US, "%.1f GB", size / 1_000_000_000.0)
        size >= 1_000_000 ->
            String.format(Locale.US, "%.1f MB", size / 1_000_000.0)
        size >= 1_000 -> "${size / 1_000} KB"
        else -> "$size B"
    }

    companion object {
        /** Same percent-encoding the web upload uses (encodeURIComponent). */
        fun percentEncode(value: String): String {
            val out = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val b = byte.toInt() and 0xFF
                val c = b.toChar()
                val unreserved = b in 48..57 || b in 65..90 || b in 97..122 ||
                    c == '-' || c == '_' || c == '.' || c == '~'
                if (unreserved) {
                    out.append(c)
                } else {
                    out.append(String.format("%%%02X", b))
                }
            }
            return out.toString()
        }
    }
}
