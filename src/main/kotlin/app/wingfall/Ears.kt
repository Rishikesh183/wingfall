package app.wingfall

import android.content.Context
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer

/**
 * The phone's own speech engine, kept open so that turns can follow each other
 * without a new connection. Audio never leaves the phone. Main thread only.
 */
internal class Ears(private val context: Context) : AutoCloseable {
    enum class End { HEARD, QUIET, FAILED, DENIED }

    private var engine: SpeechRecognizer? = null
    private var turn = 0

    fun listen(heard: (String) -> Unit, ended: (End) -> Unit) {
        val id = ++turn
        val recognizer = try {
            engine ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { engine = it }
        } catch (_: RuntimeException) {
            return ended(End.FAILED)
        }
        fun finish(end: End) {
            if (id != turn) return
            turn++
            ended(end)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(partialResults: Bundle?) {
                if (id == turn) words(partialResults)?.let(heard)
            }
            override fun onResults(results: Bundle?) {
                if (id != turn) return
                val text = words(results)
                text?.let(heard)
                finish(if (text == null) End.QUIET else End.HEARD)
            }
            override fun onError(error: Int) = finish(when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> End.QUIET
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> End.DENIED
                else -> End.FAILED
            })
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        try {
            recognizer.startListening(speechIntent(VoicePreference.language.tag))
        } catch (_: SecurityException) {
            finish(End.DENIED)
        } catch (_: RuntimeException) {
            finish(End.FAILED)
        }
    }

    /** Stops the microphone. Late results from the old turn are ignored. */
    fun rest() {
        turn++
        runCatching { engine?.cancel() }
    }

    override fun close() {
        turn++
        runCatching { engine?.destroy() }
        engine = null
    }

    private fun words(results: Bundle?) = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        fun available(context: Context) =
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
    }
}
