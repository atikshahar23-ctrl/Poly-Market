package com.heavyguard.overlay.vision

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class ScreenContext(val symbol: String?, val interval: String?)

/**
 * Reads WHICH chart the user is looking at — nothing more.
 *
 * This deliberately does not extract prices. An OCR misread of "108,432" as
 * "100,432" is an 8% error that would silently poison every indicator
 * downstream, and there is no way for the user to tell. The symbol and
 * timeframe are safe to read because they are short, high-contrast, drawn from
 * a small known vocabulary, and — crucially — wrong values fail loudly: ask
 * the API for "BTCUSDF" and it 400s rather than returning plausible nonsense.
 * Every number comes from the exchange through our own API.
 */
object ChartOcr {

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    // Anchored so a stray "1M" inside a volume figure can't masquerade as a
    // timeframe, and a word boundary is required on both sides.
    private val SYMBOL = Regex("""\b([A-Z]{2,10})[/ ]?(USDT|USDC|USD|PERP)\b""")
    private val INTERVAL = Regex("""\b(\d{1,2})\s?(m|min|h|H|D|d|W|w)\b""")

    private val KNOWN_INTERVALS = setOf(
        "1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "12h", "1d",
    )

    suspend fun read(bitmap: Bitmap): ScreenContext = suspendCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { text ->
                val blob = text.text
                val sym = SYMBOL.find(blob)?.let { it.groupValues[1] + "USDT" }
                val iv = INTERVAL.find(blob)?.let { m ->
                    val n = m.groupValues[1]
                    val unit = when (m.groupValues[2].lowercase()) {
                        "m", "min" -> "m"
                        "h" -> "h"
                        "d" -> "d"
                        "w" -> "w"
                        else -> return@let null
                    }
                    "$n$unit".takeIf { it in KNOWN_INTERVALS }
                }
                cont.resume(ScreenContext(sym, iv))
            }
            // OCR failure is not exceptional — a blurred or mid-scroll frame
            // just yields nothing. Returning empty keeps the overlay on its
            // last known symbol instead of thrashing.
            .addOnFailureListener { cont.resume(ScreenContext(null, null)) }
    }
}
