package com.heavyguard.overlay.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Speaks the two analysts.
 *
 * The whole product is audio now, so the thing that matters most is that the
 * listener can tell WHO is talking without being told. Two synthesised voices
 * reading the same Hebrew at the same pitch are indistinguishable after about
 * ten seconds, and the dialogue collapses into one confusing monologue.
 *
 * So voices are assigned in two passes: first try to find two genuinely
 * different Hebrew `Voice` objects from the engine, and only if the device has
 * just one do we fall back to separating them by pitch and rate. The fallback
 * is noticeably worse — it sounds like one person doing an impression — which
 * is exactly why it is the fallback and not the design.
 */
class Narrator(private val context: Context) {

    interface Listener {
        /** Fires when the queue drains, so the caller knows it is safe to listen. */
        fun onIdle()
    }

    var listener: Listener? = null

    /** User-set speech speed; each speaker keeps only a small offset on top. */
    var rate: Float = 1.0f
        set(v) { field = v.coerceIn(0.6f, 1.8f); }

    /**
     * Which voice pool to draw from. Changing it invalidates the picks — the
     * chosen Voice objects belong to the previous language and would keep
     * speaking it.
     */
    var english: Boolean = true
        set(v) {
            if (field == v) return
            field = v
            voiceA = null; voiceB = null; voiceC = null
            distinctVoices = false
            if (ready) configure()
        }

    private var tts: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayDeque<Utterance>()
    private val counter = AtomicInteger(0)

    private var voiceA: Voice? = null
    private var voiceB: Voice? = null
    private var voiceC: Voice? = null
    private var distinctVoices = false

    private data class Utterance(val speaker: String, val text: String)

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    fun start() {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            configure()
            ready = true
            // Anything queued while the engine was warming up still gets said,
            // rather than being silently lost on the first analysis of a session.
            synchronized(pending) {
                while (pending.isNotEmpty()) speakNow(pending.removeFirst())
            }
        }
    }

    private fun configure() {
        val engine = tts ?: return
        engine.language = if (english) ENGLISH else HEBREW

        // Prefer two real voices. `name` is the only reliable discriminator —
        // quality and latency fields are frequently identical across voices.
        val hebrew = runCatching {
            engine.voices.orEmpty()
                .filter {
                    it.locale.language == (if (english) ENGLISH else HEBREW).language &&
                        !it.isNetworkConnectionRequired
                }
                .sortedBy { it.name }
        }.getOrDefault(emptyList())

        if (hebrew.size >= 2) {
            voiceA = hebrew.first()
            voiceB = hebrew.last()
            // Reuven gets the middle voice where a third exists; otherwise he
            // shares Tal's and is separated by pitch below. Three speakers on
            // two voices is still clearer than three on one.
            voiceC = if (hebrew.size >= 3) hebrew[hebrew.size / 2] else hebrew.first()
            distinctVoices = voiceA?.name != voiceB?.name
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) = checkIdle()

            @Deprecated("Required by the base class; the newer overload also fires.")
            override fun onError(utteranceId: String?) = checkIdle()

            override fun onError(utteranceId: String?, errorCode: Int) = checkIdle()
        })
    }

    private fun checkIdle() {
        if (tts?.isSpeaking == true) return
        abandonFocus()
        listener?.onIdle()
    }

    /** Queue one analyst's line. `speaker` is the id the server sends ("tal"/"amit"). */
    fun say(speaker: String, text: String) {
        val u = Utterance(speaker, text)
        if (!ready) {
            synchronized(pending) { pending.addLast(u) }
            return
        }
        speakNow(u)
    }

    private fun speakNow(u: Utterance) {
        val engine = tts ?: return
        requestFocus()

        val isA = u.speaker == "tal"
        val isReuven = u.speaker == "reuven"
        if (distinctVoices) {
            engine.voice = if (isReuven) voiceC else if (isA) voiceA else voiceB
            // Even with two real voices, a small offset helps on engines whose
            // "different" voices are close relatives.
            // Reuven sits deliberately lower and slower — the money voice
            // should not sound like either of the chart voices.
            engine.setPitch(if (isReuven) 0.86f else if (isA) 1.0f else 1.12f)
            engine.setSpeechRate(((if (isReuven) 0.95f else 1.0f) * rate).coerceIn(0.4f, 2.5f))
        } else {
            // Single-voice device: separate them as far as is still natural.
            // Past roughly ±0.25 the synthesiser starts sounding damaged.
            engine.setPitch(if (isReuven) 0.72f else if (isA) 0.9f else 1.18f)
            engine.setSpeechRate(((if (isReuven) 0.93f else if (isA) 1.0f else 1.08f) * rate).coerceIn(0.4f, 2.5f))
        }

        engine.speak(
            u.text,
            // QUEUE_ADD, never QUEUE_FLUSH: the turns are a conversation, and
            // flushing would cut one analyst off mid-sentence with the other's
            // reply — the single most disorienting thing this could do.
            TextToSpeech.QUEUE_ADD,
            null,
            "u${counter.incrementAndGet()}",
        )
    }

    /** Drop everything unsaid. Used when the trader speaks — they take priority. */
    fun stop() {
        tts?.stop()
        synchronized(pending) { pending.clear() }
        abandonFocus()
    }

    fun isSpeaking(): Boolean = tts?.isSpeaking == true

    // ── audio focus ────────────────────────────────────────────────────────

    /**
     * Ducks music rather than pausing it. Someone watching a chart for an hour
     * is quite likely listening to something, and a commentary app that stops
     * their music every thirty seconds gets uninstalled the same day.
     */
    private fun requestFocus() {
        if (focusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        focusRequest = req
        audio.requestAudioFocus(req)
    }

    private fun abandonFocus() {
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    fun shutdown() {
        abandonFocus()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }

    private companion object {
        val HEBREW: Locale = Locale.forLanguageTag("he-IL")
        val ENGLISH: Locale = Locale.US
    }
}
