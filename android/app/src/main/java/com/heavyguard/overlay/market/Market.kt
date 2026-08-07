package com.heavyguard.overlay.market

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Market data and technical analysis, computed ON THE DEVICE.
 *
 * This replaces the whole server round-trip the app used to depend on. The
 * arena already does exactly this in the browser — pull candles from Binance's
 * public endpoint and derive the indicators locally — and there was never a
 * reason for the phone to do less. Binance's kline endpoint needs no key and
 * no account, so there is nothing here worth putting behind a backend.
 *
 * The numbers are the ground truth handed to the analysts. They may argue
 * about what these mean; they may never invent them.
 */
object Market {

    data class Candle(val o: Double, val h: Double, val l: Double, val c: Double, val v: Double)

    data class Level(val price: Double, val touches: Int, val support: Boolean)

    data class Snapshot(
        val symbol: String,
        val interval: String,
        val price: Double,
        val changePct: Double,
        val ema9: Double,
        val ema21: Double,
        val rsi: Double,
        val bbUpper: Double,
        val bbMiddle: Double,
        val bbLower: Double,
        val atr: Double,
        val macdHist: Double,
        val volRatio: Double,     // last volume vs its own 20-bar average
        val levels: List<Level>,
        val pattern: String?,
        val trend: String,
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // The .vision mirror rather than api.binance.com: it serves the same data
    // and is not geo-blocked in places the main host is.
    private const val KLINES = "https://data-api.binance.vision/api/v3/klines"

    /** Throws on network or parse failure — the caller reports it honestly. */
    fun fetch(symbol: String, interval: String, limit: Int = 120): List<Candle> {
        val req = Request.Builder()
            .url("$KLINES?symbol=$symbol&interval=$interval&limit=$limit")
            .build()
        http.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) error("Binance ${res.code}")
            val arr = JSONArray(body)
            return buildList {
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONArray(i)
                    add(
                        Candle(
                            o = k.getString(1).toDouble(), h = k.getString(2).toDouble(),
                            l = k.getString(3).toDouble(), c = k.getString(4).toDouble(),
                            v = k.getString(5).toDouble(),
                        )
                    )
                }
            }
        }
    }

    fun analyse(symbol: String, interval: String, cs: List<Candle>): Snapshot {
        require(cs.size >= 30) { "need at least 30 candles" }
        val close = cs.map { it.c }
        val price = close.last()

        val e9 = ema(close, 9).last()
        val e21 = ema(close, 21).last()
        val sma20 = close.takeLast(20).average()
        // Population standard deviation, matching the conventional Bollinger
        // definition — the sample form would widen the band slightly and shift
        // every "outside the band" reading.
        val sd = kotlin.math.sqrt(close.takeLast(20).sumOf { (it - sma20) * (it - sma20) } / 20.0)

        return Snapshot(
            symbol = symbol,
            interval = interval,
            price = price,
            changePct = (price - close[max(0, close.size - 21)]) / close[max(0, close.size - 21)] * 100.0,
            ema9 = e9, ema21 = e21,
            rsi = rsi(close, 14),
            bbUpper = sma20 + 2 * sd, bbMiddle = sma20, bbLower = sma20 - 2 * sd,
            atr = atr(cs, 14),
            macdHist = macdHistogram(close),
            volRatio = run {
                val avg = cs.takeLast(20).map { it.v }.average()
                if (avg > 0) cs.last().v / avg else 1.0
            },
            levels = levels(cs, price),
            pattern = pattern(cs),
            trend = if (e9 > e21) "עולה" else if (e9 < e21) "יורד" else "צידי",
        )
    }

    /**
     * MACD histogram: the 12/26 spread minus its own 9-period EMA. The signal
     * line must be seeded from the first DEFINED spread value — seeding it
     * from a NaN-padded head poisons every later value, a mistake made once in
     * this project's TypeScript twin.
     */
    private fun macdHistogram(v: List<Double>): Double {
        if (v.size < 35) return 0.0
        val f = ema(v, 12); val sl = ema(v, 26)
        val n = minOf(f.size, sl.size)
        val spread = (0 until n).map { f[f.size - n + it] - sl[sl.size - n + it] }
        if (spread.size < 9) return 0.0
        val sig = ema(spread, 9)
        return spread.last() - sig.last()
    }

    // ── indicators ─────────────────────────────────────────────────────────

    /** Seeded from the first `n` values' SMA, the standard definition. */
    private fun ema(v: List<Double>, n: Int): List<Double> {
        if (v.size < n) return listOf(v.average())
        val k = 2.0 / (n + 1)
        var e = v.take(n).average()
        val out = mutableListOf(e)
        for (i in n until v.size) { e = v[i] * k + e * (1 - k); out.add(e) }
        return out
    }

    /** Wilder's smoothing, not a simple average of gains — they differ materially. */
    private fun rsi(v: List<Double>, n: Int): Double {
        if (v.size <= n) return 50.0
        var gain = 0.0; var loss = 0.0
        for (i in 1..n) {
            val d = v[i] - v[i - 1]
            if (d >= 0) gain += d else loss -= d
        }
        gain /= n; loss /= n
        for (i in n + 1 until v.size) {
            val d = v[i] - v[i - 1]
            gain = (gain * (n - 1) + if (d > 0) d else 0.0) / n
            loss = (loss * (n - 1) + if (d < 0) -d else 0.0) / n
        }
        if (loss == 0.0) return 100.0
        return 100.0 - 100.0 / (1 + gain / loss)
    }

    private fun atr(cs: List<Market.Candle>, n: Int): Double {
        if (cs.size < n + 1) return 0.0
        val trs = (1 until cs.size).map { i ->
            val p = cs[i - 1].c
            max(cs[i].h - cs[i].l, max(abs(cs[i].h - p), abs(cs[i].l - p)))
        }
        return trs.takeLast(n).average()
    }

    /**
     * Swing pivots clustered by proximity. Levels that many wicks agree on are
     * the ones worth naming; a single touch is noise.
     */
    private fun levels(cs: List<Candle>, price: Double): List<Level> {
        val pivots = mutableListOf<Pair<Double, Boolean>>()
        for (i in 2 until cs.size - 2) {
            val h = cs[i].h; val l = cs[i].l
            if (h > cs[i - 1].h && h > cs[i - 2].h && h > cs[i + 1].h && h > cs[i + 2].h) pivots.add(h to false)
            if (l < cs[i - 1].l && l < cs[i - 2].l && l < cs[i + 1].l && l < cs[i + 2].l) pivots.add(l to true)
        }
        val tol = price * 0.004
        val clusters = mutableListOf<MutableList<Pair<Double, Boolean>>>()
        for (p in pivots) {
            val hit = clusters.firstOrNull { abs(it.first().first - p.first) <= tol }
            if (hit != null) hit.add(p) else clusters.add(mutableListOf(p))
        }
        return clusters
            .map { c -> Level(c.map { it.first }.average(), c.size, c.count { it.second } > c.size / 2) }
            .sortedByDescending { it.touches }
            .take(4)
    }

    /**
     * The last candle's shape. Wick tolerances are relative to the candle's
     * RANGE, never to its body — scaling to the body rejects exactly the
     * small-body long-wick candles a hammer or shooting star is defined by.
     */
    private fun pattern(cs: List<Candle>): String? {
        val c = cs.last()
        val range = c.h - c.l
        if (range <= 0) return null
        val body = abs(c.c - c.o)
        val upper = c.h - max(c.c, c.o)
        val lower = min(c.c, c.o) - c.l

        if (body / range < 0.1) return "דוג׳י — חוסר החלטה"
        if (lower > range * 0.55 && upper < range * 0.15) return "פטיש — דחייה של המוכרים"
        if (upper > range * 0.55 && lower < range * 0.15) return "כוכב נופל — דחייה של הקונים"
        if (cs.size >= 2) {
            val p = cs[cs.size - 2]
            val pBody = abs(p.c - p.o)
            if (body > pBody && c.c > c.o && p.c < p.o && c.c >= p.o && c.o <= p.c) return "בליעה עולה"
            if (body > pBody && c.c < c.o && p.c > p.o && c.c <= p.o && c.o >= p.c) return "בליעה יורדת"
        }
        if (body / range > 0.75) return if (c.c > c.o) "נר עולה חזק" else "נר יורד חזק"
        return null
    }

    /** Spoken numbers are rounded — this is read aloud, not scanned. */
    private fun n(v: Double): String =
        if (v >= 1000) String.format("%,.0f", v) else if (v >= 1) String.format("%.2f", v) else String.format("%.5f", v)

    /**
     * The evidence block handed to the analysts. Numbers only, no verdicts.
     *
     * @param inPosition what the trader actually holds. This is stated
     *   EXPLICITLY even when it is "nothing", because leaving it out is what
     *   made the analysts invent a position that did not exist — a model given
     *   no fact about a thing it needs will supply one.
     */
    fun evidence(s: Snapshot, inPosition: String?): String = buildString {
        appendLine("נכס: ${s.symbol} · טווח: ${s.interval}")
        appendLine("מחיר: ${n(s.price)} · שינוי בחלון: ${String.format("%+.2f", s.changePct)}%")
        appendLine("מגמה לפי EMA: ${s.trend} (EMA9 ${n(s.ema9)} מול EMA21 ${n(s.ema21)})")
        appendLine("RSI: ${String.format("%.1f", s.rsi)}")
        appendLine("MACD היסטוגרמה: ${String.format("%+.5f", s.macdHist)} (${if (s.macdHist > 0) "חיובי" else "שלילי"})")
        appendLine("ווליום בנר האחרון: ${String.format("%.1f", s.volRatio)}x מהממוצע")
        appendLine("בולינגר: עליון ${n(s.bbUpper)} · אמצע ${n(s.bbMiddle)} · תחתון ${n(s.bbLower)}")
        appendLine("ATR: ${n(s.atr)}")
        s.pattern?.let { appendLine("הנר האחרון: $it") }
        if (s.levels.isNotEmpty()) {
            appendLine("רמות: " + s.levels.joinToString(", ") {
                val d = (it.price - s.price) / s.price * 100.0
                "${if (it.support) "תמיכה" else "התנגדות"} ${n(it.price)} " +
                    "(${it.touches} נגיעות, ${String.format("%+.2f", d)}% מהמחיר)"
            })
        }
        // A stop is only meaningful next to volatility, so hand them the ATR
        // multiple rather than making them invent a distance.
        if (s.atr > 0) {
            appendLine("סטופ טיפוסי של 1.5 ATR = ${n(s.atr * 1.5)} (${String.format("%.2f", s.atr * 1.5 / s.price * 100)}% מהמחיר)")
        }
        appendLine()
        appendLine("*** מצב הסוחר: ${inPosition ?: "אין פוזיציה פתוחה. הוא לא בעסקה."} ***")
    }
}
