package com.rustmote.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import android.widget.Switch
import android.widget.TextView
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class PairActivity : Activity() {

    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var httpsSwitch: Switch
    private lateinit var batteryBtn: Button
    private lateinit var batteryHint: TextView
    private lateinit var errorText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pair)
        findViewById<View>(R.id.pairRoot).applySystemBarsPadding()

        hostInput = findViewById(R.id.hostInput)
        portInput = findViewById(R.id.portInput)
        tokenInput = findViewById(R.id.tokenInput)
        httpsSwitch = findViewById(R.id.httpsSwitch)
        errorText = findViewById(R.id.errorText)

        if (Prefs.isPaired(this)) {
            hostInput.setText(Prefs.host(this))
            portInput.setText(Prefs.port(this).toString())
            tokenInput.setText(Prefs.token(this))
            httpsSwitch.isChecked = Prefs.https(this)
        } else {
            portInput.setText("48173")
        }

        findViewById<Button>(R.id.scanBtn).setOnClickListener { scanQr() }
        findViewById<Button>(R.id.saveBtn).setOnClickListener { saveManual() }
        batteryBtn = findViewById(R.id.batteryBtn)
        batteryHint = findViewById(R.id.batteryHint)
        batteryBtn.setOnClickListener { requestBatteryExemption() }
        findViewById<Button>(R.id.cacheBtn).setOnClickListener {
            Prefs.setClearWebCache(this, true)
            Toast.makeText(this, "Se borrará la caché al abrir el mando", Toast.LENGTH_SHORT).show()
            goMain()
        }
        // No auto-receive switch here on purpose: that setting lives in the
        // web UI's Ajustes sheet and syncs into Prefs via the bridge.
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryButton()
    }

    /** Reflects the actual exemption state instead of looking inert. */
    private fun refreshBatteryButton() {
        if (!::batteryBtn.isInitialized) return
        if (::batteryHint.isInitialized) {
            val maker = Build.MANUFACTURER.lowercase()
            batteryHint.text = when {
                maker.contains("xiaomi") || maker.contains("redmi") ||
                    maker.contains("poco") ->
                    "En Xiaomi/HyperOS permite también el inicio automático " +
                        "de Rustmote en los ajustes del sistema."
                listOf("samsung", "oppo", "realme", "oneplus", "vivo", "huawei", "honor")
                    .any { maker.contains(it) } ->
                    "En algunos fabricantes conviene además permitir el inicio " +
                        "automático en sus ajustes del sistema."
                else ->
                    "Pruébalo primero sin activarlo. Actívalo solo si tu móvil " +
                        "cierra la app en segundo plano."
            }
        }
        val powerManager = getSystemService(PowerManager::class.java)
        val exempt = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        if (exempt) {
            batteryBtn.text = "Uso en segundo plano permitido ✓"
            batteryBtn.isEnabled = false
            batteryBtn.setTextColor(Color.parseColor("#A1A4A5"))
        } else {
            batteryBtn.text = "Permitir uso en segundo plano"
            batteryBtn.isEnabled = true
            batteryBtn.setTextColor(Color.parseColor("#FFFFFF"))
        }
    }

    private fun scanQr() {
        GmsBarcodeScanning.getClient(this).startScan()
            .addOnSuccessListener { barcode -> onScanned(barcode.rawValue) }
            .addOnCanceledListener { /* user backed out */ }
            .addOnFailureListener { showError("No se pudo escanear el código.") }
    }

    private fun onScanned(raw: String?) {
        val uri = try {
            Uri.parse(raw?.trim().orEmpty())
        } catch (e: Exception) {
            null
        }
        val scheme = uri?.scheme
        val host = uri?.host
        val token = uri?.getQueryParameter("t")
        if (uri == null || (scheme != "http" && scheme != "https") ||
            host.isNullOrBlank() || token.isNullOrBlank()
        ) {
            showError("Este QR no es de Rustmote.")
            return
        }
        val https = scheme == "https"
        val port = if (uri.port != -1) uri.port else if (https) 443 else 80
        if (port !in 1..65535 || !isValidHost(host)) {
            showError("Este QR no es de Rustmote.")
            return
        }
        hostInput.setText(host)
        portInput.setText(port.toString())
        tokenInput.setText(token)
        httpsSwitch.isChecked = https
        save(host, port, https, token)
    }

    private fun saveManual() {
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().trim().toIntOrNull()
        val token = tokenInput.text.toString().trim()
        if (!isValidHost(host) || token.isBlank() || port == null || port !in 1..65535) {
            showError("Revisa el host, el puerto (1–65535) y el token.")
            return
        }
        save(host, port, httpsSwitch.isChecked, token)
    }

    private fun save(host: String, port: Int, https: Boolean, token: String) {
        // Deliberately does not touch auto_receive: the web UI owns it.
        Prefs.savePair(this, host, port, https, token)
        // Re-pairing must move the already-running service to the new PC.
        try {
            RustmoteService.startWithAction(this, RustmoteService.ACTION_RECONNECT)
        } catch (ignored: Exception) {
        }
        goMain()
    }

    /** Hostname, IPv4 or IPv6 literal — no schemes, paths or spaces. */
    private fun isValidHost(host: String): Boolean {
        if (host.isBlank() || host.any { it.isWhitespace() }) return false
        if (host.contains("://") ||
            host.any { it == '/' || it == '\\' || it == '?' || it == '#' || it == '@' }
        ) {
            return false
        }
        val bare = host.removeSurrounding("[", "]")
        if (bare.contains(':')) {
            // IPv6 literal, syntactic check only (no DNS).
            val halves = bare.split("::")
            if (halves.size > 2) return false
            val groups = halves.flatMap { part ->
                if (part.isEmpty()) emptyList() else part.split(":")
            }
            if (groups.any { it.isEmpty() || it.length > 4 ||
                    !it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
            ) {
                return false
            }
            return if (halves.size == 2) groups.size <= 7 else groups.size == 8
        }
        if (bare.length > 253) return false
        return bare.split(".").all { label ->
            label.length in 1..63 &&
                label.all { it.isLetterOrDigit() || it == '-' } &&
                !label.startsWith("-") && !label.endsWith("-")
        }
    }

    private fun goMain() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
        finish()
    }

    private fun requestBatteryExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:$packageName"))
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (ignored: Exception) {
                showError("No se pudo abrir el ajuste de batería en este móvil.")
            }
        }
    }

    private fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }
}
