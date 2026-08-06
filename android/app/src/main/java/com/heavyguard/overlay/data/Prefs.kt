package com.heavyguard.overlay.data

import android.content.Context

/**
 * The handful of settings the service needs to read without the setup Activity
 * being alive. SharedPreferences rather than the repository singleton because
 * the service can be restarted by the system on its own (START_STICKY) with no
 * Activity ever having run in that process.
 */
object Prefs {

    /**
     * Where the banner sits. This is a real decision, not decoration: the strip
     * obscures touches for whatever is beneath it (see OverlayView's class
     * comment), so it has to be somewhere the user does not tap.
     *
     * TOP is the default because it covers an exchange app's title/symbol row,
     * while BOTTOM covers the buy/sell buttons — losing the ability to place an
     * order is far worse than losing the symbol picker.
     */
    const val POS_TOP = "top"
    const val POS_BOTTOM = "bottom"

    private const val FILE = "overlay_prefs"
    private const val KEY_POSITION = "banner_position"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun position(c: Context): String = prefs(c).getString(KEY_POSITION, POS_TOP) ?: POS_TOP

    fun setPosition(c: Context, value: String) {
        prefs(c).edit().putString(KEY_POSITION, value).apply()
    }
}
