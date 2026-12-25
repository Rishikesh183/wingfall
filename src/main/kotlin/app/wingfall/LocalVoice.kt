package app.wingfall

import android.content.Context
import android.speech.SpeechRecognizer
import app.wingfall.LocalVoice.Feedback

/** Something that can hear one sentence. It is opened for each sentence and closed after it. */
internal interface VoiceInput {
    interface Listener : Feedback {
        fun partial(text: String?)
        fun result(text: String?)
        fun error(code: Int)
        fun timeout()
    }

    /** Finds out whether it knows a language, without listening. */
    fun checkLocale(languageTag: String?, result: (SpeechSupport) -> Unit) = result(SpeechSupport.LEGACY)

    fun listen(listener: Listener, languageTag: String?)
    fun cancel()
    fun destroy()
}

/**
 * Hears one sentence at a time, on the phone itself. For the main thread only.
 *
 * Android may still deliver what it heard after it was told to stop. Every sentence therefore checks
 * that it is still [current] before it passes anything on, and stops being that before it is closed.
 */
class LocalVoice internal constructor(
    private val message: (Int) -> String,
    private val hasEngine: () -> Boolean = { true },
    private val openInput: () -> VoiceInput?
) {
    constructor(context: Context) : this(
        context::getString,
        { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) },
        { PhoneVoiceInput(context) }
    )

    /** What the user can see while speaking. */
    internal interface Feedback {
        fun ready()
        fun level(rmsDb: Float)
        fun processing()
    }

    private class Spare(val input: VoiceInput) {
        var support = SpeechSupport.UNKNOWN
    }

    private var spare: Spare? = null
    private var current: Sentence? = null

    val isListening: Boolean get() = current != null

    var language: SpeechLanguage = SpeechLanguage.DEVICE
        set(value) {
            if (value != field) cancel()
            field = value
        }

    /** Whether this phone can turn speech into text by itself. It may still not know the [language]. */
    fun isAvailable(): Boolean = runCatching(hasEngine).getOrDefault(false)

    /** Opens the recognizer early, because that takes a moment. The microphone stays off. */
    internal fun prepare() {
        if (spare != null || isListening || !isAvailable()) return
        val opened = Spare(runCatching(openInput).getOrNull() ?: return)
        spare = opened
        try {
            opened.input.checkLocale(language.tag) { opened.support = it }
        } catch (_: RuntimeException) {
            cancel()
        }
    }

    fun start(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) =
        start(null, onPartial, onFinal, onError)

    /** Ends with either one [onFinal] or one [onError], unless it is cancelled. */
    internal fun start(
        feedback: Feedback?, onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit
    ) {
        val ready = spare
        spare = null
        // If the last one can't be closed, two could be listening at once.
        if (!close()) return onError(message(R.string.voice_error_recognition))
        val input = try {
            ready?.input ?: if (isAvailable()) openInput() else null
        } catch (failure: RuntimeException) {
            return onError(message(failure.reason(R.string.voice_error_open)))
        }
        if (input == null) return onError(message(R.string.voice_error_engine))

        val sentence = Sentence(input, language.tag, feedback, onPartial, onFinal, onError)
        current = sentence
        when {
            language.tag == null -> sentence.begin(SpeechSupport.LEGACY)
            // Nobody waits for the check here, or the first word would be lost.
            ready != null -> sentence.begin(ready.support)
            else -> sentence.attempt { input.checkLocale(language.tag, sentence::begin) }
        }
    }

    fun cancel() {
        close()
    }

    internal fun cancelForRestart(): Boolean = close()

    /** Lets go of the microphone. False if the recognizer didn't confirm that. */
    private fun close(): Boolean {
        val unused = spare
        val sentence = current
        spare = null
        current = null
        if (unused != null && runCatching(unused.input::destroy).isFailure) return false
        if (sentence == null) return true
        val stopped = runCatching(sentence.input::cancel).isSuccess
        val closed = runCatching(sentence.input::destroy).isSuccess
        return stopped && closed
    }

    /** Losing the permission shows up as a [SecurityException]. */
    private fun RuntimeException.reason(otherwise: Int) =
        if (this is SecurityException) R.string.voice_error_microphone else otherwise

    private enum class Stage { CHECKING, OPENING, HEARING, THINKING }

    private inner class Sentence(
        val input: VoiceInput, private val tag: String?, private val feedback: Feedback?,
        private val onPartial: (String) -> Unit, private val onFinal: (String) -> Unit, private val onError: (String) -> Unit
    ) : VoiceInput.Listener {
        private var stage = Stage.CHECKING
        private val live get() = current === this

        fun begin(support: SpeechSupport) {
            if (!live || stage != Stage.CHECKING) return
            stage = Stage.OPENING
            support.problem?.let { return fail(it) }
            attempt { input.listen(this, tag) }
        }

        inline fun attempt(step: () -> Unit) = try {
            step()
        } catch (failure: RuntimeException) {
            fail(failure.reason(R.string.voice_error_start))
        }

        private fun fail(reason: Int) {
            if (!live) return
            close()
            onError(message(reason))
        }

        override fun ready() {
            if (!live || stage >= Stage.HEARING) return
            stage = Stage.HEARING
            feedback?.ready()
        }

        override fun level(rmsDb: Float) {
            if (live && stage == Stage.HEARING && rmsDb.isFinite()) feedback?.level(rmsDb)
        }

        override fun partial(text: String?) {
            if (!live || stage == Stage.THINKING || text.isNullOrBlank()) return
            // Some recognizers send words without ever saying that they are ready.
            ready()
            if (live) onPartial(text.trim())
        }

        override fun processing() {
            if (!live || stage == Stage.THINKING) return
            stage = Stage.THINKING
            feedback?.processing()
        }

        override fun result(text: String?) {
            when {
                !live -> Unit
                text.isNullOrBlank() -> fail(R.string.voice_error_empty)
                close() -> onFinal(text.trim())
                else -> onError(message(R.string.voice_error_recognition))
            }
        }

        override fun timeout() = fail(R.string.voice_error_timeout)
        override fun error(code: Int) = fail(problems[code] ?: R.string.voice_error_recognition)
    }

    private companion object {
        val problems = mapOf(
            SpeechRecognizer.ERROR_NO_MATCH to R.string.voice_error_empty,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT to R.string.voice_error_timeout,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS to R.string.voice_error_microphone,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to R.string.voice_error_language_unsupported,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to R.string.voice_error_language_unavailable
        )
    }
}
