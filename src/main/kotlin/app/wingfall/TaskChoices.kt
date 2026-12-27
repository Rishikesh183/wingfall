package app.wingfall

import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/* What the phone makes of a step that the model chose: whether it fits the goal, and whether the user has to agree. */

/**
 * A question that nobody answers for this long is taken as a no. People leave a long task to itself, so they need time
 * to notice; the page is checked again after they agree.
 */
private const val ANSWER_WITHIN = 120_000L

/** Checks [proposal] against the goal and carries it out. Returns the screen if that left a fresh look at it. */
internal suspend fun TaskRun.consider(proposal: AgentAction): AgentScreen? {
    val step = if (open && sharing) task.continuing(proposal) else proposal
    traceStep("plan turn=${journal.turns} action=${step.javaClass.simpleName} rows=${screen?.items?.size ?: 0}")
    checkScope(step)
    if (step == AgentAction.Blocked) blocked()
    checkSearched(step)
    if (leavesListUnread(step)) return null
    if (source?.let(tree::handsOff) == true && !step.worksWithoutReading()) throw Halt(R.string.agent_settings_private)
    return when (step) {
        is AgentAction.Answer -> reply(step)
        is AgentAction.Draft -> {
            if (observing || journal.progressed) throw Halt(R.string.agent_manual)
            present { answer.show(step) }
        }
        AgentAction.Inspect -> inspect()
        AgentAction.Apps -> {
            needScreen()
            loadApps()
            listApps()
        }
        is AgentAction.LocateApp -> {
            needScreen()
            if (!goal.supplies(step.app) && availableApps.none { it.equals(step.app, true) }) {
                throw Rethink("Name an app that the user named, or ask for the available apps first.", R.string.agent_missing)
            }
            loadApps()
            showIcon(step)
        }
        is AgentAction.Launch -> {
            val settings = step is AgentAction.Settings || step is AgentAction.Open && service.isSettingsName(step.app)
            if (!settings) loadApps()
            launch(step)
        }
        is AgentAction.Draw -> draw(step)
        is AgentAction.Navigate -> navigate(step)
        else -> {
            val page = screen ?: throw Halt(if (sharing) R.string.agent_manual else R.string.agent_needs_screen)
            useScreen(step, page)
        }
    }
}

private suspend fun TaskRun.useScreen(step: AgentAction, page: AgentScreen): AgentScreen? = when (step) {
    is AgentAction.Done -> finishWithProof(step.evidence)
    AgentAction.Submit -> submitTypedSearch(page)
    is AgentAction.Swipe, is AgentAction.Drag -> gesture(step, page)
    AgentAction.Wait -> {
        if (!journal.begin(page, step)) throw Rethink("Waiting has not helped. Choose something else to do.")
        strip.update(DriftMood.THINKING, heading, text(R.string.agent_wait))
        waitForNews(page)
        null
    }
    else -> touch(step, page)
}

// ---- Does the step fit the goal?

private fun TaskRun.checkScope(step: AgentAction) {
    if (scope != null && step != AgentAction.Blocked && !scope.permits(step, screen != null)) {
        throw Rethink("Keep to the requested format and the tools that were offered.", R.string.agent_format)
    }
    if (open && sharing && task.needsReport && (step is AgentAction.Done || step is AgentAction.Point)) {
        throw Rethink("The user asked for a report. Read the screens it needs and answer every part of it.",
            R.string.agent_unverified)
    }
    // Asking for a draft says nothing about reading the screen or using an app.
    val writes = step is AgentAction.Draft || step is AgentAction.Answer || step == AgentAction.Blocked
    if (draft && !writes) throw Halt(R.string.agent_manual)
}

private fun TaskRun.blocked(): Nothing {
    val stuck = journal.feedback != null
    if (stuck && call == null && !draft && lastIssue == R.string.agent_stuck && focused()) ask(text(R.string.task_help))
    throw Halt(when {
        stuck -> lastIssue
        observing -> R.string.agent_manual
        else -> R.string.agent_declined
    })
}

/** A task that includes a search is not over until its results were seen. */
private fun TaskRun.checkSearched(step: AgentAction) {
    val sought = search ?: return
    val ends = when (step) {
        is AgentAction.Done, is AgentAction.Answer -> true
        is AgentAction.Launch -> step.launchOnly
        is AgentAction.Navigate -> !step.follow
        else -> false
    }
    if (!ends || sought.verifiedOn(screen) || answersFromPicture(step)) return
    if (step is AgentAction.Answer && (wasSeen(sought) || leftUnanswered)) return
    throw Rethink(
        if (sought.input == PendingSearch.Input.MISSING) "The app is open, but nothing was searched yet. Use its search field, or report blocked."
        else "There is no result for that search on screen. Look at the search controls, wait if it is loading, or report blocked.",
        R.string.agent_unverified)
}

/** Goals that depend on having seen every option, or on their order. */
private val choosing = Regex("""\b(?:compare|comparison|near(?:est|by|er)?|close(?:st|r)|cheap(?:est|er)?|lowest|highest|best|better|earliest|latest|fastest|all|every)\b|दाम|सस्त|नज़दीक|नजदीक|सबसे|तुलना|దగ్గర|చౌక|తక్కువ|పోల్చ|మంచి""", RegexOption.IGNORE_CASE)
internal fun choosesAmong(goal: String) = choosing.containsMatchIn(goal)

/** The long lists on this page: at least two fifths of its height, with some rows in them. */
private fun AgentScreen.longLists(): List<ControlTarget> {
    val height = source.frame?.height ?: return emptyList()
    return items.map { it.target }.filter { list ->
        list.scrollable && list.height * 5 >= height * 2 && items.count { it.target !== list && list.around(it.target) } >= 5
    }
}

/** More of a long list is further down. */
internal fun AgentScreen.unreadList() = longLists().any { ScrollDirection.DOWN in it.scrollActions }

/** A long list was scrolled to its last row. */
internal fun AgentScreen.listEnds() =
    longLists().any { ScrollDirection.UP in it.scrollActions && ScrollDirection.DOWN !in it.scrollActions }

/**
 * The best option may be further down in a list that Drift has taken notes from. The model hears that
 * once for each app before it goes elsewhere. After that it is free to go on.
 */
private fun TaskRun.leavesListUnread(step: AgentAction): Boolean {
    val pkg = source?.packageName ?: return false
    val leaves = step is AgentAction.Answer || step is AgentAction.AppSearch || step is AgentAction.Open || step is AgentAction.Search
    if (!leaves || !open || call != null || live || pkg !in unreadLists || pkg in listsMentioned) return false
    if (leftUnanswered || !choosesAmong(goal)) return false
    listsMentioned += pkg
    traceStep("list not read to its end")
    journal.advise("Not done yet. The list in ${appName(pkg)} that you took notes from goes on below what you have read, so a better option may be in it. " +
        "Go back to it if it is not on screen. " +
        "If the page can put it in an order that fits the goal, such as nearest or cheapest first, choose that and read the top. " +
        "Otherwise read further. If the goal compares something that your notes don't have yet, such as a price, " +
        "open the one or two best options to read it, as long as that commits to nothing. If you still leave before its end, say in the answer that you saw only part of it.")
    return true
}

internal fun TaskRun.wasSeen(sought: PendingSearch) = seenSearch == sought.packageName to sought.query

/** A picture with the header blacked out can support an answer. It never proves that something was done. */
internal fun TaskRun.answersFromPicture(step: AgentAction) = step is AgentAction.Answer && plannedWithImage &&
    search?.input == PendingSearch.Input.TYPED && screen?.source?.headerMask != null

/** Steps that use only Drift's own window or Android itself, so they also work from a page that must not be read. */
private fun AgentAction.worksWithoutReading() = when (this) {
    is AgentAction.Answer, is AgentAction.Draft, is AgentAction.Launch, is AgentAction.LocateApp, AgentAction.Apps -> true
    is AgentAction.Draw -> canvas == null
    is AgentAction.Navigate -> key != SystemNavigation.HIDE_KEYBOARD
    else -> false
}

internal fun TaskRun.needScreen() {
    if (!sharing) throw Halt(R.string.agent_needs_screen)
}

private suspend fun TaskRun.inspect(): AgentScreen? {
    needScreen()
    if (observing) throw Rethink("You already have the current screen. Use the rows you were given.")
    startWatching()
    loadApps()
    return null
}

private suspend fun TaskRun.waitForNews(page: AgentScreen) {
    val until = elapsedRealtime() + 850
    while (true) {
        // A spinner sends an event for every frame. Those must not cost a model turn each.
        changeWithin((until - elapsedRealtime()).coerceAtLeast(0))
        if (elapsedRealtime() >= until) return
        val origin = here()
        val now = readHere { tree.agentSnapshot(origin, ::valid)?.forAgent(page.app) } ?: continue
        if (now.source.requiresPerson()) throw Halt(R.string.agent_challenge)
        if (now.source.editorSizes != page.source.editorSizes && !page.source.keepsText(now.source)) throw Halt(R.string.agent_focus)
        if (now.fingerprint() != page.fingerprint()) return
    }
}

private suspend fun TaskRun.listApps(): AgentScreen? {
    if (availableApps.isNotEmpty()) throw Rethink("You already have the list of availableApps.")
    val names = apps.map { it.label }.filter { apps.uniqueApp(it) != null }.take(200)
    if (names.isEmpty()) throw Rethink("This phone has no apps that can be opened.")
    val question = service.resources.getQuantityString(R.plurals.agent_apps, names.size, names.size, model.config.model)
    approve(AgentAction.Apps, question, Decision.REVIEW)
    val origin = source
    val same = readHere { tree.sessionSource() == origin && service.agentDirectory().entries() == apps }
    if (!same) throw Halt(R.string.agent_focus)
    availableApps = names
    return null
}

// ---- Does the user agree?

/**
 * Shows what is about to happen. A harmless step goes on by itself, others wait for "Allow". Returns
 * once the step may be carried out on the screen it was meant for, and leaves in any other case.
 */
internal suspend fun TaskRun.approve(step: AgentAction, label: String, decision: Decision, onlyThisScreen: Boolean = false) {
    hold()
    traceStep("preview ${step.javaClass.simpleName} $decision")
    refuse(step, decision)
    val launching = step is AgentAction.Launch
    if (launching || step is AgentAction.Draw || step is AgentAction.LocateApp || step == AgentAction.Apps) strip.reveal()
    val asks = decision == Decision.REVIEW || !quick
    reviewingLaunch = asks && step is AgentAction.Open && goal.supplies(step.app)
    reviewTarget = (step as? AgentAction.Tap)?.let { screen?.item(it.id)?.target }

    val delicate = asks || step is AgentAction.Point || step is AgentAction.Navigate || step is AgentAction.Type
    if (!launching && delicate) screen?.let { stillThere(step, it, asks) }
    if (asks) askPermission(label) else announce(label)

    hold()
    service.voiceReview.cancel()
    val shown = checkedScreen
    decided()
    // An app is only marked as opened right before it is.
    if (!launching && !journal.begin(screen, step)) throw Rethink("That was already tried on this screen. Do something different.")
    if (step !is AgentAction.Tap) output = null
    phase = TaskRun.Phase.ACTING
    strip.update(DriftMood.WORKING, heading, label)
    if (shown != null && (asks || launching)) sameAsShown(shown, asks, onlyThisScreen)
    else if (launching) {
        val origin = source
        if (readHere(tree::sessionSource) != origin) throw Halt(R.string.agent_focus)
    }
}

private fun TaskRun.refuse(step: AgentAction, decision: Decision) {
    // Nothing is pressed or typed, and the rest of the task may not need this step at all.
    if (decision == Decision.MANUAL) throw Rethink("Refused. Only the user may do that. Take another way, or answer " +
        "with what you know and say what is left for the user to do.", R.string.agent_manual)
    if (decision == Decision.MISSING) throw Rethink(
        if (step is AgentAction.Scroll) "The list ends here, and swiping will not show more. Answer from what you have seen, even if nothing fits."
        else "That control can't be used now. Choose something else.")
    if (!journal.repeated(screen, step)) return
    val dead = step is AgentAction.Tap && step.id in journal.unavailable(screen)
    throw Rethink(if (dead) "That control did nothing the last time. Take another way, or ask the user for the missing choice."
        else "You tried exactly that before. Use another control or ask the user. Do not repeat it.")
}

/** A list can replace a row, or a menu can close, while the model is thinking. */
private suspend fun TaskRun.stillThere(step: AgentAction, page: AgentScreen, asks: Boolean) {
    val origin = here()
    // A page can't be read for a moment while something on it closes. If it stays that way, the next look ends the task.
    val now = readHere { tree.agentSnapshot(origin, ::valid) }
        ?: throw if (open && call == null) LookAgain(400) else Halt(R.string.agent_private)
    if (now.requiresPerson()) throw Halt(R.string.agent_challenge)
    if (page.source.stillMatches(now)) return
    if (!page.source.canRefresh(now)) {
        if (stillOpening(page.source, now)) throw LookAgain(260)
        if (page.source.keepsText(now)) moved()
        throw Halt(R.string.agent_focus)
    }
    if (step is AgentAction.Navigate && !asks) return
    if (keepsReviewTarget(page.source, now)) return
    val pointed = (step as? AgentAction.Point)?.takeIf { !asks && !plannedWithImage }?.let { page.item(it.id) }
    if (pointed == null || page.beforePoint(now, pointed) == null) moved()
}

private suspend fun TaskRun.announce(label: String) {
    phase = TaskRun.Phase.PREVIEW
    strip.update(DriftMood.WORKING, heading, label, pauseButton, clicked = ::pause)
    val drawn = CompletableDeferred<Unit>()
    strip.afterPreview { drawn.complete(Unit) }
    drawn.await()
}

private suspend fun TaskRun.askPermission(label: String) {
    if (leftUnanswered) unanswered()
    feed?.follow(null)
    phase = TaskRun.Phase.REVIEW
    val allowed = CompletableDeferred<Unit>()
    val allow: () -> Unit = { allowed.complete(Unit) }
    strip.update(DriftMood.PAUSED, text(R.string.agent_review), label, R.string.agent_allow, approve = true,
        truncated = { halt(R.string.agent_too_long) }, clicked = allow)
    if (spoken || call != null) {
        service.voiceReview.start(strip, label,
            current = { phase == TaskRun.Phase.REVIEW && !allowed.isCompleted && allowed.isActive && focused() },
            reject = { if (call == null) service.showHandle() else finish(text(R.string.talk_declined), DriftMood.PAUSED) },
            approve = allow)
    }
    withTimeoutOrNull(ANSWER_WITHIN) { allowed.await() } ?: unanswered()
}

/**
 * No answer means no, so the step is not carried out. What was found so far should not be lost with it, so a task with
 * notes goes on without that step. Nobody seems to be there, so it does not wait for an answer again either.
 */
private fun TaskRun.unanswered(): Nothing {
    service.voiceReview.cancel()
    val goesOn = open && call == null && !live && notes.all.isNotEmpty()
    if (!goesOn) throw Halt(R.string.preview_expired)
    leftUnanswered = true
    traceStep("question left unanswered")
    throw Rethink("The user did not answer, so this step was not done. They seem to be away, so no step that needs their OK is possible now. Do what else the goal needs " +
        "without it, or answer from your notes now. Say in the answer what you could not check, and that it needs the user's OK.",
        R.string.preview_expired)
}

/** What the user agreed to must still be what is on screen. */
private suspend fun TaskRun.sameAsShown(shown: ControlScreen, asked: Boolean, onlyThisScreen: Boolean) {
    val origin = here()
    val now = readHere { tree.agentSnapshot(origin, ::valid) } ?: throw Halt(R.string.agent_private)
    if (now.requiresPerson()) throw Halt(R.string.agent_challenge)
    if (now.editorSizes != shown.editorSizes) {
        // An empty field that came or went is the app at work and not somebody typing.
        if (shown.keepsText(now)) moved() else throw Halt(R.string.agent_focus)
    }
    if (onlyThisScreen && !asked && !shown.matchesReview(now, false)) moved()
    if (!asked && !onlyThisScreen || shown.matchesReview(now, reviewingLaunch)) return
    if (onlyThisScreen || !keepsReviewTarget(shown, now)) throw Halt(R.string.agent_focus)
}
