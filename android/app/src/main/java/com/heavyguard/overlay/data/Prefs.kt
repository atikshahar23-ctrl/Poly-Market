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
    private const val KEY_LLM = "llm_key"
    private const val KEY_PROVIDER = "llm_provider"   // "groq" | "gemini"
    private const val KEY_ENGLISH = "english"
    private const val KEY_RATE = "speech_rate"
    private const val KEY_POSITION = "position"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun apiBase(c: Context): String {
        val saved = prefs(c).getString(KEY_API_BASE, null)?.trim().orEmpty()
        return normalise(saved.ifEmpty { BuildConfig.API_BASE_URL })
    }

    fun setApiBase(c: Context, value: String) {
        prefs(c).edit().putString(KEY_API_BASE, value.trim()).apply()
    }

    /**
     * The user's own Groq/Gemini key, the same one Alpha's settings already
     * hold. It never leaves the device except to the provider it belongs to.
     */
    fun llmKey(c: Context): String = prefs(c).getString(KEY_LLM, "")?.trim().orEmpty()

    fun setLlmKey(c: Context, v: String) { prefs(c).edit().putString(KEY_LLM, v.trim()).apply() }

    fun useGroq(c: Context): Boolean = prefs(c).getString(KEY_PROVIDER, "groq") != "gemini"

    fun setProvider(c: Context, groq: Boolean) {
        prefs(c).edit().putString(KEY_PROVIDER, if (groq) "groq" else "gemini").apply()
    }

    /** English by default — it is what the trader asked to hear. */
    fun english(c: Context): Boolean = prefs(c).getBoolean(KEY_ENGLISH, true)
    fun setEnglish(c: Context, v: Boolean) { prefs(c).edit().putBoolean(KEY_ENGLISH, v).apply() }

    /** Speech rate multiplier, clamped where it is applied. */
    fun rate(c: Context): Float = prefs(c).getFloat(KEY_RATE, 1.0f)
    fun setRate(c: Context, v: Float) { prefs(c).edit().putFloat(KEY_RATE, v).apply() }

    /**
     * What the trader actually holds, in their own words, or empty for none.
     *
     * There is no exchange connection here, so this cannot be detected — and
     * guessing is exactly what produced analysts talking about a stop on a
     * position that did not exist. Stated by the trader, or stated as absent.
     */
    fun position(c: Context): String = prefs(c).getString(KEY_POSITION, "")?.trim().orEmpty()
    fun setPosition(c: Context, v: String) { prefs(c).edit().putString(KEY_POSITION, v.trim()).apply() }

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
