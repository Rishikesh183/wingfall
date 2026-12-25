package app.wingfall

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred

/**
 * Speaks a reply piece by piece while the rest is still being written.
 * Separate from ReplySpeaker, whose job is one finished sentence at a time.
 */
internal class TalkVoice(context: Context) : AutoCloseable {
    private class Piece(val text: String, val started: () -> Unit)

    private val main = Handler(Looper.getMainLooper())
    private val waiting = LinkedHashMap<String, Piece>()
    private var idle: CompletableDeferred<Unit>? = null
    private var count = 0
    private var ready = false
    private var failed = false
    private val engine: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post { opened(status == TextToSpeech.SUCCESS) }
    }

    val speaking get() = waiting.isNotEmpty()

    private fun opened(works: Boolean) {
        val locale = VoicePreference.language.tag?.let(Locale::forLanguageTag) ?: Locale.getDefault()
        if (!works || !runCatching { engine.selectOfflineVoice(locale) }.getOrDefault(false)) {
            failed = true
            return stop()
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { main.post { waiting[id]?.started?.invoke() } }
            override fun onDone(id: String?) { main.post { finished(id) } }
            @Deprecated("Required for older engines")
            override fun onError(id: String?) { main.post { finished(id) } }
            override fun onStop(id: String?, interrupted: Boolean) { main.post { finished(id) } }
        })
        ready = true
        waiting.toList().forEach { (id, piece) -> play(id, piece) }
    }

    /** Adds to the queue; the first piece starts at once. */
    fun say(text: String, started: () -> Unit = {}) {
        if (failed || text.isBlank()) return
        val id = "talk-${++count}"
        val piece = Piece(text, started)
        waiting[id] = piece
        if (ready) play(id, piece)
        // An engine can lose a callback. Never leave the conversation waiting for it.
        main.postDelayed({ finished(id) }, 8_000L + waiting.values.sumOf { it.text.length } * 120L)
    }

    private fun play(id: String, piece: Piece) {
        if (engine.speak(piece.text, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) finished(id)
    }

    private fun finished(id: String?) {
        if (waiting.remove(id) != null && waiting.isEmpty()) idle?.complete(Unit)
    }

    suspend fun untilQuiet() {
        if (waiting.isEmpty()) return
        val done = idle?.takeIf { it.isActive } ?: CompletableDeferred<Unit>().also { idle = it }
        done.await()
    }

    fun stop() {
        waiting.clear()
        idle?.complete(Unit)
        if (ready) runCatching { engine.stop() }
    }

    override fun close() {
        stop()
        main.removeCallbacksAndMessages(null)
        runCatching { engine.shutdown() }
    }
}
