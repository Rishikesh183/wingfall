package app.wingfall

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/** What the phone says about a language. [problem] is what to tell the user if it can't be used yet. */
internal enum class SpeechSupport(val problem: Int? = null) {
    INSTALLED,
    PENDING(R.string.voice_error_language_pending),
    DOWNLOADABLE(R.string.voice_error_language_download),
    UNAVAILABLE(R.string.voice_error_language_unavailable),
    UNSUPPORTED(R.string.voice_error_language_unsupported),
    /** The report leaves it open. Trying is the only way to find out. */
    UNKNOWN,
    /** This Android can't report it. */
    LEGACY
}

internal fun speechSupport(
    languageTag: String?, installed: List<String>, pending: List<String>, downloadable: List<String>
): SpeechSupport {
    val wanted = languageTag?.let(SpeechLanguage::parse) ?: return SpeechSupport.UNKNOWN
    val reports = listOf(
        SpeechSupport.INSTALLED to installed, SpeechSupport.PENDING to pending, SpeechSupport.DOWNLOADABLE to downloadable
    )
    return reports.firstOrNull { (_, tags) -> tags.any { SpeechLanguage.parse(it) == wanted } }?.first ?: SpeechSupport.UNKNOWN
}

internal fun speechIntent(languageTag: String?): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    .apply { if (languageTag != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag) }

private const val PACK_LIST_MS = 2_500L
private const val PACK_CHECK_MS = 600L
private const val LONGEST_SENTENCE_MS = 12_000L

/**
 * Asks which language packs there are. No sound is recorded and nothing is downloaded.
 * [answer] is called exactly once, with a report or an error code. Neither means that no answer came in time.
 */
private fun SpeechRecognizer.askSupport(
    context: Context, languageTag: String?, within: Long, clock: Handler, answer: (RecognitionSupport?, Int?) -> Unit
) {
    var open = true
    fun settle(report: RecognitionSupport?, error: Int?) {
        if (open) {
            open = false
            answer(report, error)
        }
    }
    clock.postDelayed({ settle(null, null) }, within)
    checkRecognitionSupport(speechIntent(languageTag), context.mainExecutor, object : RecognitionSupportCallback {
        override fun onSupportResult(support: RecognitionSupport) = settle(support, null)
        override fun onError(error: Int) = settle(null, error)
    })
}

/** Lists the installed languages, or null if the phone doesn't tell. Returns how to stop asking. */
internal fun checkSpeechPacks(context: Context, result: (List<String>?) -> Unit): () -> Unit {
    val recognizer = if (Build.VERSION.SDK_INT < 33) null
        else runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrNull()
    if (recognizer == null) {
        result(null)
        return {}
    }
    val clock = Handler(Looper.getMainLooper())
    var asking = true
    fun stop() {
        if (!asking) return
        asking = false
        clock.removeCallbacksAndMessages(null)
        recognizer.destroy()
    }
    fun finish(tags: List<String>?) {
        if (!asking) return
        stop()
        result(tags)
    }
    try {
        recognizer.askSupport(context, null, PACK_LIST_MS, clock) { report, _ -> finish(report?.installedOnDeviceLanguages) }
    } catch (_: RuntimeException) {
        finish(null)
    }
    return ::stop
}

/** Android's own recognizer, in the version that never sends the sound anywhere. */
internal class PhoneVoiceInput(private val context: Context) : VoiceInput {
    private val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    private val clock = Handler(Looper.getMainLooper())
    private var started = false

    override fun checkLocale(languageTag: String?, result: (SpeechSupport) -> Unit) {
        if (Build.VERSION.SDK_INT < 33) return result(SpeechSupport.LEGACY)
        var told = false
        fun tell(support: SpeechSupport) {
            if (!told) {
                told = true
                result(support)
            }
        }
        try {
            recognizer.askSupport(context, languageTag, PACK_CHECK_MS, clock) { report, error ->
                tell(when {
                    report != null -> speechSupport(languageTag, report.installedOnDeviceLanguages,
                        report.pendingOnDeviceLanguages, report.supportedOnDeviceLanguages)
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> SpeechSupport.UNSUPPORTED
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> SpeechSupport.UNAVAILABLE
                    else -> SpeechSupport.UNKNOWN
                })
            }
        } catch (failure: RuntimeException) {
            if (failure is SecurityException) throw failure
            tell(SpeechSupport.UNKNOWN)
        }
    }

    override fun listen(listener: VoiceInput.Listener, languageTag: String?) {
        recognizer.setRecognitionListener(Relay(listener))
        clock.postDelayed(listener::timeout, LONGEST_SENTENCE_MS)
        started = true
        recognizer.startListening(speechIntent(languageTag))
    }

    override fun cancel() {
        clock.removeCallbacksAndMessages(null)
        if (started) recognizer.cancel()
    }

    override fun destroy() {
        clock.removeCallbacksAndMessages(null)
        recognizer.destroy()
    }

    /** Passes Android's callbacks on, and notes in debug builds how long each part took. */
    private class Relay(private val listener: VoiceInput.Listener) : RecognitionListener {
        private val asked = SystemClock.elapsedRealtime()
        private var silentSince = 0L
        private var heardSomething = false

        private fun note(what: String, since: Long = asked) {
            if (BuildConfig.DEBUG) Log.d("WingfallSpeech", "$what ms=${SystemClock.elapsedRealtime() - since}")
        }

        private fun Bundle?.words() = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

        override fun onReadyForSpeech(params: Bundle?) {
            note("ready")
            listener.ready()
        }

        override fun onBeginningOfSpeech() = listener.ready()
        override fun onRmsChanged(rmsdB: Float) = listener.level(rmsdB)

        override fun onPartialResults(partialResults: Bundle?) {
            val words = partialResults.words()
            if (!heardSomething && !words.isNullOrBlank()) {
                heardSomething = true
                note("first_partial")
            }
            listener.partial(words)
        }

        override fun onEndOfSpeech() {
            silentSince = SystemClock.elapsedRealtime()
            listener.processing()
        }

        override fun onResults(results: Bundle?) {
            if (silentSince > 0) note("end_to_final", silentSince)
            note("request_to_final")
            listener.result(results.words())
        }

        override fun onError(error: Int) = listener.error(error)
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
