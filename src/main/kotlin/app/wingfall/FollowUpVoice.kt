package app.wingfall

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * The turns of a hands-free conversation: the user speaks, Drift works, Drift waits a moment, and the
 * user may speak again. Each turn can only follow the one before it, and all of them share one time limit.
 */
internal class FollowUpVoice(private val now: () -> Long) {
    companion object {
        const val LIMIT_MS = 120_000L
    }

    private enum class Turn { USER, DRIFT, PAUSE }

    private val end = now() + LIMIT_MS
    private var turn: Turn? = Turn.USER

    val live get() = turn != null && now() < end
    val listening get() = live && turn == Turn.USER

    fun submit() = pass(Turn.USER, Turn.DRIFT)
    fun complete() = pass(Turn.DRIFT, Turn.PAUSE)
    fun resume() = pass(Turn.PAUSE, Turn.USER)

    fun stop() {
        turn = null
    }

    private fun pass(from: Turn, to: Turn): Boolean {
        val allowed = live && turn == from
        if (allowed) turn = to
        return allowed
    }
}

private val endsListening = setOf("stop listening", "stop hands-free")

internal fun isVoiceFollowUpStop(text: String): Boolean {
    val words = text.trim { it.isWhitespace() || it in ".!?।" }
    return words.lowercase() in endsListening || parseCommand(words) == Command.Stop
}

private const val BEFORE_NEW_PANEL_MS = 900L
private const val BESIDE_ANSWER_MS = 280L

/**
 * Lets the user go on speaking without touching the phone. It only begins after they tapped the
 * microphone, and ends with anything that changes what they agreed to: another model, other access, a
 * locked phone, another app or simply time.
 */
internal class HandsFree(private val service: ControlService) {
    private class Talk(val model: ModelSession, val voice: LocalVoice) {
        val access = model.access
        val turns = FollowUpVoice(SystemClock::elapsedRealtime)
    }

    private val main = Handler(Looper.getMainLooper())
    private var talk: Talk? = null
    /** Turns the microphone on again after a pause. */
    private var next: Runnable? = null

    private fun Talk.allowed(): Boolean {
        val sameModel = ModelSession.current === model && model.access == access && model.config.isValid
        // Models that listen by themselves have a call of their own.
        if (!turns.live || !sameModel || model.config.isRealtime) return false
        return ControlService.connected === service && service.followUpVoiceEnabled && !VoiceService.talking &&
            service.mayListen() && service.awake()
    }

    fun begin(model: ModelSession, voice: LocalVoice): Boolean {
        end()
        val started = Talk(model, voice).takeIf { it.allowed() } ?: return false
        talk = started
        main.postDelayed({ if (talk === started) service.showHandle() }, FollowUpVoice.LIMIT_MS)
        return true
    }

    /** The microphone may be on now, over the app that the conversation is about. */
    fun mayHear(model: ModelSession, app: SelectionSource): Boolean {
        val now = talk ?: return false
        return now.model === model && now.allowed() && now.turns.listening && inFront(app)
    }

    fun inFront(app: SelectionSource) = service.tree.activeWindowId() == app.windowId && !service.keyboardVisible()

    /** What the user said goes to a task. */
    fun submit(model: ModelSession): Boolean {
        val now = talk ?: return false
        return now.model === model && now.allowed() && now.turns.submit()
    }

    /** Listens again after [run], beside its answer if that stays on the screen. */
    fun afterTask(run: TaskRun, app: SelectionSource, keepAnswer: Boolean): Boolean {
        val now = talk ?: return false
        if (!service.isRunning(run) || !now.allowed() || !now.turns.complete()) return false
        val hear = Runnable {
            next = null
            if (talk !== now || !service.isRunning(run)) return@Runnable
            if (!now.allowed() || !inFront(app) || !now.turns.resume()) {
                service.showHandle()
            } else if (!keepAnswer) {
                service.listenAgain(now.voice, app, run.completedContext())
            } else if (!run.resumeAnswer(now.voice)) end()
        }
        next = hear
        if (now.voice === service.localVoice) service.prepareVoice()
        // Otherwise it would hear itself.
        service.replies.afterSpeech {
            if (next === hear) main.postDelayed(hear, if (keepAnswer) BESIDE_ANSWER_MS else BEFORE_NEW_PANEL_MS)
        }
        return true
    }

    /** The user switched it off in the settings. */
    fun turnOff() {
        if (talk != null) service.showHandle()
    }

    fun end() {
        talk?.turns?.stop()
        talk = null
        next = null
        main.removeCallbacksAndMessages(null)
    }
}

internal fun ControlService.mayListen() =
    microphoneAllowed
