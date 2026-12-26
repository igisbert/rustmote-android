package com.rustmote.android

import android.content.Context

/** Pairing kept in private SharedPreferences; the token never leaves the app. */
object Prefs {
    private const val NAME = "rustmote"

    private fun prefs(context: Context) =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun host(context: Context): String = prefs(context).getString("host", "") ?: ""

    fun port(context: Context): Int = prefs(context).getInt("port", 48173)

    fun https(context: Context): Boolean = prefs(context).getBoolean("https", false)

    fun token(context: Context): String = prefs(context).getString("token", "") ?: ""

    fun autoReceive(context: Context): Boolean =
        prefs(context).getBoolean("auto_receive", false)

    fun pcName(context: Context): String = prefs(context).getString("pc_name", "") ?: ""

    fun setPcName(context: Context, value: String) {
        prefs(context).edit().putString("pc_name", value).apply()
    }

    fun isPaired(context: Context): Boolean =
        host(context).isNotBlank() && token(context).isNotBlank()

    fun savePair(context: Context, host: String, port: Int, https: Boolean, token: String) {
        prefs(context).edit()
            .putString("host", host.trim())
            .putInt("port", port)
            .putBoolean("https", https)
            .putString("token", token.trim())
            .apply()
    }

    fun setAutoReceive(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("auto_receive", value).apply()
    }

    fun notifRequested(context: Context): Boolean =
        prefs(context).getBoolean("notif_requested", false)

    fun setNotifRequested(context: Context) {
        prefs(context).edit().putBoolean("notif_requested", true).apply()
    }

    /** Last file offer kept for the "Recibir todo" notification action (JSON). */
    fun savePendingOffer(context: Context, json: String) {
        prefs(context).edit().putString("pending_offer", json).apply()
    }

    fun pendingOffer(context: Context): String? =
        prefs(context).getString("pending_offer", null)

    fun clearPendingOffer(context: Context) {
        prefs(context).edit().remove("pending_offer").apply()
    }

    /** One-shot: next MainActivity load clears web caches before loading. */
    fun clearWebCache(context: Context): Boolean =
        prefs(context).getBoolean("clear_web_cache", false)

    fun setClearWebCache(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("clear_web_cache", value).apply()
    }

    fun baseUrl(context: Context): String {
        val scheme = if (https(context)) "https" else "http"
        val rawHost = host(context)
        val hostPart = if (rawHost.contains(':') && !rawHost.startsWith("[")) {
            "[$rawHost]"
        } else {
            rawHost
        }
        return "$scheme://$hostPart:${port(context)}"
    }
}
