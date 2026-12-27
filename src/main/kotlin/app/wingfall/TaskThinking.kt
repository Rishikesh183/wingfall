package app.wingfall

import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/* How a task starts, looks at the screen, and asks the model what to do next. */

/** How long a screen may stay too busy to be read, as shopping apps are right after they start. */
internal const val BUSY_SCREEN = 12_000L
/** A screen that can't be read for this long is private. */
internal const val CLOSED_SCREEN = 1_200L
private const val FULL_PAGE = 10
private const val RESULTS_LOAD = 2_000L
private const val MOST_UNSETTLED_LOOKS = 4

// ---- The first step

/** Does what the phone can do by itself. Returns the screen if it was read already, for the first turn. */
internal suspend fun TaskRun.begin(): AgentScreen? {
    val current = here()
    recallTask(current)
    phase = TaskRun.Phase.OBSERVING
    if (deviceQuestions(goal).isNotEmpty()) {
        val fact = readHere { deviceAnswer(service, goal) } ?: throw Halt(R.string.agent_unverified)
        reply(AgentAction.Answer(fact))
    }
    if (scope != null) {
        previous = null
        if (scope is ScopedTask.Previews) {
            if (!sharing) throw Halt(R.string.agent_needs_screen)
            if (current.packageName == WHATSAPP_PACKAGE) startWatching()
        }
        return null
    }
    if (quick && call == null && !live && localShortcuts) shortcut(current)?.let { return it.run() }
    if (tree.handsOff(current)) return null
    if (sharing && call == null && previous != null && inAppFollowUp(goal)) {
        startWatching()
        loadApps()
        return null
    }
    if (!live && (call == null || !sharing)) return null
    // A conversation is about what is on screen, so the model gets to see it from the start.
    service.watchContent(true)
    if (prepared != null) return null
    val page = readHere { tree.agentObservation(current, running = ::valid)?.screen }
    if (page == null || page.requiresPerson()) return null
    observing = true
    return page.forAgent(appName(current.packageName))
}

private class Shortcut(val run: suspend () -> AgentScreen?)

/** Goals that are clear enough to take the first step without a model. */
private fun TaskRun.shortcut(current: SelectionSource): Shortcut? {
    val readable = sharing && !tree.handsOff(current)

    fun searchHere(query: String): AgentScreen? {
        search = PendingSearch(current.packageName, query, input = PendingSearch.Input.MISSING, resultsOnly = true)
        startWatching()
        return null
    }

    val asked = if (readable) currentAppQuery(goal) else null
    if (asked != null) return Shortcut {
        forgetPrepared()
        searchHere(asked)
    }
    return when (val step = quickGoal(goal)) {
        is AgentAction.AppSearch -> if (!sharing) null else Shortcut {
            loadApps()
            val app = apps.uniqueApp(step.app)
            when {
                app == null -> suggestApp(step, step.app)
                app.packageName == current.packageName && readable -> searchHere(step.query)
                else -> ownStep(step)
            }
        }
        is AgentAction.Open -> Shortcut {
            loadApps()
            val known = apps.uniqueApp(step.app) != null || service.isSettingsName(step.app)
            if (known && (step.launchOnly || sharing)) ownStep(step) else suggestApp(step, step.app)
        }
        AgentAction.Inspect -> if (!readable) null else Shortcut {
            startWatching()
            null
        }
        is AgentAction.Navigate -> if (sharing) Shortcut { ownStep(step) } else null
        is AgentAction.Search -> Shortcut { ownStep(step) }
        else -> null
    }
}

/** Looks up the installed apps, on the phone only, once something needs them. */
internal suspend fun TaskRun.loadApps() {
    if (apps.isNotEmpty()) return
    apps = readHere { service.agentDirectory().entries() }
    if (sharing) namedApps = apps.namedApps(service, goal)
}

/** "Did you mean …?" for a name that is close to one or more apps. Without such an app the model decides. */
private fun TaskRun.suggestApp(step: AgentAction, name: String): AgentScreen? {
    val close = appSuggestions(name, apps.map { it.label })
    val question = when (close.size) {
        0 -> return null
        1 -> text(R.string.task_mean, close.single())
        else -> text(R.string.task_choose, close.joinToString(", "))
    }
    ask(question) { reply -> confirmedAppGoal(step, close, reply) }
}

/** A step that the phone chose itself. It counts as a turn like any other. */
internal suspend fun TaskRun.ownStep(step: AgentAction): AgentScreen? {
    hold()
    countTurn()
    return consider(step)
}

internal fun TaskRun.countTurn() {
    if (!journal.nextTurn()) throw Halt(R.string.agent_limit)
}

// ---- One turn

/** Looks, thinks and acts. [seen] is the screen if the last step left a fresh look at it. */
internal suspend fun TaskRun.turn(seen: AgentScreen?): AgentScreen? {
    hold()
    if (seen != null) return meet(seen)
    phase = TaskRun.Phase.OBSERVING
    val page = if (observing) look() else null
    return if (page != null) meet(page) else think(null)
}

/** The screen as it is now, or null if it can't be read and the task goes on without it. */
private suspend fun TaskRun.look(): AgentScreen? {
    val current = here()
    val since = elapsedRealtime()
    while (true) {
        var busy = false
        val page = readHere {
            tree.agentObservation(current, { busy = true }, ::valid)?.screen?.forAgent(appName(current.packageName))
        }
        if (page != null) {
            if (page.source.requiresPerson()) throw Halt(R.string.agent_challenge)
            return page
        }
        if (elapsedRealtime() - since >= if (busy) BUSY_SCREEN else CLOSED_SCREEN) {
            if (leavesOut(current)) return null
            throw Halt(R.string.agent_private)
        }
        changeWithin(160)
        hold()
    }
}

private suspend fun TaskRun.meet(page: AgentScreen, mayWaitForPicture: Boolean = true): AgentScreen? {
    if (scope is ScopedTask.Previews) {
        val rows = page.source.previewRows(scope) ?: throw Halt(R.string.agent_private)
        // Asking again must not show the model a second batch of messages.
        if (screen?.sameRows(rows) == false) throw Halt(R.string.agent_focus)
        screen = rows
        return think(null)
    }
    screen = page
    if (page.listEnds()) unreadLists -= page.source.packageName
    noticeResults(page)
    if (quick && call == null && localShortcuts && (journal.turns == 0 || directControl)) {
        val control = page.quickControl(goal)
        if (control != null) {
            directControl = true
            return ownStep(control)
        }
        if (directControl) throw Halt(R.string.agent_focus)
    }
    if (search?.resultsOnly == true && search?.verifiedOn(page) == true) confirmResults(page)
    if (quick && call == null && journal.feedback == null) {
        if (awaitsSearchBox(page)) {
            delay(180)
            return null
        }
        nextSearchStep(page)?.let { return ownStep(it) }
    }
    return if (vision) lookAtPicture(page, mayWaitForPicture) else think(null)
}

/**
 * Remembers that the results of a search were seen. Cards for the weather or an app often don't
 * repeat what was searched for, so a full page a moment after Drift sent the search counts as well.
 */
private fun TaskRun.noticeResults(page: AgentScreen) {
    val sought = search ?: return
    val shown = sought.verifiedOn(page)
    if (shown) onResults = true
    val loaded = service.opensFreely && sought.input != PendingSearch.Input.MISSING &&
        page.source.packageName == sought.packageName && page.items.size >= FULL_PAGE &&
        elapsedRealtime() > settleUntil - PAGE_SETTLES + RESULTS_LOAD
    if (shown || loaded) seenSearch = sought.packageName to sought.query
}

/** The search page was opened, but its text field has not appeared yet. */
private fun TaskRun.awaitsSearchBox(page: AgentScreen): Boolean {
    val sought = search ?: return false
    return sought.openedSearch && sought.input == PendingSearch.Input.MISSING &&
        page.source.targets.none { it.editor } && elapsedRealtime() < editorDeadline
}

private fun TaskRun.nextSearchStep(page: AgentScreen): AgentAction? {
    val sought = search ?: return null
    val step = page.searchStep(goal, sought, trusted = service.opensFreely)
    if (BuildConfig.DEBUG) {
        val fields = page.source.targets.filter { it.editor }
        val controls = page.source.targets.filter { it.isSearchControl() }
        traceStep("search rows=${page.items.size} fields=${fields.size} fillable=${fields.count { it.editable }} " +
            "controls=${controls.size} pressable=${controls.count { it.clickable }} " +
            "opened=${sought.openedSearch} step=${step?.javaClass?.simpleName}")
    }
    if (step == null || journal.repeated(page, step)) return null
    if (step is AgentAction.Type) search = sought.copy(openedSearch = true)
    return step
}

/** A search that was all the user wanted ends when its results are there. */
private suspend fun TaskRun.confirmResults(page: AgentScreen): Nothing {
    val origin = here()
    val query = search?.query.orEmpty()
    phase = TaskRun.Phase.CHECKING
    val now = readHere { tree.agentSnapshot(origin, ::valid) }
    if (now == null || !page.source.canRefresh(now) && !page.source.keepsText(now)) throw Halt(R.string.agent_focus)
    if (search?.verifiedOn(now.forAgent(page.app)) != true) {
        throw Rethink("The search is not the same any more. Check the results that are shown now.", R.string.agent_unverified)
    }
    done(text(R.string.agent_results, query))
}

// ---- Pictures

private sealed interface Shot {
    /** Android allows only so many pictures a second. */
    data object TooSoon : Shot
    class Taken(val image: String?) : Shot
}

private suspend fun TaskRun.takePicture(mask: HeaderMask?, mayWait: Boolean): Shot {
    val shot = CompletableDeferred<Shot>()
    service.agentImage(here(), if (mayWait) ({ shot.complete(Shot.TooSoon) }) else null, mask) { shot.complete(Shot.Taken(it)) }
    return shot.await()
}

/**
 * The page was still loading while its picture was taken, so a search box may have appeared. The picture is
 * dropped and nothing was pressed, so the page is looked at afresh, but not forever.
 */
private suspend fun TaskRun.lookAgain(): AgentScreen? {
    if (!open || call != null || ++unsettledLooks > MOST_UNSETTLED_LOOKS) throw Halt(R.string.agent_focus)
    traceStep("page still loading, look again=$unsettledLooks")
    screen = null
    delay(400)
    hold()
    return null
}

/** Adds a picture to the turn, if the screen is safe to show and still the same after it was taken. */
private suspend fun TaskRun.lookAtPicture(page: AgentScreen, retry: Boolean): AgentScreen? {
    val mask = page.searchMask(search, goal)
    if (mask == null) {
        if (!page.source.visionSafe) return think(null)
        feed?.imageFor(page)?.let { return think(it) }
    } else traceStep("vision masked search header")
    feed?.follow(null)
    val origin = here()
    val shot = takePicture(mask, mayWait = retry)
    if (shot is Shot.TooSoon) {
        delay(550)
        hold()
        val now = readHere { tree.agentObservation(origin, running = ::valid)?.screen }
        if (now == null || !page.source.canRefresh(now)) return lookAgain()
        return meet(now.forAgent(page.app), mayWaitForPicture = false)
    }
    hold()
    val image = (shot as Shot.Taken).image ?: return think(null)
    val second = readHere { tree.agentObservation(origin, running = ::valid) } ?: throw Halt(R.string.agent_private)
    val now = second.screen
    if (now.requiresPerson()) throw Halt(R.string.agent_challenge)
    if (!page.source.canRefresh(now)) return lookAgain()
    val sameHeader = mask != null && now.headerMask == mask && page.source.stillMatches(now)
    if (!second.retried && (sameHeader || page.canShareImage(now))) return think(image)
    screen = now.forAgent(page.app)
    return think(null)
}

// ---- Asking the model

/** Results of the user's own search, in case the goal goes on to ask for more about one of them. */
private fun TaskRun.rememberNames() {
    val page = screen ?: return
    val sought = search?.takeIf { it.packageName == page.source.packageName } ?: return
    if (open && !service.keepsPrivateThings(sought.packageName)) found.remember(goal, sought.query, page.items.map { it.label })
}

private suspend fun TaskRun.think(image: String?): AgentScreen? {
    hold()
    countTurn()
    phase = TaskRun.Phase.PLANNING
    plannedWithImage = image != null
    traceStep("observe rows=${screen?.items?.size ?: 0} safe=${screen?.source?.visionSafe} image=$plannedWithImage " +
        "history=${journal.history.size}")
    // Without a view of the screen the live channel must not get one either.
    feed?.follow(if (observing && screen != null) source?.takeUnless(tree::handsOff)?.windowId else null)
    screen?.let { journal.rememberSelection(it, goal, namedApps) }
    rememberNames()
    strip.update(DriftMood.THINKING, heading, text(if (plannedWithImage) R.string.agent_seeing else R.string.agent_thinking),
        pauseButton, clicked = ::pause)

    val sketch = Sketch(this)
    unsettledLooks = 0
    val result = send(turnFor(image), sketch)
    val changed = result.action != null && (result.action !is AgentAction.Draw || result.action.canvas != null)
    if (sketch.started && changed) {
        throw Rethink("The drawing had started and then became something else. Return only the drawing.", R.string.agent_format)
    }
    val action = result.action ?: return noStep(result, painted = sketch.started)
    if (result.note != null && open) remember(result.note)
    return consider(action.unfinished(collected = open && notes.all.isNotEmpty()))
}

private fun TaskRun.turnFor(image: String?): AgentTurn {
    val page = screen
    return AgentTurn(goal, page, journal.history, namedApps, journal.feedback, image,
        checkNumber = output != null && page?.source?.targets?.contains(output) == true,
        progressed = journal.progressed, previous = previous, availableApps = availableApps,
        keyboard = page != null && service.keyboardVisible(onFailure = false),
        delegated = call != null, scope = scope,
        progress = if (open && page != null) task.snapshot(page, journal.unavailable(page)) else null,
        notes = if (open) (previous?.facts.orEmpty() + notes.all).distinct() else emptyList())
}

/** A drawing can appear line by line while the model is still working on it. */
private class Sketch(private val run: TaskRun) {
    var started = false
        private set
    /** Only for paper of our own. Everything else waits until the whole reply was checked. */
    private val allowed = run.quick && run.screen == null && run.open

    fun stream(request: PlannerClient): InkStream? = if (!allowed) null else InkStream { strokes ->
        run.service.mainExecutor.execute { if (run.active && run.client === request) paint(strokes) }
    }

    private fun paint(strokes: List<InkStroke>) = with(run) {
        if (!focused()) return@with halt(R.string.agent_focus)
        if (!started) {
            started = true
            strip.reveal()
            strip.update(DriftMood.WORKING, heading, text(R.string.agent_painting), pauseButton, clicked = ::pause)
        }
        val bar = strip.bounds
        if (!strokes.all { ink.append(it, bar) }) halt(R.string.agent_canvas_missing)
    }
}

private suspend fun TaskRun.send(turn: AgentTurn, sketch: Sketch): PlannerResult {
    val request = model.newRequest()
    client = request
    val early = prepared
    val connection = channel
    val expected = source
    val stream = sketch.stream(request)
    fun wanted() = client === request && valid()
    val result = service.requests.result {
        if (!wanted() || tree.sessionSource() != expected || !wanted()) PlannerResult(error = PlannerError.CANCELLED)
        else {
            val ready = if (connection != null || service.earlyPlanning) early?.take(turn) else null
            ready ?: connection?.next(turn, stream?.let { it::feed }) ?: request.next(turn, stream?.let { it::feed })
        }
    }.getOrThrow()
    prepared = null
    client = null
    hold()
    return result
}

/** The model did not answer with a step. A bad connection gets another try, if it wasn't in the middle of a drawing. */
private suspend fun TaskRun.noStep(result: PlannerResult, painted: Boolean): AgentScreen? {
    val wait = if (channel != null || painted || call != null) null
        else journal.transportDelay(result.error, result.retryAfterMs, elapsedRealtime())
    if (wait != null) {
        traceStep("retry transport=${result.error} delayMs=$wait")
        strip.update(DriftMood.THINKING, heading, text(R.string.agent_retry), pauseButton, clicked = ::pause)
        delay(wait)
        return null
    }
    if (result.error == PlannerError.INVALID_REPLY) {
        throw Rethink("Return a single JSON object with one supported step. An answer is one short, plain sentence without private values.",
            R.string.agent_format)
    }
    throw Halt(result.problem() ?: R.string.agent_format)
}

private fun TaskRun.remember(note: String) {
    notes.add(note)
    screen?.takeIf { it.unreadList() }?.let { unreadLists += it.source.packageName }
    traceStep("noted count=${notes.all.size}")
    // A fact from the page of a search shows that its results were seen, whatever they look like.
    val sought = search ?: return
    if (sought.input != PendingSearch.Input.MISSING && sought.packageName == source?.packageName) {
        seenSearch = sought.packageName to sought.query
    }
}
