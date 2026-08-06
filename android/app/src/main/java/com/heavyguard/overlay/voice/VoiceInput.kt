package com.heavyguard.overlay.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/**
 * Listens for the trader's question.
 *
 * Deliberately NOT always-on. Continuous recognition would mean an app holding
 * the microphone open for an entire trading session — a battery and privacy
 * cost that is not repaid, since the trader speaks maybe twice an hour. It is
 * armed explicitly, listens for one utterance, and releases the mic.
 *
 * The recogniser also cannot run while the narrator is talking: it would hear
 * the synthesised voice through the speaker and transcribe the analysts back to
 * themselves. OverlayService silences the narrator before arming this.
 */
class VoiceInput(private val context: Context) {

    interface Listener {
        fun onHeard(text: String)
        fun onFailed(reason: String)
    }

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun listen(listener: Listener) {
        if (listening) return
        if (!isAvailable()) {
            listener.onFailed("זיהוי דיבור לא זמין במכשיר הזה")
            return
        }
        cancel()

        val r = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        listening = true

        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onResults(results: Bundle?) {
                listening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                release()
                if (text.isNullOrEmpty()) listener.onFailed("לא הצלחתי לשמוע")
                else listener.onHeard(text)
            }

            override fun onError(error: Int) {
                listening = false
                release()
                listener.onFailed(describe(error))
            }
        })

        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // Prefer on-device where the engine supports it: this is a
                // trader talking about their own positions, and it should not
                // leave the phone if it does not have to.
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            },
        )
    }

    /** Errors the user can act on say what to do; the rest stay generic. */
    private fun describe(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "לא שמעתי כלום"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "אין הרשאת מיקרופון"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "אין חיבור לזיהוי דיבור"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "המיקרופון תפוס"
        else -> "זיהוי הדיבור נכשל"
    }

    fun cancel() {
        listening = false
        release()
    }

    private fun release() {
        // A SpeechRecognizer holds the microphone until destroyed; leaking one
        // means every later attempt fails with ERROR_RECOGNIZER_BUSY.
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }
}
