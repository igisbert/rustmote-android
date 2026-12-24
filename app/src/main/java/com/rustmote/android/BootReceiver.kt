package com.rustmote.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Best effort after reboot: the platform/OEM may still block the start. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.isPaired(context)) return
        try {
            val service = Intent(context, RustmoteService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException and OEM variants:
            // the service will start next time the user opens the app.
        }
    }
}
