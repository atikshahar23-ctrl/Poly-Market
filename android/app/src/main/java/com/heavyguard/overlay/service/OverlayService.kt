package com.heavyguard.overlay.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.heavyguard.overlay.MainActivity
import com.heavyguard.overlay.R
import com.heavyguard.overlay.capture.ScreenCapturer
import com.heavyguard.overlay.data.OverlayRepository
import com.heavyguard.overlay.data.Prefs
import com.heavyguard.overlay.data.Turn
import com.heavyguard.overlay.voice.Narrator
import com.heavyguard.overlay.voice.VoiceInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The two analysts, running in the background.
 *
 * There is no floating window any more, and that is the design rather than a
 * simplification. A permanent panel over a trading app costs screen space AND
 * — because Android drops any touch that another window obscures — costs the
 * trader the ability to tap what is underneath it. Audio costs neither. The
 * trader looks at their own chart, uninterrupted, and listens.
 *
 * Ordering note that survives from the windowed version: on Android 14+ the
 * MediaProjection token cannot be redeemed until a foreground service of type
 * `mediaProjection` is already running, so startForeground() comes first.
 * Screen capture is still here for one purpose only — knowing WHICH chart is
 * on screen. Every number is fetched from the exchange through the API.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.heavyguard.overlay.START"
        const val ACTION_STOP = "com.heavyguard.overlay.STOP"
        const val ACTION_TALK = "com.heavyguard.overlay.TALK"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val CHANNEL_ID = "overlay_status"
        private const val NOTIFICATION_ID = 4711

        /**
         * Gap between unprompted exchanges. Each one is an LLM call and ~15
         * seconds of speech; at 30s they would talk over their own last line
         * and the trader would mute the app within minutes.
         */
        private const val DIALOGUE_INTERVAL_MS = 60_000L
    }

    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private var narrator: Narrator? = null
    private var voiceInput: VoiceInput? = null

    /** What has been said recently, so they do not repeat themselves. */
    private val history = ArrayDeque<Turn>()
    private var status: String = ""
    private var speaking = false
    private var speakingSince = 0L
    private var reportedBlank = false
    private var sawFrame = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The user revoked capture from the system UI. The analysts keep
            // working — capture only ever supplied the symbol, and that can be
            // set by hand.
            capturer?.stop()
            capturer = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TALK -> {
                // Android requires startForeground() within seconds of ANY
                // start, including this one — a restarted process reaching
                // here without it is killed outright. And on a restart the
                // voice objects do not exist yet, so listening silently did
                // nothing. Both are why the talk button "failed".
                startForegroundCompat()
                startVoice()
                if (scope == null) startFeed()
                startListening()
                if (loopJob == null) startDialogueLoop()
                return START_STICKY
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

        startVoice()
        // startFeed() creates the scope the capture callback posts onto, so it
        // has to come first or the first frames land on a null scope.
        startFeed()
        startCapture()
        startDialogueLoop()
        return START_STICKY
    }

    // ── voice ──────────────────────────────────────────────────────────────

    private fun startVoice() {
        if (narrator != null) return
        narrator = Narrator(this).also { n ->
            n.listener = object : Narrator.Listener {
                override fun onIdle() {
                    speaking = false
                }
            }
            n.rate = Prefs.rate(this)
            n.english = Prefs.english(this)
            n.start()
        }
        voiceInput = VoiceInput(this)
    }

    /**
     * The trader pressed "דבר" on the notification.
     *
     * The narrator is silenced first, and not only for politeness: the
     * recogniser hears the phone's own speaker, and would otherwise transcribe
     * the analysts back to themselves as if the trader had said it.
     */
    private fun startListening() {
        val vi = voiceInput ?: return
        narrator?.stop()
        speaking = false
        setStatus(getString(R.string.listening))

        vi.listen(object : VoiceInput.Listener {
            override fun onHeard(text: String) {
                setStatus(text)
                requestDialogue(userMessage = text)
            }

            override fun onFailed(reason: String) {
                setStatus(reason)
            }
        })
    }

    // ── the conversation ───────────────────────────────────────────────────

    private fun startDialogueLoop() {
        if (loopJob != null) return
        val s = scope ?: return
        loopJob = s.launch {
            while (isActive) {
                requestDialogue(userMessage = null)
                delay(DIALOGUE_INTERVAL_MS)
            }
        }
    }

    private fun requestDialogue(userMessage: String?) {
        // Never stack a new exchange on top of one still being spoken — an
        // unprompted round can wait, but a direct question cannot, so it
        // overrides.
        // `speaking` is cleared by the narrator going idle, but if TTS never
        // reports back — no voice for the language, an engine that drops the
        // callbacks — the flag would stay true and they would never speak
        // again. Treat anything older than two minutes as stale.
        if (speaking && userMessage == null &&
            System.currentTimeMillis() - speakingSince < 120_000L
        ) return
        if (userMessage != null) narrator?.stop()

        OverlayRepository.requestDialogue(
            key = Prefs.llmKey(this),
            useGroq = Prefs.useGroq(this),
            english = Prefs.english(this),
            inPosition = Prefs.position(this),
            userMessage = userMessage,
            history = history.toList(),
            onResult = { dialogue ->
                speaking = true
                speakingSince = System.currentTimeMillis()
                setStatus(dialogue.turns.firstOrNull()?.text ?: "")
                dialogue.turns.forEach { t ->
                    narrator?.say(t.speaker, t.text)
                    history.addLast(t)
                    while (history.size > 6) history.removeFirst()
                }
            },
            onError = { message ->
                speaking = false
                setStatus(message)
            },
        )
    }

    // ── screen capture (symbol detection only) ─────────────────────────────

    private fun startCapture() {
        val p = projection ?: return
        if (capturer != null) return
        capturer = ScreenCapturer(this, p).also { c ->
            c.start(fps = 2) { frame ->
                // A blank frame means the app underneath marks its window
                // FLAG_SECURE — finance apps commonly do. Detection is then
                // impossible, and staying silent about it is what made the
                // analysts look broken: they sat on the default symbol while
                // the trader watched something else entirely. Say it once.
                if (frame.isBlank) {
                    if (!reportedBlank) {
                        reportedBlank = true
                        setStatus(getString(R.string.capture_blocked))
                    }
                    return@start
                }
                if (reportedBlank) { reportedBlank = false }
                sawFrame = true
                scope?.launch { OverlayRepository.onFrame(frame) }
            }
        }
    }

    private fun startFeed() {
        if (scope != null) return
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch {
            OverlayRepository.stream().collect { state ->
                // Only the symbol and connection state are surfaced now; the
                // numbers are spoken, not displayed.
                if (state.error != null) setStatus(state.error)
            }
        }
    }

    // ── notification ───────────────────────────────────────────────────────

    /**
     * The notification is the app's ONLY visible surface, so it carries the
     * controls: what was last said, a button to talk back, and a way out.
     */
    private fun setStatus(text: String) {
        status = text
        val nm = getSystemService(NotificationManager::class.java)
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val talk = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_TALK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(status.ifBlank { getString(R.string.notif_text) })
            // The last line can easily be longer than one notification row, and
            // a truncated verdict is worse than none.
            .setStyle(Notification.BigTextStyle().bigText(status.ifBlank { getString(R.string.notif_text) }))
            .setSmallIcon(R.drawable.ic_stat_overlay)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.talk), talk).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_name),
                    // LOW: required to exist and stay visible, but it updates
                    // every time someone speaks — it must never make a sound.
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) }
            )
        }

        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    override fun onDestroy() {
        loopJob?.cancel()
        scope?.cancel()
        scope = null
        voiceInput?.cancel()
        voiceInput = null
        narrator?.shutdown()
        narrator = null
        capturer?.stop()
        capturer = null
        // Unregister before stop(), or the callback can fire into a dead service.
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        super.onDestroy()
    }
}
