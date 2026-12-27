package app.wingfall

import android.os.SystemClock.elapsedRealtime
import android.view.MotionEvent
import android.view.WindowManager
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** How many pages that can't be read a task may pass by. */
private const val MOST_CLOSED_PAGES = 4
/** How often an app may put a window of its own in the way. */
private const val MOST_POPUPS = 3
/** A task ends after ten minutes, whatever it is doing. */
private const val LONGEST_TASK = 600_000L
/** How long a page that Drift opened may still be filling itself in. */
internal const val PAGE_SETTLES = 6_000L
private const val MOST_SECOND_LOOKS = 3

/** Ways out of the middle of a step. None of them is an error, so they carry no stack trace. */
internal sealed class Turnaround : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
}

/** The task cannot go on. [reason] is what the user gets to read. */
internal class Halt(val reason: Int) : Turnaround() {
    init {
        if (BuildConfig.DEBUG) traceStep("halt at " + Throwable().stackTrace.drop(1).take(4).joinToString { "${it.fileName}:${it.lineNumber}" })
    }
}

/** This step did not work out. The model hears [advice] and picks another one. */
internal class Rethink(val advice: String, val reason: Int = R.string.agent_stuck) : Turnaround()

/** Nothing went wrong, but the page was not finished. */
internal class LookAgain(val after: Long) : Turnaround()

/** Runs [work] on this thread. A caller that is cancelled leaves at once, even if the work is stuck. */
internal suspend fun <T> Executor.result(work: () -> T): Result<T> = suspendCancellableCoroutine { caller ->
    val job = Runnable { if (caller.isActive) caller.resume(runCatching(work)) }
    // The thread is gone once Android has ended the service.
    try {
        execute(job)
    } catch (closed: RejectedExecutionException) {
        caller.resume(Result.failure(closed))
    }
}

/**
 * One goal of the user, from start to finish: look at the screen, let the model choose a step, check
 * it, carry it out, see what happened, and look again.
 *
 * All of that is a single line of work, [job], on the main thread. An event can cut it off with
 * [drive]; ending the task cancels it, so nothing goes on after Stop. The steps themselves are in
 * TaskThinking, TaskChoices, TaskOpening, TaskTouch and TaskEnding.
 */
internal class TaskRun(
    val service: ControlService,
    val manager: WindowManager,
    val model: ModelSession,
    val goal: String,
    private val originWindow: Int?,
    listening: ListeningState? = null,
    readyStrip: AgentStrip? = null,
    var previous: PreviousExchange? = null,
    val call: SpokenJob? = null,
    private val voiceSource: SelectionSource? = null,
    val spoken: Boolean = false
) : AutoCloseable {
    enum class Phase { STARTING, OBSERVING, PLANNING, PREVIEW, REVIEW, PAUSED, ACTING, CHECKING, FINISHED }

    // ---- What the user asked for and allowed. This does not change during a task.

    val scope = scopedTask(goal)
    val draft = wantsEmailDraft(goal) || scope == ScopedTask.PostDraft
    /** An ordinary task, not one of the special kinds that are kept to less. */
    val open = scope == null && !draft
    val consent = service.agentScreenAccess
    val sharing = consent && !draft
    val vision = scope == null && sharing && service.agentVision
    val live = scope == null && sharing && service.agentLive
    val quick = service.quickNavigation
    val localShortcuts = model.config.provider in setOf(ModelProvider.LAPTOP, ModelProvider.CHATGPT)

    // ---- What is on screen

    val tree get() = service.tree
    val strip = (readyStrip ?: AgentStrip(service, manager))
    val ink = DriftInkOverlay(service) { halt(R.string.agent_paper_lost) }
    val answer = AnswerOverlay(service, manager)

    // ---- What was done and found

    val journal = AgentJournal()
    val task = TaskPlan(goal)
    val notes = TaskNotes()
    val found = FoundNames()

    // ---- Where the task is now

    val line = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    /** Makes sure that what is shown while the model thinks or the user decides is still true. */
    private var watcher: Job? = null
    private var changedAgain = false
    private var focusCheck: Job? = null
    private var fieldCheck: Job? = null
    private var reportedAgain = false
    /** Set while the task waits for the screen to change. */
    private var wake: CompletableDeferred<Unit>? = null

    @Volatile var active = true
        private set
    var phase = Phase.STARTING
    private val began = elapsedRealtime()
    /** Goes up when the task ends, so that a button of a finished task does nothing in the next one. */
    @Volatile var ending = 0
        private set

    /** The app window that the task is in. */
    var source: SelectionSource? = null
    var startingApp: String? = null
    /** Whether the model gets to see the screen. It starts without. */
    var observing = false
    var screen: AgentScreen? = null
    /** The app being left, for a check on the phone only. The model never sees it. */
    var launchReview: ControlScreen? = null
    val checkedScreen get() = screen?.source ?: launchReview

    var channel = listening?.channel
    var prepared = listening?.prepared
    var feed: LiveFeed? = null
    @Volatile var client: PlannerClient? = null
    var plannedWithImage = false

    @Volatile var apps: List<LaunchableApp> = emptyList()
    var namedApps: List<String> = emptyList()
    var availableApps: List<String> = emptyList()
    var launched: LaunchableApp? = null
    var changedDestination = false
    var navigatedInApp = false

    var search: PendingSearch? = null
    /** The app and words of a search whose results were seen. Pages opened from there no longer show the words. */
    var seenSearch: Pair<String, String>? = null
    var onResults = false
    var searchRefreshes = 0
    var editorDeadline = 0L
    /** The app that a search result opened in, until Drift types there. Nothing of the user's is lost by leaving it. */
    var followedInto: String? = null

    /** A page that Drift's own tap led to and that can't be read. The user has typed nothing there. */
    var closedByTap: SelectionSource? = null
    /** Apps with a list that something was noted from but that goes on, and those the model was told about. */
    val unreadLists = HashSet<String>()
    val listsMentioned = HashSet<String>()
    /** How often a page changed while its picture was taken, since the last answer of the model. */
    var unsettledLooks = 0
    /** The user did not react to a question in this task. */
    var leftUnanswered = false
    /** Apps in which a button without a name was already passed over for the search. */
    val searchPreferred = HashSet<String>()
    private var closedPages = 0
    private var popups = 0

    /** The whole goal is one control on this screen. */
    var directControl = false
    /** Something private that appeared because of a tap, such as a result that only the phone may compare. */
    var output: ControlTarget? = null
    /** The control a plain tap will press. Only it must stay put while a feed moves around it. */
    var reviewTarget: ControlTarget? = null
    var reviewingLaunch = false
    var pendingClick = false
    var settleUntil = 0L
    var settles = 0
    var movingAnswers = 0
    var lastIssue = R.string.agent_stuck

    init {
        strip.outside = ::touchedOutside
        strip.onBoundsChange = ink::onBoundsChange
    }

    fun text(id: Int, vararg args: Any): String = service.getString(id, *args)

    val heading get() = when {
        call != null -> text(R.string.talk_title)
        live -> text(R.string.agent_live_active, model.config.model.removePrefix("realtime/"))
        else -> model.config.model
    }
    val pauseButton get() = if (call == null) R.string.pause else R.string.stop

    // ---- May it go on?

    /** The task, the model and everything the user allowed are still what they were at the start. */
    fun valid() = active && ModelSession.current === model && permitted() && elapsedRealtime() - began < LONGEST_TASK

    fun permitted() = service.agentScreenAccess == consent && (!vision || service.agentVision) && (!live || service.agentLive)

    /** Still in its own app window, with a stop button that the user can reach. */
    fun focused() = valid() && strip.visible && source != null && tree.activeWindowId() == source?.windowId

    fun hold() {
        if (!focused()) throw Halt(R.string.agent_focus)
    }

    /** Like [hold], for the moments when another window is expected to take over. */
    fun holdBetweenWindows() {
        if (!valid() || !strip.visible) throw Halt(R.string.agent_focus)
    }

    fun here() = source ?: throw Halt(R.string.agent_focus)

    /** Reading another app can block, so it is always done on the reader thread. */
    suspend fun <T> read(work: () -> T): T = service.reads.result(work).getOrElse { throw Halt(R.string.agent_focus) }

    suspend fun <T> readHere(work: () -> T): T = read(work).also { hold() }

    /** Waits for the screen to change, but no longer than [limit]. Some apps are slow and some never tell. */
    suspend fun changeWithin(limit: Long) {
        val change = CompletableDeferred<Unit>()
        wake = change
        try {
            withTimeoutOrNull(limit) { change.await() }
        } finally {
            if (wake === change) wake = null
        }
    }

    // ---- The line of work

    fun start() {
        strip.show()
        if (!validTaskGoal(goal)) return halt(R.string.model_refused)
        service.watchContent(false)
        if (scope != null || deviceQuestions(goal).isNotEmpty()) disconnect() else connect()
        line.launch {
            delay(LONGEST_TASK)
            halt(R.string.agent_limit)
        }
        strip.update(DriftMood.THINKING, heading, text(R.string.agent_starting))
        drive {
            settleIn()
            begin()
        }
    }

    /** Drops whatever is going on and does [first], then takes turns until the task ends. */
    fun drive(first: suspend () -> AgentScreen?) {
        job?.cancel()
        client?.cancel()
        client = null
        unwatch()
        job = line.launch {
            var step = first
            try {
                while (true) {
                    val seen = try {
                        step()
                    } catch (again: LookAgain) {
                        phase = Phase.OBSERVING
                        delay(again.after)
                        null
                    } catch (other: Rethink) {
                        reconsider(other)
                        null
                    } catch (end: Halt) {
                        if (end.reason != R.string.agent_focus || !followsPopup()) throw end
                        null
                    }
                    step = { turn(seen) }
                }
            } catch (end: Halt) {
                halt(end.reason)
            }
        }
    }

    private fun unwatch() {
        watcher?.cancel()
        watcher = null
        changedAgain = false
        launchReview = null
        wake = null
    }

    /** The user's decision is in. From here on the step itself checks the screen. */
    fun decided() = unwatch()

    private suspend fun settleIn() {
        while (true) {
            val current = read(tree::sessionSource)
            if (current != null && strip.visible) {
                val moved = originWindow != null && current.windowId != originWindow || voiceSource != null && current != voiceSource
                if (moved) throw Halt(R.string.agent_focus)
                source = current
                startingApp = current.packageName
                return
            }
            if (elapsedRealtime() - began > 3_200) throw Halt(R.string.screen_unavailable)
            delay(48)
        }
    }

    fun startWatching() {
        observing = true
        service.watchContent(true)
    }

    fun forgetPrepared() {
        prepared?.cancel()
        prepared = null
    }

    fun recallTask(current: SelectionSource) {
        if (previous == null && sharing && call == null && originWindow != null) {
            previous = service.tasks.recall(current, model.contextId, model.access, elapsedRealtime())
        }
        service.tasks.clear()
        if (previous != null) forgetPrepared()
    }

    private fun connect() {
        if (!model.config.isValid) return
        if (model.config.isRealtime && channel == null) channel = model.connectRealtime()
        if (!vision && !live) return
        val lost = {
            // Until a step is chosen only the picture is lost. The page may still be filling itself in, or the app has put a
            // popup of its own on top. Whether the user typed or left is then checked as for any other change.
            val undone = !live && (phase == Phase.OBSERVING || phase == Phase.PLANNING)
            if ((observing || live) && !undone) halt(R.string.agent_focus)
            else {
                traceStep("picture feed dropped phase=$phase")
                feed?.follow(null)
                if (phase == Phase.PLANNING) {
                    recheckSoon()
                    checkWindow()
                }
            }
        }
        feed = LiveFeed(service, model, channel.takeIf { live }, lost, task = true)
    }

    private fun disconnect() {
        forgetPrepared()
        feed?.close()
        feed = null
        channel?.close()
        channel = null
    }

    fun appName(pkg: String) = launched?.takeIf { it.packageName == pkg }?.label
        ?: apps.singleOrNull { it.packageName == pkg }?.label
        ?: service.appLabel(pkg)

    /**
     * A page that can't be read stays unread, but the rest of the task can still go on: in another app
     * that the user named, or with what was found before. False if there is nothing to go on with.
     */
    fun leavesOut(page: SelectionSource): Boolean {
        val more = notes.all.isNotEmpty() || namedApps.size > 1 || closedByTap == page
        if (!more || !open || call != null || live || ++closedPages > MOST_CLOSED_PAGES) return false
        traceStep("closed page left out=$closedPages")
        screen = null
        feed?.follow(null)
        journal.advise("This page of ${appName(page.packageName)} can't be read, so nothing is known about it. Do not inspect it. " +
            "Go back with continue, or do what is left in another app the user named. If nothing is left, answer with your notes " +
            "and say what could not be read.")
        return true
    }

    /**
     * An app put a window of its own on top, such as an advert, before anything was pressed. Drift then
     * looks at that window as at any new page. A different app, or the user taking over, still ends the task.
     */
    private suspend fun followsPopup(): Boolean {
        val before = source ?: return false
        val nothingSent = observing && !pendingClick && phase != Phase.CHECKING && phase != Phase.STARTING
        if (!nothingSent || !open || call != null || live || directControl || !valid() || !strip.visible) return false
        delay(300)
        val now = read(tree::sessionSource) ?: return false
        if (now == before || now.packageName != before.packageName || tree.handsOff(now) || !valid()) return false
        if (++popups > MOST_POPUPS) return false
        traceStep("popup followed=$popups")
        if (phase == Phase.ACTING) journal.interrupted()
        service.voiceReview.cancel()
        source = now
        screen = null
        phase = Phase.OBSERVING
        journal.advise("The app opened something on top, perhaps an advert. Nothing was pressed. Close it or go back, then go on.")
        return true
    }

    // ---- Second thoughts

    private suspend fun reconsider(problem: Rethink) {
        traceStep("retry turn=${journal.turns} phase=$phase cause=${service.resources.getResourceEntryName(problem.reason)}")
        if (directControl) throw Halt(problem.reason)
        lastIssue = problem.reason
        // That nobody was there to answer is not a mistake of the model.
        if (leftUnanswered && problem.reason == R.string.preview_expired) journal.advise(problem.advice)
        else if (!journal.retry(problem.advice)) giveUpOrAsk(problem.reason)
        if (!observing) service.watchContent(false)
        ink.clear()
        phase = Phase.OBSERVING
        strip.update(DriftMood.THINKING, heading, text(R.string.agent_retry))
        changeWithin(100)
    }

    private fun giveUpOrAsk(reason: Int): Nothing {
        val userCanHelp = reason in setOf(R.string.agent_stuck, R.string.agent_missing, R.string.agent_unverified)
        if (!userCanHelp || call != null || draft || !focused()) throw Halt(reason)
        val unsent = search?.takeIf { it.web == null && it.input == PendingSearch.Input.MISSING }
        // What was found is worth more to the user than a question about controls.
        if (unsent == null && notes.all.isNotEmpty()) throw Halt(reason)
        ask(text(if (unsent != null) R.string.task_search_help else R.string.task_help)) { reply ->
            val goOn = reply.trim().trimEnd('.').lowercase() == "continue"
            if (unsent != null && goOn) "Search for ${unsent.query} in this app" else reply
        }
    }

    /** A page that Drift just opened, and that the user can't be typing in, gets another look. */
    fun maySettle(): Boolean {
        val fresh = phase == Phase.PLANNING && channel == null && elapsedRealtime() < settleUntil
        if (!fresh || settles == MOST_SECOND_LOOKS || service.keyboardVisible(onFailure = true)) return false
        settles++
        traceStep("settling again=$settles")
        return true
    }

    /**
     * A search box that Drift just opened still moves while the keyboard slides in. As long as nothing
     * was typed in it, that is no reason to stop.
     */
    fun stillOpening(before: ControlScreen, now: ControlScreen): Boolean {
        val untouched = before.sameApp(now) && (before.editorSizes + now.editorSizes).all { it == 0 }
        if (!untouched || elapsedRealtime() >= settleUntil || settles == MOST_SECOND_LOOKS) return false
        settles++
        traceStep("still opening again=$settles")
        return true
    }

    /** A field changed. Either the page is still filling itself in, or somebody is typing. */
    private fun fieldChanged() {
        val alreadyLooking = phase == Phase.OBSERVING && channel == null && elapsedRealtime() < settleUntil &&
            !service.keyboardVisible(onFailure = true)
        when {
            alreadyLooking -> Unit
            maySettle() -> drive { throw LookAgain(220) }
            else -> halt(R.string.agent_focus)
        }
    }

    /**
     * An app said that a field was edited. Web pages say so too when they only draw a field again, so what is
     * in the fields decides. A step that is on its way looks at the page itself before it presses anything.
     */
    private fun fieldReported() {
        val origin = source
        val before = checkedScreen
        if (origin == null || before == null || phase == Phase.OBSERVING) return fieldChanged()
        if (fieldCheck?.isActive == true) {
            reportedAgain = true
            return
        }
        fieldCheck = line.launch {
            try {
                do {
                    reportedAgain = false
                    val now = read { tree.agentSnapshot(origin, ::valid) }
                    if (!active || source != origin || checkedScreen !== before || phase == Phase.CHECKING) return@launch
                    if (now == null || !before.keepsText(now)) return@launch fieldChanged()
                } while (reportedAgain)
                traceStep("field was only drawn again")
            } catch (end: Halt) {
                halt(end.reason)
            }
        }
    }

    // ---- Events

    private fun touchedOutside(event: MotionEvent) {
        // Drift's own gestures come from Android's virtual device, or from device 0 on some phones.
        val drift = pendingClick && event.deviceId in -1..0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
        if (!drift && !ink.touching) service.showHandle()
    }

    /** Another window came or went. It may be gone again in a moment. */
    fun checkWindow() {
        if (source == null || focusCheck?.isActive == true) return
        focusCheck = line.launch {
            delay(90)
            val window = source ?: return@launch
            if (!active) {
                if (!service.sameWindow(window.windowId)) service.showHandle()
            } else if (phase != Phase.STARTING && phase != Phase.CHECKING && !pendingClick && !focused()) {
                drive {
                    if (!followsPopup()) throw Halt(R.string.agent_focus)
                    null
                }
            }
        }
    }

    fun screenChanged(windowId: Int, window: Boolean, edited: Boolean = false) {
        if (!active || phase == Phase.PAUSED) return
        val mine = windowId == source?.windowId
        if (edited && phase == Phase.STARTING && windowId == originWindow) return halt(R.string.agent_focus)
        if (!observing && launchReview == null && phase != Phase.CHECKING) {
            if (edited && mine) halt(R.string.agent_focus) else feed?.changed(windowId)
            return
        }
        if (source == null || !mine && !(window && phase == Phase.CHECKING)) return
        if (edited && phase != Phase.CHECKING) return fieldReported()
        feed?.changed(windowId)
        val waiting = wake
        if (waiting != null) {
            wake = null
            waiting.complete(Unit)
        } else if (undecided()) recheckSoon()
    }

    private fun undecided() = phase == Phase.PLANNING || phase == Phase.PREVIEW || phase == Phase.REVIEW

    private fun recheckSoon() {
        changedAgain = true
        if (watcher?.isActive == true) return
        watcher = line.launch {
            try {
                while (changedAgain && active && undecided()) {
                    delay(48)
                    changedAgain = false
                    recheck()
                }
            } catch (end: Halt) {
                halt(end.reason)
            }
        }
    }

    /** The screen moved while the model was thinking or the user was deciding. Is the question still the same? */
    private suspend fun recheck() {
        val origin = source ?: return
        val before = checkedScreen ?: return
        val now = read { tree.agentSnapshot(origin, ::valid) } ?: return
        if (source != origin || checkedScreen !== before || !undecided()) return
        if (now.requiresPerson()) throw Halt(R.string.agent_challenge)
        val sameText = before.keepsText(now)
        if (before.editorSizes != now.editorSizes && !sameText) return fieldChanged()
        if (phase != Phase.REVIEW || before.matchesReview(now, reviewingLaunch) || keepsReviewTarget(before, now)) return
        if (!before.canRefresh(now) && !sameText) throw Halt(R.string.agent_focus)
        // Nothing was done yet. A feed or a late row moved under the question, so it no longer counts.
        service.voiceReview.cancel()
        drive { moved() }
    }

    fun keepsReviewTarget(before: ControlScreen, after: ControlScreen?) =
        reviewTarget?.let { before.keepsTarget(after, it) } == true

    fun moved(): Nothing =
        throw Rethink("The screen changed. No action was taken. Choose again from the rows as they are now.", R.string.agent_focus)

    // ---- Pausing and ending

    fun pause() {
        if (!active || phase != Phase.PLANNING && phase != Phase.PREVIEW) return
        if (call != null) return VoiceService.endTalk()
        service.endVoiceFollowUp()
        job?.cancel()
        client?.cancel()
        client = null
        unwatch()
        disconnect()
        ink.clear()
        service.clearCursor()
        service.watchContent(false)
        phase = Phase.PAUSED
        strip.update(DriftMood.PAUSED, heading, text(R.string.agent_paused), R.string.resume) { whilePaused(::goOn) }
        if (!draft) strip.offerFollowUp(R.string.agent_change) {
            whilePaused { changeCourse(text(R.string.agent_change_prompt, goal), interrupted = true) }
        }
    }

    private fun whilePaused(act: () -> Unit) {
        if (phase != Phase.PAUSED) return
        if (focused()) act() else halt(R.string.agent_focus)
    }

    private fun goOn() {
        connect()
        if (observing) service.watchContent(true)
        phase = Phase.OBSERVING
        drive { null }
    }

    /** Leaves the current step because the task is over. Everything about that has been shown already. */
    fun leave(): Nothing = throw CancellationException("The task has ended")

    fun stop() {
        service.voiceReview.cancel()
        active = false
        phase = Phase.FINISHED
        ending++
        disconnect()
        unwatch()
        line.coroutineContext.cancelChildren()
        service.watchContent(false)
        client?.cancel()
        client = null
        pendingClick = false
        screen = null
        apps = emptyList()
        namedApps = emptyList()
        availableApps = emptyList()
    }

    /** Does [work] later, unless the task's last words are closed before that. */
    fun afterwards(wait: Long, work: suspend () -> Unit) {
        line.launch {
            delay(wait)
            work()
        }
    }

    fun resumeAnswer(voice: LocalVoice) = answer.resumeVoice(voice)

    override fun close() {
        stop()
        source = null
        answer.close()
        ink.close()
        strip.close()
    }
}
