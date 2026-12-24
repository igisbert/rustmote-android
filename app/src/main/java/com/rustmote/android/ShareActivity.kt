package com.rustmote.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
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
import java.util.concurrent.TimeUnit

class ShareActivity : Activity() {

    private data class ShareItem(val uri: Uri, val name: String, val size: Long)

    private lateinit var statusText: TextView
    private lateinit var sendBtn: Button
    private val items = mutableListOf<ShareItem>()

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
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
        val labels = items.map { "${it.name}  (${formatSize(it.size)})" }
        findViewById<ListView>(R.id.fileList).adapter =
            ArrayAdapter(this, R.layout.share_item, labels)

        if (!Prefs.isPaired(this)) {
            statusText.text = "Primero abre Rustmote y empareja el PC."
            sendBtn.isEnabled = false
        } else if (items.isEmpty()) {
            statusText.text = "Este contenido no trae archivos para enviar."
            sendBtn.isEnabled = false
        } else {
            statusText.text = if (pcName.isNotBlank()) {
                "${items.size} archivo(s) listos para enviar a $pcName."
            } else {
                "${items.size} archivo(s) listos para enviar al PC."
            }
        }

        sendBtn.setOnClickListener {
            sendBtn.isEnabled = false
            Thread { uploadAll() }.start()
        }
    }

    private fun collectItems() {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND_MULTIPLE -> intent.getUris()
            else -> listOfNotNull(intent?.getSingleUri())
        }
        for (uri in uris) {
            val (name, size) = describe(uri)
            items += ShareItem(uri, name, size)
        }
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

        for ((index, item) in items.withIndex()) {
            updateStatus("Enviando ${index + 1}/${items.size}: ${item.name}")
            try {
                val input = contentResolver.openInputStream(item.uri)
                    ?: throw IOException("No se pudo abrir ${item.name}")
                val body = object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
                    override fun contentLength() = -1L // unknown/streaming (chunked)
                    override fun writeTo(sink: BufferedSink) {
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
            } catch (e: Exception) {
                fail("Error al enviar «${item.name}» (${items.size} en total, " +
                    "sin reintentos: vuelve a Compartir).")
                return
            }
        }
        runOnUiThread {
            if (!isFinishing) {
                Toast.makeText(this, "Enviado al PC ✓", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun updateStatus(message: String) {
        runOnUiThread {
            if (!isFinishing) {
                statusText.setTextColor(Color.parseColor("#F0F0F0"))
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
        size < 0 -> "tamaño desconocido"
        size >= 1_000_000_000 -> "${size / 1_000_000_000.0} GB"
        size >= 1_000_000 -> "${size / 1_000_000.0} MB"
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
