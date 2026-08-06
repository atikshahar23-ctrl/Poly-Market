package com.heavyguard.overlay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import com.heavyguard.overlay.MainActivity
import com.heavyguard.overlay.R
import com.heavyguard.overlay.capture.ScreenCapturer
import com.heavyguard.overlay.data.OverlayRepository
import com.heavyguard.overlay.data.Prefs
import com.heavyguard.overlay.ui.OverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The overlay's host: a foreground service that owns the floating window, the
 * screen capture session, and the data feed.
 *
 * Ordering here is not stylistic. On Android 14+ the MediaProjection token
 * cannot be redeemed until a foreground service of type `mediaProjection` is
 * already running — `getMediaProjection()` throws SecurityException otherwise.
 * So: startForeground() first, projection second. The reverse order is the
 * single most common way this class fails on a modern device.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.heavyguard.overlay.START"
        const val ACTION_STOP = "com.heavyguard.overlay.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val CHANNEL_ID = "overlay_status"
        private const val NOTIFICATION_ID = 4711
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: OverlayView? = null
    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var scope: CoroutineScope? = null
    private var feedJob: Job? = null

    /**
     * Android 14 requires a registered callback on every MediaProjection.
     * Without it the projection is torn down almost immediately with a
     * confusing "no callback registered" message in logcat.
     */
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The user revoked the capture from the system UI. Keep the overlay
            // alive — it still has the API feed, which is where the numbers
            // come from anyway — and just stop reading the screen.
            capturer?.stop()
            capturer = null
            overlayView?.setCaptureAvailable(false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // 1. Foreground FIRST — see the class comment.
        startForegroundCompat()

        // 2. Only now is it legal to redeem the projection token.
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData: Intent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            }

        if (resultCode != 0 && resultData != null && projection == null) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mpm.getMediaProjection(resultCode, resultData)?.apply {
                registerCallback(projectionCallback, null)
            }
        }

        showOverlay()
        // startFeed() creates the coroutine scope that startCapture()'s frame
        // callback posts onto — so it has to come first, or the first frames
        // are silently dropped on a null scope.
        startFeed()
        startCapture()
        return START_STICKY
    }

    // ── the floating window ────────────────────────────────────────────────

    private fun showOverlay() {
        if (overlayView != null) return
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val type =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

        // The window is a STRIP, not the screen. Android marks a touch as
        // obscured whenever another window overlaps it, and exchange apps call
        // setFilterTouchesWhenObscured(true) — so they drop every obscured
        // touch. FLAG_NOT_TOUCHABLE does NOT save us here: it stops this window
        // consuming touches, but the window still obscures, and the app below
        // still refuses them. A MATCH_PARENT height therefore makes the whole
        // exchange app untappable. Only the banner's own height may be covered.
        val heightPx = (OverlayView.HEIGHT_DP * resources.displayMetrics.density).toInt()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            heightPx,
            type,
            // NOT_FOCUSABLE keeps the keyboard and back button with the app
            // underneath. NOT_TOUCHABLE lets taps inside the strip fall through
            // to it too — necessary, but as noted above not sufficient alone.
            // No FLAG_LAYOUT_NO_LIMITS: the strip should respect the status and
            // navigation bars rather than tuck underneath them.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = when (Prefs.position(this@OverlayService)) {
                Prefs.POS_BOTTOM -> Gravity.BOTTOM or Gravity.START
                else -> Gravity.TOP or Gravity.START
            }
        }

        overlayView = OverlayView(this).also { windowManager.addView(it, params) }
    }

    // ── screen capture ─────────────────────────────────────────────────────

    private fun startCapture() {
        val p = projection ?: return
        if (capturer != null) return
        capturer = ScreenCapturer(this, p).also { c ->
            // 2–3 frames a second is plenty to notice that the user switched
            // symbol or timeframe, and it is the difference between a warm
            // phone and a hot one. This never reads prices off the screen —
            // those come from the API.
            c.start(fps = 2) { frame ->
                overlayView?.setCaptureAvailable(!frame.isBlank)
                if (frame.isBlank) return@start
                scope?.launch {
                    OverlayRepository.onFrame(frame)
                }
            }
        }
    }

    // ── the data feed ──────────────────────────────────────────────────────

    private fun startFeed() {
        if (scope != null) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        feedJob = s.launch {
            OverlayRepository.stream().collect { state ->
                overlayView?.post { overlayView?.render(state) }
            }
        }
    }

    // ── notification ───────────────────────────────────────────────────────

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    // LOW: the notification is legally required to exist and be
                    // visible, but it must never buzz — it sits there for the
                    // whole session.
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) }
            )
        }

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val n: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_stat_overlay)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    override fun onDestroy() {
        feedJob?.cancel()
        scope?.cancel()
        scope = null
        capturer?.stop()
        capturer = null
        // Unregister before stop(), or the callback can fire into a dead service.
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        overlayView?.let { runCatching { windowManager.removeView(it) } }
        overlayView = null
        super.onDestroy()
    }
}
