package com.heavyguard.overlay.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.heavyguard.overlay.data.OverlayState

/**
 * What the trader actually sees: a compact banner with the live commentary, a
 * confidence bar, and the nearest support/resistance as exact numbers.
 *
 * ## Why this is a strip and not a full-screen view
 *
 * Android marks a touch as obscured whenever ANOTHER WINDOW OVERLAPS IT, and
 * finance apps call setFilterTouchesWhenObscured(true), which makes them drop
 * every obscured touch. FLAG_NOT_TOUCHABLE is not a defence: it stops this
 * window consuming touches, but the window still *obscures*, so the app
 * underneath still refuses them. A full-screen overlay therefore makes the
 * exchange app completely untappable — which is exactly what it did.
 *
 * So the window is sized to this banner and nothing more (see
 * OverlayService.showOverlay). Only the strip it actually draws in is
 * obscured; the rest of the screen behaves normally.
 *
 * The casualty is the support/resistance lines that used to be drawn across
 * the chart. They were never accurate anyway — without reading the chart's own
 * price axis they were placed on a guessed ±3% band — so they are replaced
 * here by the exact figures, which is strictly more information.
 *
 * This is a plain View, not Compose: a Canvas draw is far cheaper per frame
 * than composing a tree over a chart that is already animating underneath.
 */
@SuppressLint("ViewConstructor")
class OverlayView(context: Context) : View(context) {

    companion object {
        /** Banner height in dp. OverlayService sizes the window to match. */
        const val HEIGHT_DP = 150
    }

    private var state: OverlayState = OverlayState()

    /** Authored in dp and scaled once, so it is not tiny on a 3x screen. */
    private val d = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val bannerBg = Paint().apply { isAntiAlias = true; color = Color.argb(224, 8, 12, 20) }
    private val bannerEdge = Paint().apply {
        isAntiAlias = true; style = Paint.Style.STROKE; strokeWidth = dp(1.5f)
    }
    private val title = Paint().apply {
        isAntiAlias = true; color = Color.WHITE; textSize = dp(15f); isFakeBoldText = true
    }
    private val bodyText = Paint().apply {
        isAntiAlias = true; color = Color.argb(235, 235, 245, 255); textSize = dp(13f)
    }
    private val dim = Paint().apply {
        isAntiAlias = true; color = Color.argb(170, 150, 165, 185); textSize = dp(11f)
    }
    private val barBg = Paint().apply { color = Color.argb(90, 120, 140, 165) }
    private val barFg = Paint()

    fun render(s: OverlayState) {
        state = s
        invalidate()
    }

    fun setCaptureAvailable(available: Boolean) {
        if (state.captureAvailable == available) return
        state = state.copy(captureAvailable = available)
        post { invalidate() }
    }

    private fun signalColor(signal: String?): Int = when (signal) {
        "buy" -> Color.rgb(0, 220, 150)
        "sell" -> Color.rgb(255, 82, 82)
        "watch" -> Color.rgb(255, 200, 90)
        else -> Color.rgb(150, 170, 195)
    }

    private fun signalLabel(signal: String?): String = when (signal) {
        "buy" -> "כניסה ▲"
        "sell" -> "שורט ▼"
        "watch" -> "מעקב ◆"
        else -> "המתנה ■"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val c = state.commentary
        val accent = signalColor(c?.signal)

        val pad = dp(8f)
        val rect = RectF(pad, pad, w - pad, h - pad)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), bannerBg)
        bannerEdge.color = Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(rect, dp(12f), dp(12f), bannerEdge)

        val x = pad + dp(12f)
        val innerW = w - pad * 2 - dp(24f)
        var y = pad + dp(20f)

        // header: signal + symbol + live price
        title.color = accent
        canvas.drawText(signalLabel(c?.signal), x, y, title)
        val head = buildString {
            append(state.symbol).append(" · ").append(state.interval)
            state.markPrice?.let { append("   ").append(fmt(it)) }
        }
        canvas.drawText(head, x + dp(78f), y, bodyText)

        // confidence bar — an honest low number has to look low
        y += dp(10f)
        val conf = (c?.confidence ?: 0.0).coerceIn(0.0, 1.0)
        val barH = dp(4f)
        canvas.drawRoundRect(RectF(x, y, x + innerW, y + barH), barH / 2, barH / 2, barBg)
        barFg.color = accent
        canvas.drawRoundRect(
            RectF(x, y, x + (innerW * conf).toFloat(), y + barH), barH / 2, barH / 2, barFg,
        )

        // commentary, wrapped
        y += dp(18f)
        y = drawWrapped(canvas, c?.commentary ?: "מנתח את הגרף…", x, y, innerW, bodyText, maxLines = 2)

        // nearest support / resistance, as exact numbers
        y += dp(4f)
        drawLevels(canvas, x, y, innerW)

        // status line — this is where the app admits what it can't do
        val status = when {
            !state.captureAvailable ->
                "⚠ האפליקציה שמתחת חוסמת צילום מסך — בחר מטבע ידנית. המחירים מגיעים מה-API."
            state.error != null -> "⚠ ${state.error}"
            !state.connected -> "מתחבר…"
            else -> "מחירים חיים מהבורסה · לא ייעוץ השקעות"
        }
        canvas.drawText(ellipsize(status, innerW, dim), x, h - pad - dp(10f), dim)
    }

    /**
     * The nearest level on each side of the live price. The two that actually
     * bound the price are more useful than the strongest four, which can
     * easily all sit on the same side of it.
     */
    private fun drawLevels(canvas: Canvas, x: Float, y: Float, maxWidth: Float) {
        val a = state.analysis
        if (a == null || a.levels.isEmpty() || a.price <= 0) {
            canvas.drawText("רמות: —", x, y, dim)
            return
        }
        val below = a.levels.filter { it.price < a.price }.maxByOrNull { it.price }
        val above = a.levels.filter { it.price > a.price }.minByOrNull { it.price }

        val parts = buildList {
            below?.let { add("תמיכה ${fmt(it.price)} (${pct(it.price, a.price)})") }
            above?.let { add("התנגדות ${fmt(it.price)} (${pct(it.price, a.price)})") }
        }
        canvas.drawText(
            ellipsize(if (parts.isEmpty()) "רמות: —" else parts.joinToString("   ·   "), maxWidth, dim),
            x, y, dim,
        )
    }

    /** Signed distance from the live price — what decides whether a level matters yet. */
    private fun pct(level: Double, price: Double): String =
        String.format("%+.2f%%", (level - price) / price * 100.0)

    private fun ellipsize(text: String, maxWidth: Float, paint: Paint): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    private fun drawWrapped(
        canvas: Canvas, text: String, x: Float, startY: Float,
        maxWidth: Float, paint: Paint, maxLines: Int,
    ): Float {
        var y = startY
        var line = StringBuilder()
        var lines = 0
        for (word in text.split(' ')) {
            val candidate = if (line.isEmpty()) word else "$line $word"
            if (paint.measureText(candidate) > maxWidth) {
                canvas.drawText(line.toString(), x, y, paint)
                y += paint.textSize + dp(3f)
                lines++
                line = StringBuilder(word)
                if (lines >= maxLines) return y
            } else {
                line = StringBuilder(candidate)
            }
        }
        if (line.isNotEmpty()) {
            canvas.drawText(line.toString(), x, y, paint)
            y += paint.textSize + dp(3f)
        }
        return y
    }

    private fun fmt(v: Double): String =
        if (v >= 1000) String.format("%,.1f", v)
        else if (v >= 1) String.format("%.3f", v)
        else String.format("%.6f", v)
}
