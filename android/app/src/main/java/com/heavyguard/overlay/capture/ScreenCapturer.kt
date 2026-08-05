package com.heavyguard.overlay.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * A captured frame, already cropped to the chart region.
 *
 * `isBlank` matters more than it looks. Apps that mark their windows
 * FLAG_SECURE — which finance and banking apps commonly do — are captured as
 * solid black rather than as pixels. That is not an error and throws nothing;
 * the frames simply arrive empty. Detecting it here lets the overlay say so
 * instead of silently doing nothing.
 */
data class Frame(
    val bitmap: Bitmap?,
    val isBlank: Boolean,
    val widthPx: Int,
    val heightPx: Int,
)

class ScreenCapturer(
    private val context: Context,
    private val projection: MediaProjection,
) {
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastEmit = 0L

    @SuppressLint("WrongConstant")
    fun start(fps: Int, onFrame: (Frame) -> Unit) {
        val metrics = DisplayMetrics()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        // Capture at half resolution. OCR only needs to read a symbol and a
        // timeframe label, and halving the pixels roughly quarters the copy
        // cost per frame — this is the main battery lever in the whole app.
        val w = metrics.widthPixels / 2
        val h = metrics.heightPixels / 2

        thread = HandlerThread("capture").also { it.start(); handler = Handler(it.looper) }
        val minIntervalMs = 1000L / fps.coerceIn(1, 10)

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).also { r ->
            r.setOnImageAvailableListener({ ir ->
                val image: Image? = ir.acquireLatestImage()
                if (image == null) return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    // Throttle here rather than at the VirtualDisplay: the
                    // display pushes frames on every screen change, and
                    // converting each one is what cooks the battery.
                    if (now - lastEmit < minIntervalMs) return@setOnImageAvailableListener
                    lastEmit = now
                    onFrame(toFrame(image, w, h))
                } finally {
                    image.close() // never leak — the reader stalls after 2 unclosed images
                }
            }, handler)
        }

        display = projection.createVirtualDisplay(
            "overlay-capture",
            w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler,
        )
    }

    private fun toFrame(image: Image, w: Int, h: Int): Frame {
        val plane = image.planes[0]
        // Row stride is padded to a hardware-friendly width, so a naive copy
        // of w*4 bytes per row skews the image diagonally. The padding has to
        // be accounted for explicitly.
        val rowPadding = plane.rowStride - plane.pixelStride * w
        val bmp = Bitmap.createBitmap(
            w + rowPadding / plane.pixelStride, h, Bitmap.Config.ARGB_8888,
        )
        bmp.copyPixelsFromBuffer(plane.buffer)
        val cropped = Bitmap.createBitmap(bmp, 0, 0, w, h)
        if (cropped !== bmp) bmp.recycle()
        return Frame(cropped, isBlank = isEffectivelyBlank(cropped), widthPx = w, heightPx = h)
    }

    /**
     * Sample a sparse grid rather than every pixel — a FLAG_SECURE frame is
     * uniformly black, so a few dozen samples settle it, and doing this per
     * frame at full resolution would cost more than the capture.
     */
    private fun isEffectivelyBlank(bmp: Bitmap): Boolean {
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        var max = 0
        var x = 0
        while (x < bmp.width) {
            var y = 0
            while (y < bmp.height) {
                val p = bmp.getPixel(x, y)
                val lum = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
                if (lum > max) max = lum
                if (max > 12) return false
                y += stepY
            }
            x += stepX
        }
        return true
    }

    fun stop() {
        display?.release(); display = null
        reader?.close(); reader = null
        thread?.quitSafely(); thread = null; handler = null
    }
}
