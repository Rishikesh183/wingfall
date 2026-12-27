package app.wingfall

import android.os.SystemClock.elapsedRealtime
import app.wingfall.TaskRun.Phase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/* Using what is on screen: one control, a swipe, or a system button. And finding out what that did. */

/** How long an action may take to show an effect. */
private const val EFFECT_WITHIN = 4_500L
/** A busy app may offer its Search key a little late. */
private const val SEARCH_KEY_WITHIN = 2_500L
private const val MOST_EXTRA_TAPS = 2

// ---- One control

/** A step on one row, along with what the phone thinks of it. */
private class Move(
    val step: AgentAction, val page: AgentScreen, val row: AgentItem,
    val control: ControlStep, val label: String, val decision: Decision
) {
    val plainTap = control is ControlStep.Tap && !control.hold
    val goesAhead = decision == Decision.DIRECT && step is AgentAction.Tap
}

internal suspend fun TaskRun.touch(step: AgentAction, page: AgentScreen, fromLaunch: Boolean = false): AgentScreen? {
    val row = rowFor(step, page) ?: throw Rethink("There is no such ID on this screen. Take one from the current rows.")
    val move = judge(step, page, row)
    if (step !is AgentAction.Scroll && move.decision != Decision.MANUAL) strip.reveal(row.target)
    // The user has to see which one is meant.
    if (row.isUnnamed && move.decision == Decision.REVIEW) {
        val searchFirst = page.offersSearch(search) || page.canSearch() && searchPreferred.add(page.source.packageName)
        if (searchFirst) throw Rethink("That button has no name, but this page has a search control. Use that instead.", R.string.agent_unverified)
    }
    if (row.isUnnamed && move.decision == Decision.REVIEW) service.cursor.show(row.target, move.control, null)
    approve(step, move.label, move.decision)
    return Touch(this, move, fromLaunch).carryOut()
}

private fun rowFor(step: AgentAction, page: AgentScreen): AgentItem? = when (step) {
    is AgentAction.Tap -> page.item(step.id)
    is AgentAction.Hold -> page.item(step.id)
    is AgentAction.Type -> page.item(step.id)
    is AgentAction.Point -> page.item(step.id)
    is AgentAction.Scroll ->
        if (step.id != null) page.item(step.id) else page.items.singleOrNull { step.direction in it.target.scrollActions }
    else -> null
}

private fun TaskRun.judge(step: AgentAction, page: AgentScreen, row: AgentItem): Move {
    val pkg = page.source.packageName
    val sought = search?.takeIf { it.packageName == pkg }
    fun move(control: ControlStep, label: String, decision: Decision) = Move(step, page, row, control, label, decision)
    return when (step) {
        is AgentAction.Tap -> move(ControlStep.Tap(row.label), text(R.string.agent_tap, row.label),
            row.tapDecision(goal, screen = page.source,
                results = sought?.takeIf { onResults && it.web != null }?.query,
                typed = sought?.takeIf { it.web == null }?.query,
                trusted = service.opensFreely && !chatPackage(pkg)))
        is AgentAction.Hold -> move(ControlStep.Tap(row.label, hold = true), text(R.string.step_hold, row.label),
            row.tapDecision(goal, hold = true))
        is AgentAction.Type -> {
            traceStep("entry row=${row.id} editable=${row.target.editable} search=${row.target.isSearchControl()}")
            val searchedIn = search?.takeIf { it.web == null }?.packageName ?: seenSearch?.first
            val label = if (step.submit) R.string.agent_type_search else R.string.agent_type
            move(ControlStep.Type(row.label, step.text), text(label, step.text, row.label),
                row.entryDecision(goal, step.text, page.app, pkg == startingApp, step.submit, namedApps,
                    searching = service.opensFreely && pkg == searchedIn))
        }
        is AgentAction.Scroll -> move(ControlStep.Scroll(step.direction), text(R.string.agent_scroll, step.direction.name.lowercase()),
            if (step.direction in row.target.scrollActions) Decision.DIRECT else Decision.MISSING)
        is AgentAction.Point -> move(ControlStep.Point(row.label), text(R.string.agent_point, row.label), Decision.DIRECT)
        else -> throw Halt(R.string.agent_format)
    }
}

/**
 * Carries out an approved [move]. Between the model's look and the press a page can move, so every
 * press starts with a new look, and each kind of step allows only what can't make it hit something else.
 */
private class Touch(private val run: TaskRun, private val move: Move, fromLaunch: Boolean) {
    private val origin = run.here()
    private val page = move.page
    private val control = move.control
    private val directTap = run.quick && move.goesAhead
    /** Chosen by its name and not from a picture, which would be of the old layout. */
    private val byName = fromLaunch || !run.plannedWithImage
    private val directPoint = run.quick && byName && move.step is AgentAction.Point
    private val opensSearch = directTap && byName && run.search?.input == PendingSearch.Input.MISSING &&
        move.row.label.lowercase() in searchLabels && !move.row.target.selected
    private val opensTab = directTap && byName && move.row.target.node.navigationRole()

    suspend fun carryOut(): AgentScreen? {
        val now = snapshot()
        val view = recognised(now)
        if (view != null) {
            val row = view.item(move.row.id) ?: throw Halt(R.string.agent_focus)
            if (view !== page) run.strip.reveal(row.target)
            return press(view, row, mayFollow = directPoint || opensTab)
        }
        if (!opensTab || now == null || !page.awaitingTabLayout(now, move.row)) return displaced(page, now, move.row.target)
        // Tabs often slide into place once, right after an app opened.
        delay(85)
        run.hold()
        val settled = page.afterLayout(snapshot(), move.row) ?: throw Halt(R.string.agent_focus)
        val row = settled.item(move.row.id) ?: throw Halt(R.string.agent_focus)
        run.strip.reveal(row.target)
        return press(settled, row, mayFollow = false)
    }

    private suspend fun snapshot() = run.readHere { run.tree.agentSnapshot(origin, run::valid) }

    /** The page to press on, if [now] still is the one the step was meant for. */
    private fun recognised(now: ControlScreen?): AgentScreen? {
        val before = page.source
        val target = move.row.target
        val same = before.stillMatches(now) || opensSearch && before.sameSearchButton(now, target) ||
            move.plainTap && before.keepsTarget(now, target) ||
            move.step is AgentAction.Scroll && before.keepsList(now, target, move.step.direction)
        return when {
            same -> page
            directPoint -> page.beforePoint(now, move.row)
            directTap && byName -> page.afterLayout(now, move.row)
            else -> null
        }
    }

    private suspend fun press(first: AgentScreen, firstRow: AgentItem, mayFollow: Boolean): AgentScreen? {
        var view = first
        var row = firstRow
        var follows = mayFollow
        while (true) {
            run.service.cursor.show(row.target, control, null)
            run.hold()
            val after = if (control is ControlStep.Point) {
                val now = snapshot()
                if (view.source.stillMatches(now) || directPoint && view.stableTarget(now, row.target)) {
                    run.done(move.label, keepCursor = true)
                }
                now
            } else when (val result = dispatch(view, row)) {
                AgentDispatch.Sent -> return sent(view, row)
                is AgentDispatch.Changed -> result.screen
                else -> {
                    val harmless = result == AgentDispatch.Unsettled || move.step is AgentAction.Scroll
                    if (!harmless) throw Halt(R.string.agent_focus)
                    if (result == AgentDispatch.Unsettled && move.step is AgentAction.Tap) run.journal.unattempted(page, move.step)
                    run.moved()
                }
            }
            // Nothing was pressed. The control itself may have moved a little, which is followed once.
            val shifted = if (follows) view.afterLayout(after, row) else null
            val next = shifted?.item(row.id)
            if (shifted == null || next == null || next.target == row.target) return displaced(view, after, row.target)
            run.phase = Phase.ACTING
            run.strip.reveal(next.target)
            view = shifted
            row = next
            follows = false
        }
    }

    /** A news or shop result often opens in an app of its own. That app is then followed. */
    private var followsResult = false

    private suspend fun dispatch(view: AgentScreen, row: AgentItem): AgentDispatch {
        val sought = run.search
        followsResult = move.goesAhead && sought?.web != null &&
            (run.service.opensFreely || run.onResults && move.row.label.isResultFor(sought.query, 1))
        // Scrolling stays on the page of results, even once the search box is out of sight.
        if (control !is ControlStep.Scroll) run.onResults = false
        if (control is ControlStep.Type) run.followedInto = null
        run.pendingClick = true
        run.phase = Phase.CHECKING
        run.feed?.follow(null)
        var result: AgentDispatch
        var tries = 0
        while (true) {
            var touched = false
            val press = if (move.plainTap) run.service.fingerPress(origin, run.strip.bounds) else null
            val finger = press?.let { { x: Int, y: Int -> it(x, y).also { sent -> touched = sent == true } } }
            result = run.read {
                run.tree.agentPerform(origin, row.target, control, view.source, opensSearch, move.plainTap, finger, run::valid)
            }
            if (touched) {
                traceStep("pressed like a finger")
                delay(120)
            }
            // Nothing was sent, because the page moved while it was read or took too long. The model couldn't do better.
            if (result != AgentDispatch.Unsettled || !move.plainTap || ++tries > MOST_EXTRA_TAPS) break
            delay(200)
            run.hold()
        }
        traceStep("dispatch row=${row.id} result=${result.javaClass.simpleName}")
        if (result != AgentDispatch.Sent) {
            run.pendingClick = false
            run.hold()
        }
        return result
    }

    private suspend fun sent(view: AgentScreen, row: AgentItem): AgentScreen? {
        val target = row.target
        if (control is ControlStep.Tap && target.opensSearch()) {
            run.editorDeadline = elapsedRealtime() + EFFECT_WITHIN
            run.search = run.search?.copy(openedSearch = true)
            // The search page is as new as an app that was just opened, and builds itself up in the same way.
            run.settleUntil = elapsedRealtime() + PAGE_SETTLES
            run.settles = 0
        }
        val step = move.step
        return run.outcome(view, Deed(move.label, tapped = control is ControlStep.Tap,
            chosen = row.label.takeIf { control is ControlStep.Tap && !control.hold },
            entry = (control as? ControlStep.Type)?.let { VerifiedEntry(target, it.text) },
            submit = step is AgentAction.Type && step.submit,
            pressed = target.takeIf { move.plainTap },
            lastTab = target.takeIf { move.goesAhead && step is AgentAction.Tap && step.finishOnSelection },
            followsResult = followsResult))
    }

    /** The control is not where it was, and nothing was pressed. Works out whether that is worth another try. */
    private suspend fun displaced(before: AgentScreen, now: ControlScreen?, target: ControlTarget): AgentScreen? {
        val step = move.step
        traceStep("layout changed search=$opensSearch fresh=${now != null} count=${now?.targets?.size}")
        val sameFields = now != null && before.source.canRefresh(now)
        val again = when (step) {
            // A page that can't be read for a moment, as while an advert closes, is simply looked at again.
            is AgentAction.Tap -> sameFields || now != null && before.source.keepsText(now) || now == null && run.focused() || directTap && before.canReplan(now, target)
            is AgentAction.Point -> directPoint && before.canReplan(now, target)
            // A search page slides into place with its keyboard. While every field is empty, nobody has typed anything.
            is AgentAction.Type -> now != null && before.source.keepsText(now) && now.editorSizes.all { it == 0 }
            is AgentAction.Scroll -> now == null || !now.requiresPerson() && now.packageName == before.source.packageName
            else -> false
        }
        val searchAgain = opensSearch && run.searchRefreshes < 3 && (now == null || sameFields) && run.focused()
        if (!again && !searchAgain) throw Halt(R.string.agent_focus)
        if (step !is AgentAction.Point) run.journal.unattempted(page, step)
        run.service.clearCursor()
        if (searchAgain) {
            run.searchRefreshes++
            run.phase = Phase.OBSERVING
            delay(160)
            return null
        }
        // Some lists never hold still long enough. Then page through them as a reader would.
        val swipe = (step as? AgentAction.Scroll)?.direction?.opposite()
        if (swipe != null && now != null && run.mayPage(now)) return run.gesture(AgentAction.Swipe(swipe), now.forAgent(before.app))
        run.moved()
    }
}

/** To see more below, the finger goes up. */
private fun ScrollDirection.opposite() = when (this) {
    ScrollDirection.DOWN -> ScrollDirection.UP
    ScrollDirection.UP -> ScrollDirection.DOWN
    else -> null
}

internal suspend fun TaskRun.submitTypedSearch(page: AgentScreen): AgentScreen? {
    if (page.source.searchField == null) throw Rethink("The keyboard has no Search key now. Use a search button if there is one.")
    val origin = here()
    val label = text(R.string.agent_submit)
    approve(AgentAction.Submit, label, Decision.REVIEW)
    phase = Phase.CHECKING
    if (!read { tree.agentSubmitFocusedSearch(origin, page.source, ::valid) }) throw Halt(R.string.agent_focus)
    return outcome(page, Deed(label))
}

// ---- What did it do?

/** Something that was sent to an app. */
internal class Deed(
    val label: String,
    val tapped: Boolean = false,
    /** Text that must be in its field afterwards. */
    val entry: VerifiedEntry? = null,
    /** Press the Search key once the text is there. */
    val submit: Boolean = false,
    val pressed: ControlTarget? = null,
    /** The words on what was tapped. */
    val chosen: String? = null,
    /** A tab that ends the task once it is selected. */
    val lastTab: ControlTarget? = null,
    val followsResult: Boolean = false
)

private fun AgentScreen.states() = items.map { it.label to it.flags() }

/** Waits for the effect of [deed]. Returns the new screen if it can be used as it is. */
internal suspend fun TaskRun.outcome(before: AgentScreen, deed: Deed): AgentScreen? {
    val since = elapsedRealtime()
    fun elapsed() = elapsedRealtime() - since
    val wasEditing = before.source.targets.any { it.editorFocused }
    var candidate: ControlScreen? = null
    var pause = 85L
    var forChange = true
    while (true) {
        if (forChange) changeWithin(pause) else delay(pause)
        val now = read(tree::selectionSource)
        pendingClick = false
        forChange = true
        if (now == null && elapsed() < EFFECT_WITHIN) {
            pause = 95
            continue
        }
        val elsewhere = now != null && now.packageName != before.source.packageName
        // A payment app is never handed out as a source. A chat is no place for a search result to lead to.
        if (now == null || elsewhere && (!deed.followsResult || chatPackage(now.packageName))) throw Halt(R.string.agent_handoff)
        if (now != source && (deed.entry != null || candidate != null)) throw Halt(R.string.agent_focus)
        source = now
        val after = read {
            if (deed.entry != null && !tree.agentMatches(now, deed.entry, ::valid)) null
            else tree.agentSnapshot(now, ::valid)?.forAgent(if (elsewhere) service.appLabel(now.packageName) else before.app)
        }
        if (after?.source?.requiresPerson() == true) throw Halt(R.string.agent_challenge)
        val keyboardMoved = after != null && wasEditing != after.source.targets.any { it.editorFocused }
        val unchanged = deed.entry == null && !keyboardMoved && after != null &&
            after.fingerprint() == before.fingerprint() && after.source.editorMarks == before.source.editorMarks
        if (after == null || unchanged) {
            if (elapsed() < EFFECT_WITHIN) {
                pause = 120
                continue
            }
            if (after == null) {
                // Nothing was typed before the tap, so nothing is lost by going back from where it led.
                if (deed.entry != null && !elsewhere) {
                    // Nothing was submitted, and typing replaces what a field holds, so another way may be tried.
                    traceStep("typed text not seen")
                    throw Rethink("The text can't be seen in that field, so it may not be the right one. Nothing was submitted. " +
                        "Use another field, or a Search button if there is one.", R.string.agent_unverified)
                }
                val typed = before.source.editorSizes.any { it > 0 } && before.source.headerMask == null
                if (!deed.tapped || deed.entry != null || typed || elsewhere) throw Halt(R.string.agent_unverified)
                journal.observed(deed.label, "led to a page that can't be read")
                closedByTap = now
                return null
            }
            nothingHappened(before, deed)
        }
        hold()
        if (directControl) done(text(R.string.agent_control_done, deed.label))
        if (deed.entry != null) noticeTyped(now, deed.entry)
        if (deed.submit && deed.entry != null) {
            if (after.source.searchField == null && elapsed() < 450) {
                pause = 55
                continue
            }
            if (read { tree.agentSubmitSearch(now, deed.entry, ::valid) }) return outcome(after, Deed(deed.label))
            hold()
            if (!read { tree.agentMatches(now, deed.entry, ::valid) }) throw Halt(R.string.agent_focus)
            if (elapsed() < SEARCH_KEY_WITHIN) {
                pause = 200
                continue
            }
            journal.observed("Typed into the field", "text verified")
            throw Rethink("The text is in the field, but the keyboard has no Search key. Look for results or a search button. Do not type it again.")
        }
        val old = before.states().toSet()
        val news = after.items.filter { it.label to it.flags() !in old }.take(3).joinToString(", ") { it.label }
        // A menu can lose rows before the next page appears, and a keyboard resizes the whole page.
        val unsteady = candidate != after.source || news.isBlank() && !keyboardMoved
        val mayStillMove = deed.entry == null && deed.lastTab == null && (deed.tapped || wasEditing || keyboardMoved)
        if (mayStillMove && unsteady && elapsed() < 450) {
            phase = Phase.OBSERVING
            pause = if (candidate == null && keyboardMoved) 225 else 75
            forChange = false
            candidate = after.source
            continue
        }
        return accept(before, after, now, deed, news)
    }
}

private fun TaskRun.nothingHappened(before: AgentScreen, deed: Deed): Nothing {
    if (deed.pressed != null) journal.noEffect(before, deed.pressed, deed.label) else journal.accepted(deed.label)
    if (deed.tapped && (directControl || search == null && isCaptureRequest(goal))) {
        // Pressing a shutter again would take a second picture.
        traceStep("accepted unchanged no-replay")
        done(text(R.string.task_accepted), DriftMood.PAUSED, revisable = true)
    }
    throw Rethink("Android accepted ${deed.label}, but no label changed. What is in a filled field is hidden from you. Do not repeat it.")
}

private fun TaskRun.noticeTyped(now: SelectionSource, entry: VerifiedEntry) {
    if (entry.target.isSearchControl()) journal.searched(now.packageName)
    val sought = search ?: return
    val same = sought.query.equals(entry.text, true)
    val searches = sought.packageName == now.packageName && (entry.target.isSearchControl() || same && sought.openedSearch)
    // With other words than planned, those are what is searched for now.
    if (searches && sought.web == null) search = sought.copy(query = entry.text, input = PendingSearch.Input.TYPED)
    else if (searches && same) search = sought.copy(input = PendingSearch.Input.TYPED)
}

private suspend fun TaskRun.accept(
    before: AgentScreen, after: AgentScreen, now: SelectionSource, deed: Deed, news: String
): AgentScreen? {
    if (deed.tapped) {
        navigatedInApp = true
        if (deed.followsResult) followedInto = now.packageName
        // The page behind a result no longer shows results. A setup page can change without having shown any.
        val found = deed.chosen?.let { search?.foundWithout(it, before.source.packageName) } == true
        if (found || deed.followsResult || search?.verifiedOn(before) == true) search = null
        output = after.newOutput(before, output)
    }
    if (open) {
        task.leaving(before)
        deed.pressed?.let { task.reached(it.label) }
    }
    settleUntil = elapsedRealtime() + PAGE_SETTLES
    journal.observed(deed.label, when {
        deed.entry != null -> "text verified"
        output != null -> "a new private result is ready to check"
        else -> news.ifBlank { "screen changed" }
    })
    phase = Phase.OBSERVING
    feed?.follow(now.windowId)
    if (deed.lastTab != null && output == null && search == null && after.confirmsSelection(before, deed.lastTab, goal)) {
        screen = after
        finishWithProof(deed.lastTab.label, keepCursor = true)
    }
    // This look is new enough for the next turn, unless that needs a picture of a page at rest.
    return after.takeUnless { vision || it.items.isEmpty() }
}

// ---- Swiping and dragging

/** Whether Drift may swipe through this page without asking. Fields and chats are left out. */
internal fun TaskRun.mayPage(page: ControlScreen) = service.opensFreely && !chatPackage(page.packageName) &&
    page.targets.none { it.editorFocused } && page.canAgentSwipe() && !service.keyboardVisible()

internal suspend fun TaskRun.gesture(step: AgentAction, page: AgentScreen): AgentScreen? = when (step) {
    is AgentAction.Swipe -> swipe(step, page)
    is AgentAction.Drag -> drag(step, page)
    else -> throw Halt(R.string.agent_format)
}

private const val NO_GESTURE = "That gesture is not possible here. There may be a keyboard in the way, or no place that can be swiped or dragged."

private suspend fun TaskRun.swipe(step: AgentAction.Swipe, page: AgentScreen): AgentScreen? {
    val asked = step.id?.let { page.item(it) ?: throw Rethink("That area is not on screen. Take an ID from the current rows.") }
    // Reading on is harmless. An area that can't be swiped by itself moves with its page.
    val reading = step.direction.opposite() != null && mayPage(page.source) &&
        (asked == null || !page.source.canAgentSwipe(asked.target))
    val area = asked.takeUnless { reading }
    val action = if (reading) step.copy(id = null) else step
    if (service.keyboardVisible() || !page.source.canAgentSwipe(area?.target)) throw Rethink(NO_GESTURE)
    val way = text(when (step.direction) {
        ScrollDirection.UP -> R.string.agent_swipe_up
        ScrollDirection.DOWN -> R.string.agent_swipe_down
        ScrollDirection.LEFT -> R.string.agent_swipe_left
        ScrollDirection.RIGHT -> R.string.agent_swipe_right
    })
    val label = if (area == null) way else text(R.string.agent_swipe_area, way, area.label)
    val origin = here()
    strip.reveal(area?.target)
    approve(action, label, if (reading) Decision.DIRECT else Decision.REVIEW)
    val sent = byFinger { running, complete ->
        service.agentSwipe(origin, page.source, step.direction, { strip.bounds }, running, complete, target = area?.target, reading = reading)
    }
    if (!sent) {
        if (!reading) throw Halt(R.string.agent_focus)
        hold()
        journal.unattempted(page, action)
        moved()
    }
    return outcome(page, Deed(label, tapped = true))
}

private suspend fun TaskRun.drag(step: AgentAction.Drag, page: AgentScreen): AgentScreen? {
    val from = page.item(step.from)?.target
    val to = page.item(step.to)?.target
    if (from == null || to == null || !page.source.canAgentDrag(from, to)) throw Rethink(NO_GESTURE)
    val label = text(R.string.step_drag, from.label, to.label)
    val origin = here()
    strip.reveal(from)
    approve(step, label, Decision.REVIEW)
    val sent = byFinger { running, complete ->
        service.agentDrag(origin, page.source, from, to, { strip.bounds }, running, complete)
    }
    if (!sent) throw Halt(R.string.agent_focus)
    return outcome(page, Deed(label, tapped = true))
}

private suspend fun TaskRun.byFinger(move: (running: () -> Boolean, complete: (Boolean) -> Unit) -> Unit): Boolean {
    phase = Phase.CHECKING
    pendingClick = true
    val sent = CompletableDeferred<Boolean>()
    val turn = ending
    move({ ending == turn && valid() }) { sent.complete(it) }
    return sent.await().also { pendingClick = false }
}

// ---- Home, Back and the other system buttons

internal suspend fun TaskRun.navigate(step: AgentAction.Navigate): AgentScreen? {
    needScreen()
    val origin = here()
    val key = step.key
    val home = key == SystemNavigation.HOME
    val back = key == SystemNavigation.BACK
    val hide = key == SystemNavigation.HIDE_KEYBOARD
    val panel = !home && !back && !hide
    // Going back can throw away text, so the phone looks for that even if the model can't see the screen.
    val before = screen?.source ?: if (back && !tree.handsOff(origin)) readHere { tree.agentSnapshot(origin, ::valid) } else null
    val keyboard = (back || hide) && service.keyboardVisible(onFailure = false)
    if (hide && !keyboard) throw Rethink("There is no keyboard to hide. Do not go back instead.", R.string.agent_unverified)
    // Words in a search box are quickly typed again. A message or a form is not.
    val onlySearch = service.opensFreely && before?.headerMask != null && !chatPackage(origin.packageName)
    val losesText = back && !keyboard && before?.editorSizes?.any { it > 0 } == true &&
        origin.packageName != followedInto && !onlySearch
    val asks = panel && (call != null || live) || back && before == null && !(service.opensFreely && origin == closedByTap) || losesText
    val label = text(key.label)
    approve(step, label, if (asks) Decision.REVIEW else Decision.DIRECT)

    var launcher: String? = null
    var baseline: ControlScreen? = null
    val same = readHere {
        if (home) launcher = service.homePackage()
        if (before != null) baseline = tree.agentSnapshot(origin, ::valid)
        tree.sessionSource() == origin && (before == null || before.stillMatches(baseline) ||
            // Nothing on the page is pressed, so it doesn't matter if an advert or a video on it moves.
            !asks && baseline?.let(before::canRefresh) == true)
    }
    if (!same) throw Halt(R.string.agent_focus)
    if ((back || hide) && keyboard != service.keyboardVisible(onFailure = !keyboard)) throw Halt(R.string.agent_focus)
    phase = Phase.CHECKING
    feed?.follow(null)
    if (!service.performGlobalAction(key.action)) throw Halt(R.string.agent_unverified)
    if (panel) done(text(R.string.agent_panel_handoff), DriftMood.PAUSED)

    // An app may block every read while it closes, so the whole wait has a limit.
    val now = withTimeoutOrNull(EFFECT_WITHIN) {
        changeWithin(90)
        arrival(origin, key, launcher, keyboard, baseline)
    } ?: throw Halt(R.string.agent_unverified)
    source = now
    if (!step.follow) done(text(if (home) R.string.agent_at_home else if (hide) R.string.agent_keyboard_hidden else R.string.agent_went_back))
    if (search?.verifiedOn(screen) == true) search = null
    launched = null
    navigatedInApp = false
    screen = null
    journal.observed(label, "navigation verified")
    // Back can lead to an app that has nothing to do with the goal. The model has to ask before it sees that.
    observing = !tree.handsOff(now) && (home || now.packageName == origin.packageName)
    service.watchContent(observing)
    return null
}

/** The window that a system button led to, once that is certain. */
private suspend fun TaskRun.arrival(
    origin: SelectionSource, key: SystemNavigation, launcher: String?, keyboard: Boolean, baseline: ControlScreen?
): SelectionSource {
    val home = key == SystemNavigation.HOME
    val hide = key == SystemNavigation.HIDE_KEYBOARD
    var last: SelectionSource? = null
    while (true) {
        val now = read(tree::sessionSource)
        holdBetweenWindows()
        if (hide && now != null && now != origin) throw Halt(R.string.agent_focus)
        if (now == null || now != last || home && now.packageName != launcher) {
            last = now
            delay(80)
            continue
        }
        if (tree.activeWindowId() != now.windowId) {
            last = null
            delay(80)
            continue
        }
        if (home || now != origin || keyboard && !service.keyboardVisible()) return now
        if (hide) {
            delay(80)
            continue
        }
        // Back can also change the page inside one and the same window.
        val after = read { tree.agentSnapshot(now, ::valid) }
        holdBetweenWindows()
        if (tree.activeWindowId() != now.windowId) {
            last = null
            continue
        }
        val changed = baseline != null && after != null && !after.requiresPerson() &&
            baseline.forAgent("").fingerprint() != after.forAgent("").fingerprint()
        if (changed) return now
        delay(95)
    }
}
