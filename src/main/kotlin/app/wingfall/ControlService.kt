package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.SystemClock.elapsedRealtime
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long an app may take to come back to the front after something of ours has closed. */
private const val APP_SETTLES_MS = 380L
private const val BETWEEN_LOOKS_MS = 48L

private const val CONTENT_EVENTS = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_VIEW_SCROLLED or
    AccessibilityEvent.TYPE_VIEW_SELECTED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

/**
 * Drift over other apps. There is a small handle at the edge of the screen, and at most one thing that
 * is open: the panel for typing and speaking, a task, or a message to someone.
 */
class ControlService : AccessibilityService() {
    companion object {
        private var running = WeakReference<ControlService>(null)
        internal val connected: ControlService? get() = running.get()
    }

    private sealed class Occupant(private val content: AutoCloseable) {
        class Panel(val panel: ControlPanel) : Occupant(panel::close)
        class Task(val run: TaskRun) : Occupant(run)
        class Message(val run: MessageRun) : Occupant(run)

        fun close() = content.close()
    }

    private val manager by lazy { getSystemService(WindowManager::class.java) }
    private val space by lazy { OverlaySpace(this, manager) }
    private val cursorLayer = lazy { CursorLayer(this, manager, space) }
    internal val cursor by cursorLayer
    internal val handsFree by lazy { HandsFree(this) }

    /** For looking at the screen, and for asking a model. Both take too long for the main thread. */
    internal val reads = Executors.newSingleThreadExecutor()
    internal val requests = Executors.newSingleThreadExecutor()
    internal val tree by lazy { ControlTree(this) }
    internal val localVoice by lazy { LocalVoice(this) }
    internal val replies by lazy { ReplySpeaker(this) }
    internal val voiceReview by lazy { VoiceReview(this) }
    internal val tasks = TaskMemory()

    private val line = MainScope()
    private var handle: DriftButton? = null
    private var occupant: Occupant? = null
    /** A panel that opens as soon as the app below has settled. */
    private var opening: Job? = null

    internal val showing get() = handle != null
    /** Nothing of ours is on screen that needs the microphone or the user's attention. */
    internal val idle get() = occupant == null
    internal fun isRunning(run: TaskRun) = (occupant as? Occupant.Task)?.run === run

    internal val area get() = space.area
    internal val size get() = space.handle
    internal val anchorX get() = space.handleX
    internal val anchorY get() = space.handleY
    internal fun layout(width: Int = LayoutParams.WRAP_CONTENT) = space.window(width)

    private val locked get() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    // ---- Coming and going

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = hide()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (connected === this) return
        running = WeakReference(this)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        VoiceService.resumeWake(this)
    }

    override fun onInterrupt() = hide()

    override fun onUnbind(intent: Intent?): Boolean {
        leave()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        leave()
        line.cancel()
        listOf(reads, requests).forEach { it.shutdownNow() }
        super.onDestroy()
    }

    private fun leave() {
        hide()
        replies.close()
        if (connected !== this) return
        running.clear()
        unregisterReceiver(screenOff)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        when {
            !showing -> Unit
            // A call goes on while the phone is turned.
            VoiceService.talking -> if (space.measure()) moveCall()
            else -> {
                hide()
                showHandle()
            }
        }
    }

    private fun moveCall() {
        cursor.forgetPlace()
        try {
            handle?.let { manager.updateViewLayout(it, space.handlePlace()) }
            VoiceService.displayChanged()
        } catch (_: RuntimeException) {
            hide()
        }
    }

    // ---- The handle

    /** Closes whatever is open and leaves only the handle. False if it can't be shown now. */
    internal fun showHandle(): Boolean {
        VoiceService.endTalk()
        endVoiceFollowUp()
        collapse()
        if (connected !== this || locked) {
            hide()
            return false
        }
        if (handle != null) return true
        space.measure()
        val button = DriftButton(this)
        button.id = R.id.control_handle
        button.contentDescription = getString(R.string.control_open_panel)
        button.setOnClickListener { open() }
        button.move = { dx, dy ->
            space.drag(dx, dy)
            manager.updateViewLayout(button, space.handlePlace())
        }
        if (runCatching { manager.addView(button, space.handlePlace()) }.isFailure) {
            hide()
            return false
        }
        handle = button
        return true
    }

    /** Closes whatever is open. The cursor may stay if it still points at something in [pointWindow]. */
    internal fun collapse(pointWindow: Int? = null) {
        opening?.cancel()
        voiceReview.cancel()
        replies.stop()
        localVoice.cancel()
        val closing = occupant
        occupant = null
        closing?.close()
        if (cursorLayer.isInitialized()) cursor.keepOver(pointWindow)
        handle?.visibility = View.VISIBLE
    }

    internal fun hide() {
        tasks.clear()
        VoiceService.endTalk()
        endVoiceFollowUp()
        collapse()
        handle?.let { if (it.parent != null) manager.removeViewImmediate(it) }
        handle = null
        if (cursorLayer.isInitialized()) cursor.forgetPlace()
    }

    internal fun clearCursor() {
        if (cursorLayer.isInitialized()) cursor.clear()
    }

    internal fun endVoiceFollowUp() = handsFree.end()

    // ---- Opening something

    /** Puts [new] in the place of the handle and starts it. False, with nothing left open, if that fails. */
    private fun occupy(new: () -> Occupant, start: (Occupant) -> Unit): Boolean = try {
        handle?.visibility = View.GONE
        val next = new()
        occupant = next
        start(next)
        true
    } catch (_: RuntimeException) {
        false
    }

    /** Carries out a request that didn't come from the panel, such as one from the home screen. */
    internal fun startGoal(request: String, spoken: Boolean = false): Boolean {
        val goal = settledRequest(request)
        if (!showHandle()) return false
        if (isContactGoal(goal)) return beginContact(goal, null, spoken = spoken)
        val model = ModelSession.current ?: return openSoon(goal)
        return beginAgent(goal, model, null, spoken = spoken)
    }

    internal fun startListening() = showHandle() && openSoon(null)

    /** Opens the panel once the launcher has moved out of the way, to run [goal] or else to listen. */
    private fun openSoon(goal: String?): Boolean {
        if (handle == null) return false
        opening?.cancel()
        opening = line.launch {
            if (goal != null) delay(APP_SETTLES_MS) else {
                prepareVoice()
                awaitSettledApp()
            }
            if (occupant == null && handle?.isShown == true) open(initialGoal = goal, listen = goal == null)
        }
        return true
    }

    /** Waits until the same app has been in front twice in a row, but not longer than an app usually takes. */
    private suspend fun awaitSettledApp() {
        val since = elapsedRealtime()
        var before: SelectionSource? = null
        do {
            delay(BETWEEN_LOOKS_MS)
            val now = reads.result { tree.sessionSource() }.getOrNull()
            if (now != null && now == before) break
            before = now
        } while (elapsedRealtime() - since < APP_SETTLES_MS)
        traceStep("voice panel startup ms=${elapsedRealtime() - since}")
    }

    internal fun open(voice: LocalVoice = localVoice, initialGoal: String? = null, listen: Boolean = false) =
        openPanel(voice) { it.show(initialGoal, listen, null) }

    /** The next turn of a hands-free conversation about [app]. */
    internal fun listenAgain(voice: LocalVoice, app: SelectionSource, previous: PreviousExchange?) {
        collapse()
        openPanel(voice, previous) { it.show(null, false, app) }
    }

    private fun openPanel(voice: LocalVoice, previous: PreviousExchange? = null, show: (ControlPanel) -> Unit) {
        if (handle == null || occupant != null) return
        if (locked) return hide()
        val shown = occupy({ Occupant.Panel(ControlPanel(this, manager, voice, previous)) }) { show((it as Occupant.Panel).panel) }
        if (!shown) hide()
    }

    internal fun beginContact(
        request: String, origin: Int?, pkg: String? = null, spoken: Boolean = false, clarification: ContactCommand? = null
    ): Boolean {
        val possible = connected === this && handle != null && !VoiceService.talking
        if (!possible || origin != null && !sameWindow(origin)) return false
        endVoiceFollowUp()
        collapse()
        tasks.clear()
        val goal = settledRequest(request)
        val started = occupy({ Occupant.Message(MessageRun(this, manager, goal, origin, pkg, spoken, clarification)) }) {
            (it as Occupant.Message).run.start()
        }
        if (!started) collapse()
        return started
    }

    /**
     * For a request that sounds like a message but names nobody Drift could find. The model gets the
     * user's own words and nothing about their contacts.
     */
    internal fun handOffContact(text: String, origin: Int, pkg: String?, spoken: Boolean): Boolean {
        val model = ModelSession.current?.takeIf { it.config.isValid && validTaskGoal(text) } ?: return false
        return beginAgent(text, model, origin, sourcePackage = pkg, spoken = spoken, contactChecked = true)
    }

    /**
     * Starts a task. [call] is set if it belongs to a live call, and [voiceSource] if it was said over
     * that app, by hand or, without [listening], in a hands-free conversation.
     */
    internal fun beginAgent(
        request: String, model: ModelSession, originWindow: Int?, listening: ListeningState? = null,
        previous: PreviousExchange? = null, call: SpokenJob? = null,
        voiceSource: SelectionSource? = null, sourcePackage: String? = null, spoken: Boolean = false,
        contactChecked: Boolean = false
    ): Boolean {
        val goal = settledRequest(request)
        if (connected !== this || handle == null || model !== ModelSession.current) return false
        // What came before was about a window, so it only counts there.
        val needsWindow = previous != null || call != null
        if (needsWindow && (originWindow == null || !sameWindow(originWindow))) return false
        if (call == null) {
            if (VoiceService.talking) return false
            if (TalkPhrases.starts(goal)) {
                listening?.cancel()
                return startCall()
            }
            if (!contactChecked && isContactGoal(goal, sourcePackage)) {
                listening?.cancel()
                return beginContact(goal, originWindow, sourcePackage, spoken)
            }
        }
        val conversation = voiceSource != null && listening == null && handsFree.submit(model)
        if (!conversation) {
            endVoiceFollowUp()
            if (voiceSource != null) return false
        }
        val strip = (occupant as? Occupant.Panel)?.panel?.agentStrip
        collapse()
        val started = occupy({
            Occupant.Task(TaskRun(this, manager, model, goal.trim(), originWindow, listening, strip, previous, call, voiceSource, spoken))
        }) { (it as Occupant.Task).run.start() }
        if (!started) {
            endVoiceFollowUp()
            collapse()
        }
        return started
    }

    private fun startCall(): Boolean {
        endVoiceFollowUp()
        val missing = VoiceService.startTalk(this) ?: return true
        Toast.makeText(this, missing, Toast.LENGTH_LONG).show()
        return false
    }

    /** The strip at the top of the screen for a live call. */
    internal fun liveStrip(pointWindow: Int? = null): AgentStrip {
        collapse(pointWindow)
        check(connected === this && handle != null)
        handle?.visibility = View.GONE
        return AgentStrip(this, manager).apply { show() }
    }

    // ---- Voice

    internal fun prepareVoice() {
        if (!mayListen()) return
        localVoice.language = VoicePreference.language
        localVoice.prepare()
    }

    /** Reads a reply out if the user wants that. After one to typed words, the microphone never goes on. */
    internal fun speakResponse(spoken: Boolean, text: String, onSpoken: (() -> Unit)? = null) {
        val wanted = if (spoken) speakReplies else speakTypedReplies
        if (wanted && text.isNotBlank() && awake()) replies.speak(text, if (spoken) onSpoken else null)
    }

    // ---- What is on the screen

    /** Whether window [id] is still the app that the user has in front of them, below Drift and the keyboard. */
    internal fun sameWindow(id: Int): Boolean = try {
        withWindows { windows ->
            val app = windows.firstOrNull { it.id == id }
            val inFront = app != null && app.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                app.displayId == Display.DEFAULT_DISPLAY && !app.isInPictureInPictureMode
            inFront && windows.none { it.id != id && (it.isActive || it.isFocused) && it.type !in aboveApps }
        }
    } catch (_: RuntimeException) {
        false
    }

    private val aboveApps = setOf(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, AccessibilityWindowInfo.TYPE_INPUT_METHOD)

    /** Also true while the keyboard is still sliding away, since it covers buttons until it is gone. */
    internal fun keyboardVisible(onFailure: Boolean = true): Boolean = try {
        manager.currentWindowMetrics.windowInsets.isVisible(WindowInsets.Type.ime()) || withWindows { windows ->
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.displayId == Display.DEFAULT_DISPLAY }
        }
    } catch (_: RuntimeException) {
        onFailure
    }

    /** Android tells Drift about changes inside apps only while a task that the user started needs them. */
    internal fun watchContent(enabled: Boolean) {
        val settings = serviceInfo ?: return
        val events = if (enabled) settings.eventTypes or CONTENT_EVENTS else settings.eventTypes and CONTENT_EVENTS.inv()
        if (events == settings.eventTypes) return
        settings.eventTypes = events
        settings.notificationTimeout = if (enabled) 24 else 60
        serviceInfo = settings
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType
        val windows = type == null || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (windows) {
            if (cursorLayer.isInitialized()) cursor.checkMark()
            when (val open = occupant) {
                is Occupant.Panel -> open.panel.checkWindow()
                is Occupant.Task -> open.run.checkWindow()
                is Occupant.Message -> open.run.changed(true, null)
                null -> Unit
            }
        }
        if (event == null || event.packageName == packageName) return
        val typed = event.changesText()
        when (val open = occupant) {
            is Occupant.Panel -> open.panel.contentChanged(event.windowId, typed)
            is Occupant.Task -> open.run.screenChanged(event.windowId, windows, typed)
            is Occupant.Message -> if (typed) open.run.changed(false, event.windowId)
            null -> Unit
        }
    }

    /** Apps that fill in a field themselves may only report that its content has changed. */
    private fun AccessibilityEvent.changesText(): Boolean = when (eventType) {
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> true
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
            val field = className?.toString().orEmpty()
            contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT != 0 &&
                ("EditText" in field || field.endsWith("AutoCompleteTextView"))
        }
        else -> false
    }
}
