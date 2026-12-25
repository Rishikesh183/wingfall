package app.wingfall

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

internal fun TextToSpeech.selectOfflineVoice(locale: Locale): Boolean {
    val candidates = voices.orEmpty().filter {
        !it.isNetworkConnectionRequired && it.locale.language == locale.language &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
    }.sortedWith(compareBy({ it.locale != locale }, { it.latency }, { -it.quality }))
    return candidates.any { setVoice(it) == TextToSpeech.SUCCESS }
}

// Main-thread gate. A cancelled reply cannot reopen the mic, even after a late engine callback.
internal class PlaybackGate {
    private var generation = 0L
    var current: String? = null
        private set
    private var next: (() -> Unit)? = null

    fun begin(): String {
        cancel()
        return (++generation).toString().also { current = it }
    }

    fun after(done: () -> Unit) {
        if (current == null) done() else next = done
    }

    fun finish(id: String?) {
        if (id == null || id != current) return
        val done = next
        cancel()
        done?.invoke()
    }

    fun cancel() {
        current = null
        next = null
    }
}

internal class ReplySpeaker(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val playback = PlaybackGate()
    private var engine: TextToSpeech? = null
    private var generation = 0L
    private var ready = false
    private var pending: String? = null
    private var afterSuccess: (() -> Unit)? = null
    private val timeout = Runnable {
        runCatching { engine?.stop() }
        complete(playback.current)
    }

    private fun complete(id: String?, success: Boolean = false) {
        if (id == null || id != playback.current) return
        main.removeCallbacks(timeout)
        pending = null
        val spoken = afterSuccess
        afterSuccess = null
        playback.finish(id)
        if (success) spoken?.invoke()
    }

    fun prepare() {
        if (engine != null) return
        val version = ++generation
        engine = runCatching {
            TextToSpeech(context.applicationContext) { status ->
                main.post {
                    if (generation != version) return@post
                    if (status != TextToSpeech.SUCCESS) {
                        complete(playback.current)
                        close()
                        return@post
                    }
                    val tts = engine ?: return@post
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) { main.post { complete(utteranceId, true) } }
                        @Deprecated("Required for older engines")
                        override fun onError(utteranceId: String?) { main.post { complete(utteranceId) } }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) = onError(utteranceId)
                    })
                    ready = true
                    play()
                }
            }
        }.getOrNull()
    }

    fun speak(text: String, onSpoken: (() -> Unit)? = null) {
        stop()
        prepare()
        if (engine == null) return
        playback.begin()
        afterSuccess = onSpoken
        pending = text
        main.postDelayed(timeout, 32_000)
        if (ready) play()
    }

    private fun play() {
        val id = playback.current ?: return
        val text = pending ?: return
        val tts = engine ?: return complete(id)
        val locale = VoicePreference.language.tag?.let(Locale::forLanguageTag) ?: Locale.getDefault()
        val started = runCatching {
            tts.selectOfflineVoice(locale) &&
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
        if (!started) complete(id)
    }

    fun afterSpeech(done: () -> Unit) = playback.after(done)

    fun stop() {
        afterSuccess = null
        main.removeCallbacks(timeout)
        pending = null
        if (playback.current == null) return
        playback.cancel()
        runCatching { engine?.stop() }
    }

    override fun close() {
        stop()
        generation++
        runCatching { engine?.shutdown() }
        engine = null
        ready = false
    }
}
