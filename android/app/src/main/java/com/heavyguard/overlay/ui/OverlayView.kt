package com.heavyguard.overlay.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.heavyguard.overlay.data.OverlayState
import kotlin.math.max
import kotlin.math.min

/**
 * What the trader actually sees: a banner with the live commentary, a
 * confidence bar, and support/resistance lines drawn across the chart.
 *
 * This is a plain View, not Compose. The overlay window is FLAG_NOT_TOUCHABLE
 * (see OverlayService) so nothing here is interactive, and a Canvas draw is
 * far cheaper per frame than composing a tree over a chart that is already
 * animating underneath.
 */
@SuppressLint("ViewConstructor")
class OverlayView(context: Context) : View(context) {

    private var state: OverlayState = OverlayState()

    private val bannerBg = Paint().apply { isAntiAlias = true; color = Color.argb(220, 8, 12, 20) }
    private val bannerEdge = Paint().apply {
        isAntiAlias = true; style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val title = Paint().apply {
        isAntiAlias = true; color = Color.WHITE; textSize = 34f; isFakeBoldText = true
    }
    private val bodyText = Paint().apply { isAntiAlias = true; color = Color.argb(235, 235, 245, 255); textSize = 30f }
    private val dim = Paint().apply { isAntiAlias = true; color = Color.argb(170, 150, 165, 185); textSize = 24f }
    private val levelPaint = Paint().apply {
        isAntiAlias = true; style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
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

        drawLevels(canvas, w, h)

        // Banner sits at the BOTTOM. Exchange apps put the price, the symbol
        // picker and the order form along the top — covering those is what
        // makes an overlay feel like it's in the way.
        val pad = 26f
        val bannerH = 250f
        val top = h - bannerH - 90f
        val rect = RectF(pad, top, w - pad, top + bannerH)
        canvas.drawRoundRect(rect, 22f, 22f, bannerBg)
        bannerEdge.color = Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent))
        canvas.drawRoundRect(rect, 22f, 22f, bannerEdge)

        var y = top + 46f
        val x = pad + 24f

        // header: signal + symbol + live price
        title.color = accent
        canvas.drawText(signalLabel(c?.signal), x, y, title)
        val head = buildString {
            append(state.symbol).append(" · ").append(state.interval)
            state.markPrice?.let { append("  ").append(fmt(it)) }
        }
        canvas.drawText(head, x + 190f, y, bodyText)

        // confidence bar — an honest low number has to look low
        y += 26f
        val conf = (c?.confidence ?: 0.0).coerceIn(0.0, 1.0)
        val barW = w - pad * 2 - 48f
        canvas.drawRoundRect(RectF(x, y, x + barW, y + 10f), 5f, 5f, barBg)
        barFg.color = accent
        canvas.drawRoundRect(RectF(x, y, x + (barW * conf).toFloat(), y + 10f), 5f, 5f, barFg)
        canvas.drawText("ביטחון ${(conf * 100).toInt()}%", x + barW - 130f, y - 6f, dim)

        // commentary, wrapped
        y += 46f
        val text = c?.commentary ?: "מנתח את הגרף…"
        y = drawWrapped(canvas, text, x, y, w - pad * 2 - 48f, bodyText, maxLines = 2)

        // reasoning, quieter
        c?.reasoning?.takeIf { it.isNotBlank() }?.let {
            y += 8f
            y = drawWrapped(canvas, it, x, y, w - pad * 2 - 48f, dim, maxLines = 2)
        }

        // status line — this is where the app admits what it can't do
        val status = when {
            !state.captureAvailable ->
                "⚠ אין קריאת מסך (האפליקציה חוסמת צילום) — המחירים מגיעים מה-API, בחר מטבע ידנית"
            state.error != null -> "⚠ ${state.error}"
            !state.connected -> "מתחבר…"
            else -> "מחירים חיים מהבורסה · לא ייעוץ השקעות"
        }
        canvas.drawText(status, x, top + bannerH - 20f, dim)
    }

    /** Support/resistance drawn across the chart, thicker where more wicks agree. */
    private fun drawLevels(canvas: Canvas, w: Float, h: Float) {
        val a = state.analysis ?: return
        if (a.levels.isEmpty() || a.price <= 0) return

        // Without reading the chart's own axis we can't map price→pixel
        // exactly, so anchor a symmetric ±3% band on the live price and place
        // levels inside it. Anything outside that band is off-screen anyway.
        val span = a.price * 0.03
        val topY = h * 0.18f
        val botY = h * 0.62f

        for (l in a.levels.take(4)) {
            val offset = (l.price - a.price) / span   // -1 .. +1
            if (offset < -1 || offset > 1) continue
            val y = ((topY + botY) / 2f - (offset * (botY - topY) / 2f)).toFloat()
            val strong = min(4, max(1, l.touches))
            levelPaint.strokeWidth = 1.5f + strong
            levelPaint.color = if (l.kind == "support")
                Color.argb(120, 0, 220, 150) else Color.argb(120, 255, 100, 100)
            canvas.drawLine(w * 0.06f, y, w * 0.94f, y, levelPaint)

            dim.color = levelPaint.color
            canvas.drawText(
                "${if (l.kind == "support") "תמיכה" else "התנגדות"} ${fmt(l.price)}",
                w * 0.06f, y - 10f, dim,
            )
        }
        dim.color = Color.argb(170, 150, 165, 185)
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
                y += paint.textSize + 8f
                lines++
                line = StringBuilder(word)
                if (lines >= maxLines) return y
            } else {
                line = StringBuilder(candidate)
            }
        }
        if (line.isNotEmpty()) {
            canvas.drawText(line.toString(), x, y, paint)
            y += paint.textSize + 8f
        }
        return y
    }

    private fun fmt(v: Double): String =
        if (v >= 1000) String.format("%,.1f", v)
        else if (v >= 1) String.format("%.3f", v)
        else String.format("%.6f", v)
}
