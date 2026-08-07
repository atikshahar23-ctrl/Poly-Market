package com.heavyguard.overlay.data

import android.content.Context
import com.heavyguard.overlay.BuildConfig

/**
 * The API host, editable in the app.
 *
 * This exists because baking the address into the APK was a bad design that
 * cost real time: every wrong guess about where the server lives meant another
 * cloud build, download, uninstall and reinstall — twenty minutes to test a
 * string. It is now a text field, so a wrong address costs ten seconds.
 *
 * The build-time value stays as the default, so a correctly-built APK still
 * works out of the box and this only matters when it doesn't.
 */
object Prefs {

    private const val FILE = "overlay_prefs"
    private const val KEY_API_BASE = "api_base"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun apiBase(c: Context): String {
        val saved = prefs(c).getString(KEY_API_BASE, null)?.trim().orEmpty()
        return normalise(saved.ifEmpty { BuildConfig.API_BASE_URL })
    }

    fun setApiBase(c: Context, value: String) {
        prefs(c).edit().putString(KEY_API_BASE, value.trim()).apply()
    }

    /** What a person types is not what a URL builder needs. */
    fun normalise(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return BuildConfig.API_BASE_URL
        // A bare host is the most likely thing to be typed, and http:// would be
        // blocked by the release build's cleartext policy — assume https.
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        s = s.trimEnd('/')
        // Paths are appended as "/api/...", so a trailing /api would double it.
        if (s.endsWith("/api")) s = s.removeSuffix("/api")
        return s
    }
}
