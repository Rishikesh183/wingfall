package app.wingfall

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock.elapsedRealtime
import android.util.Log
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** How a running task reports back to the conversation that started it. */
internal interface SpokenJob {
    fun finished(message: String, mood: DriftMood, pointWindow: Int? = null)
    /** The drawing stays on screen while the conversation goes on. */
    fun keepDrawing(message: String)
    fun dismissDrawing()
    /** The task needs its own screen, so the conversation gives way. */
    fun handoff()
}

/**
 * Back-and-forth conversation. Runs on the main thread, where Android's speech
 * recogniser must be used.
 *
 * The wait between the user stopping and the answer starting is kept short by
 * overlapping the work: a reply is requested during the pause that ends a turn,
 * and speaking begins with its first clause.
 */
internal class TalkSession(
    private val controls: ControlService,
    private val model: ModelSession,
    private val over: (reason: Int, keepResult: Boolean) -> Unit
) {
    private class Turn(val text: String, val lastWordAt: Long, val early: Reply? = null)
    private class Reply(val said: String, val words: Channel<String>, val job: Job)
    private class JobEnd(val message: String, val mood: DriftMood, val window: Int?, val instead: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + controls.mainExecutor.asCoroutineDispatcher() +
        CoroutineExceptionHandler { _, error ->
            Log.e(TAG, "talk ended by an error", error)
            controls.mainExecutor.execute { over(R.string.talk_lost, false) }
        })
    private val reader = controls.reads.asCoroutineDispatcher()
    private val history = TalkHistory()
    private val ears = Ears(controls)
    private val voice = TalkVoice(controls)
    private var strip: AgentStrip? = null
    private var drawing: SpokenJob? = null
    private var heading = controls.getString(R.string.talk_title)
    private var closed = false

    fun start() {
        show(R.string.talk_listening)
        scope.launch {
            converse()
            over(R.string.talk_ended, false)
        }
    }

    private suspend fun converse() {
        warmUp()
        voice.say(controls.getString(R.string.talk_listening))
        voice.untilQuiet()
        var turn = listen()
        while (turn != null) {
            val said = turn.text
            if (TalkPhrases.ends(said)) {
                turn.early?.job?.cancel()
                voice.say(controls.getString(R.string.talk_goodbye))
                voice.untilQuiet()
                return
            }
            turn = if (TalkPhrases.hushes(said)) {
                turn.early?.job?.cancel()
                listen()
            } else answer(turn)
        }
    }

    // The first request would otherwise also pay for the network handshake.
    private fun warmUp() {
        if (model.config.phone || model.config.provider == ModelProvider.LAPTOP) return
        scope.launch(Dispatchers.IO) { model.newRequest().listModels() }
    }

    /** Answers one turn and returns the next, or null when the user has gone quiet. */
    private suspend fun answer(turn: Turn): Turn? {
        history.add("user", turn.text)
        if (TalkPhrases.isPlainCommand(turn.text)) {
            turn.early?.job?.cancel()
            return work(turn.text)
        }
        val reply = turn.early?.takeIf { it.said.equals(turn.text, ignoreCase = true) }
            ?: run { turn.early?.job?.cancel(); request(turn.text) }
        show(turn.text, DriftMood.THINKING)

        val speaking = scope.async { speak(reply, turn.lastWordAt) }
        // With headphones the microphone cannot hear the phone, so the user may talk
        // over it. On the loudspeaker the phone would interrupt itself.
        val next = if (!hasHeadphones()) null else scope.async {
            listen(whileSpeaking = speaking) {
                reply.job.cancel()
                speaking.cancel()
                voice.stop()
            }
        }
        val asked = try {
            speaking.await()
        } catch (stopped: CancellationException) {
            if (closed) throw stopped
            null
        }
        reply.job.cancel()
        if (asked != null) {
            next?.cancelAndJoin()
            return work(history.jobFrom(turn.text, asked))
        }
        return if (next != null) next.await() else listen()
    }

    /** Asks the model on a worker thread. The words queue up until the turn is really over. */
    private fun request(said: String): Reply {
        val words = Channel<String>(Channel.UNLIMITED)
        val earlier = history.lines().let { if (it.lastOrNull()?.text == said) it.dropLast(1) else it }
        val job = scope.launch {
            val client = model.newRequest()
            try {
                val screen = if (TalkPhrases.needsScreen(said)) look() else null
                val problem = suspendCancellableCoroutine { wait ->
                    wait.invokeOnCancellation { client.cancel() }
                    Dispatchers.IO.dispatch(wait.context, Runnable {
                        val error = client.talk(earlier, said, screen) { words.trySend(it) }
                        if (wait.isActive) wait.resume(error)
                    })
                }
                words.close(problem?.let { ProviderFailure(it) })
            } finally {
                words.close()
            }
        }
        return Reply(said, words, job)
    }

    /** Reads the screen once, with the same checks a task makes before sharing it. */
    private suspend fun look(): TalkScreen = withTimeoutOrNull(1_500) {
        if (!controls.agentScreenAccess) return@withTimeoutOrNull null
        val source = withContext(reader) { controls.tree.sessionSource() }
            ?.takeUnless(controls.tree::handsOff) ?: return@withTimeoutOrNull null
        suspend fun snapshot() = withContext(reader) {
            controls.tree.agentObservation(source) { !closed }?.screen?.takeUnless { it.requiresPerson() }
        }
        val view = snapshot()?.forAgent(controls.appLabel(source.packageName)) ?: return@withTimeoutOrNull null
        var image: String? = null
        if (controls.agentVision && view.source.visionSafe) {
            val taken = suspendCancellableCoroutine { wait ->
                controls.agentImage(source) { if (wait.isActive) wait.resume(it) }
            }
            // Something private may have appeared while the picture was taken.
            image = taken?.takeIf { snapshot()?.let(view::canShareImage) == true }
        }
        history.sawScreen = true
        TalkScreen(JSONObject().put("app", view.app).put("screen", view.rows()).toString(), image)
    } ?: TalkScreen("(You cannot see the screen right now.)")

    /** Speaks a reply as it arrives. Returns the job if it was one. */
    private suspend fun speak(reply: Reply, lastWordAt: Long): String? {
        val parts = TalkReply()
        val chunks = SpeechChunker()
        val said = StringBuilder()
        fun play(piece: String) {
            val first = said.isEmpty()
            said.append(piece).append(' ')
            voice.say(piece) {
                if (first) report(elapsedRealtime() - lastWordAt)
                show(piece, DriftMood.WORKING)
            }
        }
        try {
            for (word in reply.words) chunks.add(parts.add(word)).forEach(::play)
            chunks.rest()?.let(::play)
            if (!parts.isCommand && said.isEmpty()) play(controls.getString(R.string.talk_repeat))
        } catch (failure: ProviderFailure) {
            Log.w(TAG, "reply failed: ${failure.reason}")
            play(controls.getString(PlannerResult(error = failure.reason).problem() ?: R.string.talk_repeat))
        }
        try {
            voice.untilQuiet()
        } finally {
            history.add("assistant", said.toString().trim())
        }
        return parts.command
    }

    private fun report(waited: Long) {
        Log.i(TAG, "reply started ${waited}ms after the last word")
        heading = controls.getString(R.string.talk_timing, String.format(Locale.US, "%.1f", waited / 1000.0))
    }

    /** Gives a job to the normal task loop, with all its previews and approvals. */
    private suspend fun work(goal: String): Turn? {
        ears.rest()
        voice.untilQuiet()
        val done = CompletableDeferred<JobEnd>()
        val job = object : SpokenJob {
            override fun finished(message: String, mood: DriftMood, pointWindow: Int?) {
                done.complete(JobEnd(message, mood, pointWindow))
            }
            override fun keepDrawing(message: String) {
                drawing = this
                finished(message, DriftMood.DONE)
            }
            override fun dismissDrawing() {
                if (drawing !== this || closed) return
                drawing = null
                show(R.string.talk_listening)
            }
            override fun handoff() {
                if (!done.isCompleted) over(R.string.talk_handoff, true)
            }
        }
        strip?.close()
        strip = null
        drawing = null
        val window = controls.tree.activeWindowId()
        if (window == null || !controls.beginAgent(goal, model, window, call = job)) {
            done.complete(JobEnd(controls.getString(R.string.talk_no_start), DriftMood.ERROR, null))
        }
        val watcher = scope.launch { listenForStop(done) }
        val end = try {
            done.await()
        } finally {
            watcher.cancel()
            ears.rest()
        }
        if (closed) return null
        if (end.instead != null) {
            controls.collapse()
            history.add("assistant", "(I stopped that: $goal)")
            show(R.string.talk_listening)
            return if (end.instead.isEmpty()) listen() else Turn(end.instead, elapsedRealtime())
        }
        // An answer can quote the screen, so it counts as screen text from here on.
        if (end.mood == DriftMood.DONE && controls.agentScreenAccess) history.sawScreen = true
        history.add("assistant", end.message)
        if (drawing == null) show(end.message, end.mood, end.window)
        voice.say(end.message)
        voice.untilQuiet()
        return listen(keepCaption = true)
    }

    /** While a job runs, only a clear "stop" or "no, do this instead" counts. */
    private suspend fun listenForStop(done: CompletableDeferred<JobEnd>) {
        val words = TurnDetector()
        var listening = false
        var resumeAt = 0L
        while (!done.isCompleted) {
            val now = elapsedRealtime()
            if (controls.voiceReview.active || controls.localVoice.isListening) {
                // The spoken approval needs the microphone.
                if (listening) ears.rest()
                listening = false
                words.clear()
            } else if (!listening && now >= resumeAt) {
                listening = true
                ears.listen({ words.hear(it, elapsedRealtime()) }) {
                    listening = false
                    resumeAt = elapsedRealtime() + RETRY_MS
                }
            }
            (words.poll(now) as? TurnDetector.Event.Finish)?.let { heard ->
                TalkPhrases.interrupts(heard.text)?.let { done.complete(JobEnd("", DriftMood.PAUSED, null, it)) }
                words.clear()
                ears.rest()
                listening = false
            }
            delay(TICK_MS)
        }
    }

    /** Listens for one turn. Null means a long silence or a dead microphone. */
    private suspend fun listen(
        whileSpeaking: Job? = null, keepCaption: Boolean = false, onInterrupt: () -> Unit = {}
    ): Turn? = coroutineScope {
        val detector = TurnDetector()
        val finished = CompletableDeferred<String?>()
        var early: Reply? = null
        var idleSince = elapsedRealtime()
        var restartAt = 0L
        var failures = 0
        var interrupted = whileSpeaking == null
        // True while the phone is talking and nobody has cut in.
        fun onlyOverhearing() = !interrupted && whileSpeaking?.isActive == true

        fun hear(text: String) {
            failures = 0
            val before = detector.text
            detector.hear(text, elapsedRealtime())
            // One stray word is usually a cough or an "mm-hm".
            if (onlyOverhearing() && (detector.text.split(' ').size >= 2 || TalkPhrases.hushes(detector.text))) {
                interrupted = true
                onInterrupt()
            }
            if (!onlyOverhearing() && detector.text != before) {
                drawing = null
                show(detector.text, DriftMood.LISTENING)
            }
        }
        fun open() = ears.listen(::hear) { end ->
            if (onlyOverhearing()) detector.clear()
            when {
                detector.text.isNotEmpty() -> finished.complete(detector.text)
                end == Ears.End.DENIED -> finished.complete(null)
                // Hearing nothing is normal. Anything else gets a few tries.
                end == Ears.End.FAILED && ++failures > MAX_FAILURES -> finished.complete(null)
                else -> restartAt = elapsedRealtime() + RETRY_MS * failures.coerceAtLeast(1)
            }
        }
        if (whileSpeaking == null && !keepCaption) show(R.string.talk_listening)
        open()

        val ticker = launch {
            while (true) {
                delay(TICK_MS)
                val now = elapsedRealtime()
                if (whileSpeaking?.isActive == true) idleSince = now
                if (restartAt in 1..now) {
                    restartAt = 0
                    open()
                }
                when (val event = detector.poll(now)) {
                    is TurnDetector.Event.Prepare -> if (!onlyOverhearing()) {
                        early?.job?.cancel()
                        early = if (needsNoModel(event.text)) null else request(event.text)
                    }
                    is TurnDetector.Event.Finish ->
                        if (onlyOverhearing()) detector.clear() else finished.complete(event.text)
                    null -> if (detector.text.isEmpty() && now - idleSince > QUIET_MS) finished.complete(null)
                }
            }
        }
        try {
            val text = finished.await()
            if (text == null) early?.job?.cancel()
            text?.let { Turn(it, detector.changedAt, early) }
        } catch (stopped: CancellationException) {
            early?.job?.cancel()
            throw stopped
        } finally {
            ticker.cancel()
            ears.rest()
        }
    }

    private fun needsNoModel(text: String) =
        TalkPhrases.ends(text) || TalkPhrases.hushes(text) || TalkPhrases.isPlainCommand(text)

    private fun hasHeadphones() = controls.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADPHONES }

    private fun show(message: Int) = show(controls.getString(message), DriftMood.LISTENING)

    private fun show(message: String, mood: DriftMood, pointWindow: Int? = null) {
        if (closed || drawing != null) return
        val line = strip ?: try {
            controls.liveStrip(pointWindow).also { strip = it }
        } catch (_: RuntimeException) {
            return over(R.string.talk_ended, false)
        }
        line.update(mood, heading, message, R.string.talk_end) { over(R.string.talk_ended, false) }
    }

    /** The display turned or resized, so the caption needs a new place. */
    fun moved() {
        if (strip == null) return
        strip?.close()
        strip = null
        show(R.string.talk_listening)
    }

    fun close(keepResult: Boolean) {
        if (closed) return
        closed = true
        scope.cancel()
        ears.close()
        voice.close()
        strip?.close()
        strip = null
        drawing = null
        if (!keepResult) controls.collapse()
    }

    private companion object {
        const val TAG = "WingfallTalk"
        const val TICK_MS = 50L
        const val RETRY_MS = 200L
        const val MAX_FAILURES = 5
        const val QUIET_MS = 60_000L
        val HEADPHONES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET
        )
    }
}
