package com.rustmote.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class PairActivity : Activity() {

    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var httpsSwitch: Switch
    private lateinit var autoReceiveSwitch: Switch
    private lateinit var errorText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(true)
        }
        setContentView(R.layout.activity_pair)

        hostInput = findViewById(R.id.hostInput)
        portInput = findViewById(R.id.portInput)
        tokenInput = findViewById(R.id.tokenInput)
        httpsSwitch = findViewById(R.id.httpsSwitch)
        autoReceiveSwitch = findViewById(R.id.autoReceiveSwitch)
        errorText = findViewById(R.id.errorText)

        if (Prefs.isPaired(this)) {
            hostInput.setText(Prefs.host(this))
            portInput.setText(Prefs.port(this).toString())
            tokenInput.setText(Prefs.token(this))
            httpsSwitch.isChecked = Prefs.https(this)
            autoReceiveSwitch.isChecked = Prefs.autoReceive(this)
        } else {
            portInput.setText("48173")
        }

        findViewById<Button>(R.id.scanBtn).setOnClickListener { scanQr() }
        findViewById<Button>(R.id.saveBtn).setOnClickListener { saveManual() }
        findViewById<Button>(R.id.batteryBtn).setOnClickListener { requestBatteryExemption() }

        autoReceiveSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoReceive(this, checked)
            if (checked) requestNotificationPermission()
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
        if (host.isBlank() || token.isBlank() || port == null || port !in 1..65535) {
            showError("Revisa el host, el puerto (1–65535) y el token.")
            return
        }
        save(host, port, httpsSwitch.isChecked, token)
    }

    private fun save(host: String, port: Int, https: Boolean, token: String) {
        Prefs.savePair(this, host, port, https, token)
        Prefs.setAutoReceive(this, autoReceiveSwitch.isChecked)
        goMain()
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

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            autoReceiveSwitch.isChecked = false
        }
    }

    private fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 1
    }
}
