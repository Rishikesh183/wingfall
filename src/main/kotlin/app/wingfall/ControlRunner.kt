package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock.elapsedRealtime
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long a search is shown before it opens by itself. */
internal const val SEARCH_PREVIEW_MS = 900L
private const val OPEN_PREVIEW_MS = 450L
private const val ONE_LOOK = 80L

/** Ends a command and leaves [message] in the panel. */
private class CommandEnd(override val message: String, val how: How) : RuntimeException(null, null, false, false) {
    enum class How {
        /** The panel stays open for another command. */
        STAY,
        /** What the panel knows about the screen is out of date, so it closes after a moment. */
        LEAVE,
        /** Everything worked, which the screen shows by itself. */
        DONE
    }
}

/**
 * Carries out what is typed or said into the panel word for word, such as "tap Settings, then scroll
 * down". A model is asked only if the user pressed the button for that, and just for a proposal.
 */
internal class ControlRunner(private val service: ControlService, private val panel: ControlPanel) {
    private val tree get() = service.tree
    private val line = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The window the panel was opened over. */
    var windowId: Int? = null
        private set
    /** The app in that window, even if it is Wingfall or one that Drift keeps out of. */
    private var host: SelectionSource? = null
    /** The same app, but only if Drift may look into it. */
    var observationSource: SelectionSource? = null
        private set
    private var page: ControlScreen? = null
    val overOwnApp get() = host?.packageName == service.packageName

    private var client: PlannerClient? = null
    private var consent: CompletableDeferred<Unit>? = null
    private var limit: Job? = null
    /** What asking a model has cost, for the end of the message. */
    private var receipt = ""
    /** Whether the command was said rather than typed. Null if there is no command. */
    private var spoken: Boolean? = null

    // ---- One command at a time

    fun cancel() {
        line.coroutineContext.cancelChildren()
        client?.cancel()
        client = null
        consent = null
        limit = null
        receipt = ""
        spoken = null
    }

    private fun begin(bySpeech: Boolean? = null, work: suspend () -> Unit) {
        cancel()
        spoken = bySpeech
        line.launch {
            try {
                work()
                limit?.cancel()
            } catch (end: CommandEnd) {
                conclude(end)
            }
        }
    }

    private fun startClock() {
        limit = line.launch {
            delay(Session.LIFETIME_MS)
            conclude(CommandEnd(service.getString(R.string.preview_expired), CommandEnd.How.LEAVE))
        }
    }

    private fun conclude(end: CommandEnd) {
        val bill = receipt
        spoken?.let { service.speakResponse(it, end.message) }
        cancel()
        if (end.how == CommandEnd.How.DONE) return panel.completed(end.message + bill, bill.isNotEmpty())
        val leave = end.how == CommandEnd.How.LEAVE
        if (leave) {
            windowId = null
            host = null
            observationSource = null
            page = null
        }
        panel.done(end.message + bill, leave)
    }

    private fun say(message: String): Nothing = throw CommandEnd(message, CommandEnd.How.STAY)
    private fun refuse(reason: Int): Nothing = say(service.getString(reason))
    private fun leave(reason: Int): Nothing = throw CommandEnd(service.getString(reason), CommandEnd.How.LEAVE)

    private suspend fun <T> read(work: () -> T): T =
        service.reads.result(work).getOrElse { leave(R.string.screen_unavailable) }

    private suspend fun snapshot() = read(tree::snapshot)

    /** For work on the reader thread, which must not touch anything after Stop. */
    private suspend fun running(): () -> Boolean {
        val job = currentCoroutineContext().job
        return { job.isActive }
    }

    private suspend fun askFirst(message: String) {
        val yes = CompletableDeferred<Unit>()
        panel.review(message)
        consent = yes
        yes.await()
    }

    fun confirm() {
        consent?.complete(Unit)
        consent = null
    }

    // ---- Where the panel was opened

    fun start() = begin {
        val since = elapsedRealtime()
        var window: Int? = null
        while (true) {
            val (id, app) = read { tree.activeWindowId().let { it to if (it == null) null else tree.panelSource() } }
            if (window == null) window = id
            if (id != null && id != window || app != null && app.windowId != window) leave(R.string.screen_changed)
            // Android may know of no window at all for a moment, while it puts up the panel.
            if (app == null && elapsedRealtime() - since < 1_400) {
                delay(ONE_LOOK)
                continue
            }
            if (id == null) leave(R.string.screen_unavailable)
            windowId = id
            host = app
            observationSource = app?.takeUnless { overOwnApp || tree.handsOff(it) }
            if (observationSource != null) {
                page = read { tree.initialScreen(id) }
                if (!service.sameWindow(id)) leave(R.string.screen_changed)
            }
            panel.showScreen(page, canLaunch = observationSource != null)
            panel.checkWindow()
            return@begin
        }
    }

    fun inspect() {
        val shown = page
        begin {
            if (shown == null) refuse(R.string.screen_unavailable)
            panel.showLabels(shown)
        }
    }

    // ---- Which kind of command is it?

    fun run(text: String, quick: Boolean, model: ModelSession?, share: Boolean, spoken: Boolean) = begin(spoken) {
        val steps = controlSteps(text, panel.inspection)
        val only = steps?.singleOrNull()
        // A number means the list that was just shown, and that list has to be of this very page.
        val outdated = model != null || page == null || panel.inspection !== page
        if (only is ControlStep.Numbered && outdated) refuse(R.string.screen_inspect_first)
        if (only == ControlStep.Stop) {
            service.showHandle()
            return@begin
        }
        val drawing = if (steps == null) screenAnnotation(text) else null
        when {
            model != null && !share -> suggestedLaunch(model, text, quick)
            model != null -> {
                val before = checkedPage()
                if (drawing != null) annotate(drawing, before)
                else follow(before, ControlPlan(suggestedSteps(model, text, before), true, false, elapsedRealtime()))
            }
            drawing != null -> annotate(drawing, checkedPage())
            only is ControlStep.Open -> open(only, quick)
            only is ControlStep.ReadSelection -> readSelection(only)
            only is ControlStep.WaitFor -> {
                val before = page ?: refuse(R.string.screen_unavailable)
                panel.working(service.getString(R.string.screen_checking))
                startClock()
                follow(before, ControlPlan(steps, false, quick, elapsedRealtime()))
            }
            steps != null -> follow(checkedPage(), ControlPlan(steps, false, quick, elapsedRealtime()))
            else -> everyday(text, quick)
        }
    }

    /** Not about the screen: something the phone can work out, one of the user's phrases, or an app. */
    private suspend fun everyday(text: String, quick: Boolean) {
        builtInAnswer(service, text)?.let { say(it) }
        val phrase = PersonalPhrases(service)[text]
        if (phrase != null) {
            val steps = listOf(ControlStep.Open(phrase))
            return follow(checkedPage(), ControlPlan(steps, false, false, elapsedRealtime()))
        }
        val launch = quickGoal(text) as? AgentAction.Open
        val from = host
        if (launch?.launchOnly != true || from == null) refuse(R.string.screen_no_match)
        openInstalled(text, launch, quick, from)
    }

    // ---- Getting ready

    /** The panel folds up and the app gets its focus back before anything is read or pressed. */
    private suspend fun makeWay() {
        val since = elapsedRealtime()
        panel.working(service.getString(R.string.screen_checking))
        startClock()
        delay(220)
        while (!panel.stopReady || service.keyboardVisible()) {
            if (elapsedRealtime() - since >= 2_000) {
                if (panel.stopReady) break
                leave(R.string.screen_changed)
            }
            delay(ONE_LOOK)
        }
    }

    /** The page the user saw when giving the command, as long as it is still the same. */
    private suspend fun checkedPage(): ControlScreen {
        val seen = page ?: refuse(R.string.screen_unavailable)
        makeWay()
        if (snapshot() != seen) leave(R.string.screen_changed)
        return seen
    }

    /** For a command that needs the app to be in front, but nothing from inside of it. */
    private suspend fun checkedApp(): SelectionSource {
        val app = observationSource ?: refuse(R.string.screen_unavailable)
        makeWay()
        requireInFront(app)
        return app
    }

    private suspend fun requireInFront(app: SelectionSource) {
        if (read(tree::selectionSource) != app || service.keyboardVisible()) leave(R.string.screen_changed)
    }

    // ---- Opening something else

    private suspend fun open(step: ControlStep.Open, quick: Boolean) {
        // A search is known only to be right if the user could read it while typing.
        val clear = step.destination is Destination || panel.previewedSearch == step.destination
        val app = checkedApp()
        if (!quick || !clear) askFirst(service.openingWords(step))
        requireInFront(app)
        navigate(step)
    }

    private suspend fun suggestedLaunch(model: ModelSession, text: String, quick: Boolean) {
        val app = checkedApp()
        val step = ask(model, text, emptyList()).singleOrNull() as? ControlStep.Open ?: refuse(R.string.model_format)
        requireInFront(app)
        val words = service.openingWords(step)
        if (quick && step.destination is WebSearch) {
            panel.review(words, confirm = false)
            delay(SEARCH_PREVIEW_MS)
        } else askFirst(service.getString(R.string.screen_suggested, words) + receipt)
        if (ModelSession.current !== model) leave(R.string.model_cancelled)
        requireInFront(app)
        navigate(step)
    }

    private suspend fun openInstalled(goal: String, action: AgentAction.Open, quick: Boolean, from: SelectionSource) {
        panel.working(service.getString(R.string.screen_checking))
        startClock()
        val launch = read { service.agentLaunch(goal, action, service.agentDirectory().entries(), null) }
        if (launch?.app == null || launch.decision != Decision.DIRECT) refuse(R.string.agent_missing)
        val since = elapsedRealtime()
        while (!panel.stopReady || service.keyboardVisible()) {
            if (elapsedRealtime() - since >= 2_500) leave(R.string.screen_changed)
            delay(ONE_LOOK)
        }
        val direct = quick && service.quickNavigation
        val words = service.getString(R.string.agent_open, launch.label)
        if (direct) {
            panel.review(words, confirm = false)
            delay(OPEN_PREVIEW_MS)
        } else askFirst(words)
        val intent = read { launch.checkedIntent(service).takeIf { tree.panelSource() == from } }
        val asShown = panel.showingPreview(words) && (!direct || service.quickNavigation) &&
            service.sameWindow(from.windowId) && !service.keyboardVisible()
        if (intent == null || !asShown) leave(R.string.screen_changed)
        if (runCatching { service.startActivity(intent) }.isFailure) leave(R.string.screen_not_accepted)
        handOver()
    }

    private fun navigate(step: ControlStep) {
        val accepted = when (step) {
            ControlStep.Back -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            ControlStep.Home -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            ControlStep.Recents -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            // The app can be missing, or not meant for others to open.
            is ControlStep.Open -> runCatching { service.startActivity(intentFor(step.destination)) }.isSuccess
            else -> false
        }
        if (!accepted) leave(R.string.screen_not_accepted)
        handOver()
    }

    private fun intentFor(destination: PhoneTask): Intent {
        val plain = destination.intent(service)
        val settings = destination is Destination && destination.isSettingsPage
        val intent = if (settings) checkNotNull(plain.action?.let(service::settingsIntent)) else plain
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Another app is about to take over the screen. The panel closes before it notices that. */
    private fun handOver() {
        val bySpeech = spoken
        val message = service.getString(R.string.screen_handoff)
        if (service.showHandle() && bySpeech != null) service.speakResponse(bySpeech, message)
        Toast.makeText(service, message, Toast.LENGTH_SHORT).show()
    }

    // ---- Asking a model

    private suspend fun ask(model: ModelSession, text: String, labels: List<String>): List<ControlStep> {
        if (ModelSession.current !== model) refuse(R.string.model_cancelled)
        when (plannerInputError(text, labels)) {
            null -> Unit
            PlannerError.REFUSED -> refuse(R.string.model_refused)
            else -> refuse(R.string.model_invalid)
        }
        val request = model.newRequest()
        client = request
        panel.working(service.getString(R.string.model_pending, model.config.model))
        val reply = service.requests.result {
            if (ModelSession.current !== model) request.cancel()
            request.plan(text, labels)
        }.getOrElse { refuse(R.string.model_format) }
        client = null
        receipt = "\n" + model.usage(service, reply.usage)
        if (ModelSession.current !== model) refuse(R.string.model_cancelled)
        reply.problem()?.let { refuse(it) }
        val alone = reply.steps.any { it is ControlStep.Point || it is ControlStep.Open }
        if (alone && reply.steps.size > 1) refuse(R.string.model_format)
        return reply.steps
    }

    private suspend fun suggestedSteps(model: ModelSession, text: String, before: ControlScreen): List<ControlStep> {
        val steps = ask(model, text, before.shareableLabels())
        val now = snapshot()
        if (ModelSession.current !== model) refuse(R.string.model_cancelled)
        if (now != before) leave(R.string.screen_changed)
        return steps
    }

    // ---- Reading and marking

    private suspend fun readSelection(step: ControlStep.ReadSelection) {
        val app = checkedApp()
        val alive = running()
        val selected = read { tree.selectedState(app, step.label, alive) }
        requireInFront(app)
        say(when (selected) {
            null -> service.getString(R.string.screen_no_selection)
            true -> service.getString(R.string.screen_selected, step.label)
            false -> service.getString(R.string.screen_not_selected, step.label)
        })
    }

    private suspend fun annotate(drawing: GuideAnnotation, before: ControlScreen) {
        if (service.keyboardVisible()) leave(R.string.screen_changed)
        val target = drawing.label?.let { name ->
            before.resolve(ControlStep.Point(name))?.takeUnless { it.editor } ?: refuse(R.string.screen_missing)
        }
        if (!panel.annotate(drawing, target, before)) refuse(R.string.guide_no_space)
        limit?.cancel()
        // A feed can move without a new window, and then the mark would be around something else.
        do delay(600) while (snapshot() == before && !service.keyboardVisible())
        service.showHandle()
    }

    /** Points at something, which ends the command. */
    private suspend fun show(target: ControlTarget, on: ControlScreen, message: Int): Nothing {
        service.cursor.show(target, ControlStep.Point(target.label), null)
        if (snapshot() != on) leave(R.string.screen_changed)
        say(service.getString(message, target.label))
    }

    // ---- Following a plan

    private fun checkTime(plan: ControlPlan) {
        if (!plan.valid(elapsedRealtime())) leave(R.string.preview_expired)
    }

    private fun progress(plan: ControlPlan, what: String) =
        service.getString(R.string.screen_progress, plan.position + 1, plan.steps.size, what)

    private suspend fun follow(first: ControlScreen, plan: ControlPlan) {
        var now = first
        while (true) {
            checkTime(plan)
            if (!plan.prepareSearch(now)) {
                if (plan.current is ControlStep.Search) refuse(R.string.screen_no_search)
                leave(R.string.screen_changed)
            }
            plan.until?.let { showIfFound(it, now, lastLook = false) }
            val what = progress(plan, service.stepWords(plan.until ?: plan.current, now))
            when (now.decision(plan.current, plan.model, plan.quick)) {
                Decision.MISSING -> refuse(R.string.screen_missing)
                Decision.MANUAL -> refuse(R.string.screen_manual)
                Decision.REVIEW -> {
                    askFirst(question(now, plan, what))
                    panel.working(service.getString(R.string.screen_checking))
                    if (snapshot() != now) leave(R.string.screen_changed)
                }
                Decision.DIRECT -> Unit
            }
            checkTime(plan)
            now = carryOut(now, plan, what) ?: return
        }
    }

    private fun question(now: ControlScreen, plan: ControlPlan, what: String): String {
        val proposal = if (plan.model) service.getString(R.string.screen_suggested, what) else what
        val rest = if (plan.until != null) emptyList() else plan.steps.drop(plan.position + 1)
        return buildString {
            append(service.getString(R.string.screen_approval, now.packageName, proposal))
            if (rest.isNotEmpty()) {
                val words = rest.joinToString(" → ") { service.stepWords(it, now) }
                append('\n').append(service.getString(R.string.screen_remaining, words))
            }
            append(receipt)
        }
    }

    /** Does the current step. Returns the page for the next one, or null if there is nothing left to do. */
    private suspend fun carryOut(now: ControlScreen, plan: ControlPlan, what: String): ControlScreen? {
        val step = plan.current
        if (step.isPoint) show(now.resolve(step) ?: refuse(R.string.screen_missing), now, R.string.screen_marked)
        when (step) {
            ControlStep.Inspect -> panel.showLabels(now)
            ControlStep.Stop -> service.showHandle()
            is ControlStep.Open, ControlStep.Back, ControlStep.Home, ControlStep.Recents -> navigate(step)
            is ControlStep.ReadRow ->
                say(now.rowAnswer(step) ?: refuse(if (step.durationOnly) R.string.screen_no_duration else R.string.screen_no_row))
            is ControlStep.WaitFor -> {
                panel.working(what)
                awaitLabel(now, plan, step, null)
                say(progress(plan, service.getString(R.string.screen_found, step.label)))
            }
            else -> return press(now, plan, step, what)
        }
        return null
    }

    private suspend fun press(now: ControlScreen, plan: ControlPlan, step: ControlStep, what: String): ControlScreen {
        val target = now.resolve(step) ?: refuse(R.string.screen_missing)
        val drop = (step as? ControlStep.Drag)?.let { now.resolve(ControlStep.Point(it.destination)) }
        panel.working(what)
        service.cursor.show(target, step, drop)
        checkTime(plan)
        panel.clicking = step is ControlStep.Tap || step is ControlStep.TapAt || step is ControlStep.Numbered
        val alive = running()
        val accepted = read { tree.perform(now, step, plan.entries) { alive() && plan.valid(elapsedRealtime()) } }
        if (!accepted) leave(R.string.screen_not_accepted)

        val next = plan.steps.getOrNull(plan.position + 1)
        if (next is ControlStep.ReadRow) {
            return awaitLabel(now, plan, ControlStep.WaitFor(next.label), next).also { plan.advance(now) }
        }
        val after = result(now, step, next)
        page = after
        panel.changed(after, clearNumber = step is ControlStep.Numbered)
        if (plan.last) {
            plan.until?.let { showIfFound(it, after, lastLook = true) }
            val message = if (step is ControlStep.Type) R.string.screen_verified else R.string.screen_finished
            throw CommandEnd(service.getString(message, plan.position + 1, plan.steps.size), CommandEnd.How.DONE)
        }
        plan.advance(now)
        if (plan.current !is ControlStep.WaitFor) {
            // What the next step needs may still be sliding into place.
            delay(180)
            if (snapshot() != after) leave(R.string.screen_changed)
        }
        return after
    }

    /** Waits until the phone can tell that [step] had its effect. */
    private suspend fun result(before: ControlScreen, step: ControlStep, next: ControlStep?): ControlScreen {
        val since = elapsedRealtime()
        while (true) {
            delay(if (step is ControlStep.Scroll) 400 else 200)
            panel.clicking = false
            val now = read { tree.observedAfter(before, step, next) }
            if (now != null) return if (before.sameApp(now)) now else leave(R.string.screen_handoff)
            if (elapsedRealtime() - since >= 3_000) leave(R.string.screen_unverified)
        }
    }

    /** Part of scrolling until something appears. Returns only if there is a reason to scroll on. */
    private suspend fun showIfFound(sought: ControlStep.ScrollUntil, now: ControlScreen, lastLook: Boolean) {
        val target = now.resolve(ControlStep.Point(sought.label))
        when (now.match(ControlStep.WaitFor(sought.label))) {
            LabelMatch.UNAVAILABLE -> refuse(R.string.screen_missing)
            LabelMatch.FOUND -> if (target != null) show(target, now, R.string.screen_found)
            LabelMatch.ABSENT -> if (now.resolve(ControlStep.Scroll(sought.direction)) == null) {
                say(service.getString(R.string.screen_seek_end, sought.label))
            }
        }
        if (lastLook) say(service.getString(R.string.screen_seek_end, sought.label))
    }

    /**
     * Waits for a label to appear. For a [row] that is to be read, the field that was typed into must
     * keep its text the whole time, so that the row can't belong to another search.
     */
    private suspend fun awaitLabel(
        before: ControlScreen, plan: ControlPlan, step: ControlStep.WaitFor, row: ControlStep.ReadRow?
    ): ControlScreen {
        val entry = if (row == null) null
            else plan.entries.singleOrNull()?.takeIf { it.text == row.label } ?: leave(R.string.screen_changed)
        val patience = plan.waitDeadline(elapsedRealtime()) - elapsedRealtime()
        val found = withTimeoutOrNull(patience) {
            var last: ControlScreen? = null
            if (row == null) delay(220)
            while (true) {
                val now = read { tree.snapshot(entry) }
                panel.clicking = false
                if (now == null || !before.sameApp(now)) leave(R.string.screen_changed)
                val match = now.match(step)
                if (match == LabelMatch.UNAVAILABLE) leave(R.string.screen_missing)
                // Lists often show a title before the rest of its row, so a row has to be seen twice.
                val ready = row == null || now == last && before.canContinue(plan.current, row, now)
                if (match != LabelMatch.ABSENT && ready) return@withTimeoutOrNull now
                last = now
                delay(200)
            }
            @Suppress("UNREACHABLE_CODE") null
        }
        if (found == null) {
            checkTime(plan)
            if (row != null) leave(R.string.screen_no_row)
            throw CommandEnd(service.getString(R.string.screen_wait_timeout, step.label), CommandEnd.How.LEAVE)
        }
        page = found
        panel.changed(found)
        return found
    }
}
