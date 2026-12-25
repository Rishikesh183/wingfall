package app.wingfall

import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtime
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

private const val PAUSE_IN_SPEECH_MS = 240L
private const val PICTURE_EVERY_MS = 600L
private const val AFTER_CHANGE_MS = 90L

/** A picture together with the controls that were on screen both before and after it was taken. */
internal data class ScreenFrame(val source: ControlScreen, val image: String, val capturedAt: Long) {
    /** The picture, if it is recent and still shows [current]. */
    fun forScreen(current: ControlScreen, now: Long): String? {
        val recent = now - capturedAt in 0..PICTURE_EVERY_MS
        return if (recent && source.visionSafe && source.stillMatches(current)) image else null
    }
}

/** A first step asked for while the user was still speaking. Good only if the words didn't change. */
internal class PreparedStep(goal: String, private val client: PlannerClient? = null) {
    val turn = AgentTurn(goal, null, emptyList(), emptyList())
    @Volatile var result: PlannerResult? = null
    private val spent = AtomicBoolean()

    fun matches(goal: String) = turn.goal == goal
    fun accepts(final: AgentTurn) = turn == final && !spent.get()

    /** Hands the result over once. */
    fun take(final: AgentTurn) = if (accepts(final) && spent.compareAndSet(false, true)) result else null

    fun cancel() {
        spent.set(true)
        client?.cancel()
    }
}

/** What listening leaves behind for the task that follows it. */
internal class ListeningState(val channel: RealtimeChannel?, val prepared: PreparedStep? = null) {
    fun cancel() {
        prepared?.cancel()
        channel?.close()
    }
}

/**
 * Keeps an up-to-date view of one window while the user speaks or a task runs, and passes it to a
 * realtime model if there is one. It ends itself, through [lost], as soon as the window, the
 * model or a permission is no longer the one it started with.
 */
internal class LiveFeed(
    private val service: ControlService, private val model: ModelSession, val channel: RealtimeChannel?,
    private val lost: () -> Unit, private val task: Boolean = false
) : AutoCloseable {
    /** Everything known about the window being followed. A new window gets a new one. */
    private inner class Watch(val window: Int) {
        var partial: String? = null
        var frame: ScreenFrame? = null
        var editors: List<Int>? = null
        var sentText: String? = null
        var pictureAt = 0L
        var reading = false
        var changed = false

        /** Checked again on every thread, right before anything is read or sent. */
        val valid get() = watch === this && ModelSession.current === model && service.agentScreenAccess &&
            service.agentVision == pictures && when {
                channel != null -> service.agentLive
                task -> pictures
                else -> service.earlyPlanning
            }
        val inFront get() = service.tree.activeWindowId() == window
    }

    private val main = Handler(Looper.getMainLooper())
    private val pictures = service.agentVision
    @Volatile private var watch: Watch? = null
    private var readAt = 0L
    private var prepared: PreparedStep? = null
    private val look = Runnable { watch?.let(::look) }
    private val guess = Runnable { watch?.let(::guess) }

    // --- for the task

    fun imageFor(view: AgentScreen): String? {
        val now = watch?.takeIf { it.valid && it.window == view.source.windowId } ?: return null
        return now.frame?.forScreen(view.source, elapsedRealtime())
    }

    /** A recent view of [source], for deciding where an answer card fits. */
    fun placementFor(source: SelectionSource): AgentScreen? {
        val now = watch?.takeIf { it.valid && it.window == source.windowId } ?: return null
        val seen = now.frame?.source ?: return null
        val same = seen.windowId == source.windowId && seen.packageName == source.packageName
        return if (same) seen.forAgent(service.appLabel(source.packageName)) else null
    }

    // --- following a window

    fun listen(id: Int) = follow(id)

    fun follow(id: Int?) {
        if (id == watch?.window) return
        main.removeCallbacks(look)
        main.removeCallbacks(guess)
        watch = id?.let(::Watch)
        if (id != null) main.post(look)
    }

    /** The window's contents changed, so the picture of it is out of date. */
    fun changed(id: Int) {
        val now = watch?.takeIf { it.window == id } ?: return
        now.frame = null
        if (now.reading) now.changed = true else lookIn(AFTER_CHANGE_MS)
    }

    private fun lookIn(gap: Long) {
        main.removeCallbacks(look)
        main.postDelayed(look, maxOf(0L, readAt + gap - elapsedRealtime()))
    }

    private fun doneLooking(now: Watch) {
        now.reading = false
        lookIn(if (now.changed) AFTER_CHANGE_MS else PICTURE_EVERY_MS)
    }

    private fun look(now: Watch) {
        if (!now.valid || !now.inFront) return lost()
        readAt = elapsedRealtime()
        now.reading = true
        now.changed = false
        service.reads.execute {
            if (!now.valid) return@execute
            val source = service.tree.sessionSource()?.takeIf { it.windowId == now.window }
            val screen = source?.let { service.tree.agentObservation(it) { now.valid }?.screen }
            // Sign-ins, payments and permission questions are for the person alone.
            val view = screen?.takeUnless { it.requiresPerson() }?.forAgent(service.appLabel(screen.packageName))
            val text = if (channel == null || view == null) null
                else JSONObject().put("app", view.app).put("screen", view.rows()).toString()
            main.post { if (watch === now) saw(now, source, screen, view, text) }
        }
    }

    private fun saw(now: Watch, source: SelectionSource?, screen: ControlScreen?, view: AgentScreen?, text: String?) {
        if (source == null || !now.valid || !now.inFront) return lost()
        val editors = now.editors
        // An app may need a moment before it can be read at all. Until then nothing is sent.
        if (screen == null && editors == null) return doneLooking(now)
        // Text being entered means the person has taken over.
        if (view == null || editors != null && editors != view.source.editorSizes) return lost()
        if (now.changed) return doneLooking(now)

        if (editors == null) {
            now.editors = view.source.editorSizes
            now.partial?.let { channel?.speech(it) }
        }
        if (channel != null && text != null && text != now.sentText) {
            channel.screen(text, null)
            now.sentText = text
            now.frame = null
        }
        if (!view.source.visionSafe) now.frame = null
        val wanted = pictures && (task || channel != null) && view.source.visionSafe
        if (!wanted || elapsedRealtime() - now.pictureAt < PICTURE_EVERY_MS) return doneLooking(now)
        now.pictureAt = elapsedRealtime()
        photograph(now, source, view, text)
    }

    /** Takes a picture, then reads the screen again to be sure that both show the same thing. */
    private fun photograph(now: Watch, source: SelectionSource, before: AgentScreen, text: String?) {
        service.agentImage(source) { image ->
            if (watch !== now) return@agentImage
            if (image == null || !now.valid) {
                now.frame = null
                return@agentImage doneLooking(now)
            }
            service.reads.execute {
                val again = service.tree.agentObservation(source) { now.valid }
                main.post {
                    if (watch !== now) return@post
                    val after = again?.screen
                    if (after == null || !now.valid || !now.inFront || !before.source.canRefresh(after)) return@post lost()
                    val same = !again.retried && !now.changed && before.canShareImage(after)
                    now.frame = if (same) ScreenFrame(after, image, now.pictureAt) else null
                    if (same && text != null) channel?.screen(text, image)
                    doneLooking(now)
                }
            }
        }
    }

    // --- thinking ahead while the user speaks

    fun speech(text: String) {
        val now = watch
        if (now != null && now.partial == text) return
        main.removeCallbacks(guess)
        now?.partial = null
        val shareable = validAgentGoal(text) && !isContactGoal(text) && !wantsEmailDraft(text) &&
            !privateAnswer.containsMatchIn(text)
        if (now == null || !now.valid || !shareable) return
        now.partial = text
        if (now.editors != null) channel?.speech(text)
        // A short pause often means that the sentence is finished.
        if (prepared == null && service.quickNavigation) main.postDelayed(guess, PAUSE_IN_SPEECH_MS)
    }

    private fun guess(now: Watch) {
        val text = now.partial ?: return
        // The phone answers these by itself, faster than a laptop could.
        val local = quickGoal(text) != null || listOf("send ", "say ").any { text.startsWith(it, ignoreCase = true) }
        if (local && model.config.provider == ModelProvider.LAPTOP) return
        if (!now.valid || !now.inFront || !service.quickNavigation) return
        val client = if (channel != null) null else model.predictionClient() ?: return
        val step = PreparedStep(text, client).also { prepared = it }
        service.requests.execute {
            if (now.valid) step.result = if (channel != null) channel.next(step.turn) else client?.next(step.turn)
        }
    }

    // --- the end

    override fun close() {
        follow(null)
        main.removeCallbacksAndMessages(null)
    }

    /** Stops watching. Returns what the task for [goal] can go on with, if anything. */
    fun finish(goal: String?): ListeningState? {
        val step = prepared
        val keep = when {
            goal == null || watch?.valid != true -> null
            step == null || step.matches(goal) -> ListeningState(channel, step)
            // The guess was wrong but has been answered, so the line is free for the real question.
            step.result != null && channel?.available == true -> ListeningState(channel)
            else -> null
        }
        close()
        if (keep?.prepared !== step) step?.cancel()
        if (keep == null) channel?.close()
        return keep
    }
}

internal fun ControlService.appLabel(pkg: String): String = try {
    @Suppress("DEPRECATION")
    packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() }
} catch (_: Exception) {
    "Current app"
}

/** The installed apps that [goal] mentions. The full list never leaves the phone. */
internal fun List<LaunchableApp>.namedApps(service: ControlService, goal: String) =
    filter { goal.supplies(it.label) && controlApp(it.packageName, service.packageName) }
        .map { it.label }.distinct().take(12)
