package app.wingfall

import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/* Opening apps, pages and searches, and waiting until they are really there. */

/** Until the first window of the app is there. */
private const val WINDOW_WITHIN = 12_000L
/** Some apps show a splash screen or an ad for many seconds before their first page. */
private const val PAGE_WITHIN = 25_000L
private const val STEADY_WITHIN = 4_500L
private const val RESULTS_WITHIN = 2_400L
private const val NOT_INSTALLED = "This phone has no app of that name. Do not open it or search in it again. For something public, " +
    "use search with GOOGLE and a query of words that follow each other in the goal. Otherwise ask the user which app they mean."

/** An app on its way to the front. */
private class Opening(val launch: AgentLaunch, val step: AgentAction.Launch) {
    val since = elapsedRealtime()
    var firstWindowAt: Long? = null
    var search = when (step) {
        is AgentAction.Search -> PendingSearch(launch.packageName, step.request.query, step.request, resultsOnly = step.resultsOnly)
        is AgentAction.AppSearch -> PendingSearch(launch.packageName, step.query,
            input = if (launch.nativeSearch) PendingSearch.Input.INTENT else PendingSearch.Input.MISSING,
            resultsOnly = step.resultsOnly)
        else -> null
    }
    private var closedWindow: Int? = null
    private var closedSince = 0L

    val sinceWindow get() = elapsedRealtime() - (firstWindowAt ?: since)
    val late get() = elapsedRealtime() - since >= if (firstWindowAt == null) WINDOW_WITHIN else PAGE_WITHIN

    /** A window that stays closed to Drift. A cold start also has one for a moment, before its first view exists. */
    fun staysClosed(window: ControlTree.LaunchWindow): Boolean {
        val id = window.inaccessible
        if (id != closedWindow) {
            closedWindow = id
            closedSince = elapsedRealtime()
        }
        val patience = if (window.waitingForRoot && firstWindowAt == null) STEADY_WITHIN else 1_000L
        return id != null && elapsedRealtime() - closedSince >= patience
    }

    fun summary() = when (step) {
        is AgentAction.Search -> "search ${step.request.site} for ${step.request.query}"
        is AgentAction.AppSearch -> if (launch.nativeSearch) "search ${launch.label} for ${step.query}"
            else "opened ${launch.label}, but nothing was searched yet, use the search controls of the app"
        else -> "open ${launch.label}"
    }
}

// ---- Choosing what to open

internal suspend fun TaskRun.launch(proposal: AgentAction.Launch): AgentScreen? {
    val step = proposal.withInstalledName(apps)
    checkNotOpen(step)
    if (step is AgentAction.Open && step.target != null && !goal.supplies(step.target)) {
        throw Rethink("The user did not name that target. Open just the app and go on from its screen.")
    }
    val searchDecision = (step as? AgentAction.Search)?.let(::judgeSearch)
    val origin = here()
    // Only a request that stands alone can be taken at its word.
    val firstWords = !observing && !live && call == null && previous == null && journal.turns == 1
    val handsOver = firstWords && (sharing || step is AgentAction.Settings)
    val launch = readHere {
        service.agentLaunch(goal, step, apps, searchDecision, handsOver, previous.userWords(goal), trusted = service.opensFreely)
    }
    if (scope is ScopedTask.Previews && launch?.packageName != WHATSAPP_PACKAGE) throw Halt(R.string.agent_missing)
    if (launch == null) {
        if (step is AgentAction.Search && step.browser) throw Halt(R.string.agent_browser_missing)
        throw Rethink(whyNot(step, origin), R.string.agent_missing)
    }
    if (sharing && !tree.handsOff(origin)) {
        if (!observing) service.watchContent(true)
        val unseen = screen == null && !launch.systemPage && !step.launchOnly
        if (unseen && (!quick || launch.decision == Decision.REVIEW || changedDestination)) {
            // The user is about to be asked, so the phone keeps an eye on the page behind the question.
            val page = readHere { tree.agentObservation(origin, running = ::valid)?.screen } ?: throw Halt(R.string.agent_private)
            if (page.requiresPerson()) throw Halt(R.string.agent_challenge)
            launchReview = page
        }
    }
    return openApp(step, launch)
}

/** Google and Samsung apps are often called "Google Maps", while Android lists them as "Maps". */
private fun AgentAction.Launch.withInstalledName(apps: List<LaunchableApp>): AgentAction.Launch = when (this) {
    is AgentAction.Open -> apps.makerApp(app)?.let { copy(app = it.label) } ?: this
    is AgentAction.AppSearch -> apps.makerApp(app)?.let { copy(app = it.label) } ?: this
    else -> this
}

private fun TaskRun.checkNotOpen(step: AgentAction.Launch) {
    val sought = search ?: return
    val name = when (step) {
        is AgentAction.Open -> step.app
        is AgentAction.AppSearch -> step.app
        else -> return
    }
    // A long task searches the same app for the next thing once it has seen the first results.
    if (step is AgentAction.AppSearch && wasSeen(sought) && !step.query.equals(sought.query, true)) return
    if (observing && apps.uniqueApp(name)?.packageName == source?.packageName) {
        throw Rethink("That app is already open, so do not open it again. Tap Clear or the search box if an earlier search is " +
            "still in it, then type the new one with submit. If there is no search field, ask for help.")
    }
}

private fun TaskRun.judgeSearch(step: AgentAction.Search): Decision {
    val sought = search
    val inApp = sought != null && sought.web == null || previous != null && inAppFollowUp(goal)
    if (inApp && SearchSite.entries.none { goal.supplies(it.label) }) {
        throw Rethink("Stay in this app. Look at its controls, or ask the user which item they mean.")
    }
    if (step.browser && step.request != sought?.web) {
        throw Rethink("The browser is only for repeating a public search that failed. Go on in this app, and wait or scroll " +
            "if its page is still loading.", R.string.agent_manual)
    }
    val goingOn = launched != null || sought != null || navigatedInApp
    val decision = step.request.agentDecision(goal, goingOn, previous?.goal, trusted = service.opensFreely, found = found)
    if (decision == Decision.MANUAL) {
        throw Rethink("That was not searched. Take the query word for word from the goal, and the site that it names.", R.string.agent_manual)
    }
    return decision
}

private fun TaskRun.whyNot(step: AgentAction.Launch, origin: SelectionSource): String = when (step) {
    is AgentAction.Search -> "No app that Drift can trust opens that search."
    is AgentAction.Settings -> "This phone does not have that settings page."
    is AgentAction.DefaultApp -> "The phone has no single default app for that. Name an app, or ask for the available apps."
    is AgentAction.AppSearch -> if (apps.uniqueApp(step.app) == null) NOT_INSTALLED
        else "Search an app that the goal names, and only with words of the goal. Or open the app and use its own search."
    is AgentAction.Open -> {
        val hint = when {
            observing -> " If the user meant something on this screen, use its row."
            sharing && !tree.handsOff(origin) -> " Inspect the screen only if the user meant something in the app that is open."
            else -> ""
        }
        val reason = if (apps.uniqueApp(step.app) == null) NOT_INSTALLED
            else "More than one app could be meant. If the user asked for an app, ask which one."
        reason + hint
    }
}

// ---- Opening it

private suspend fun TaskRun.openApp(step: AgentAction.Launch, launch: AgentLaunch): AgentScreen? {
    val browser = step is AgentAction.Search && step.browser
    val label = when {
        step is AgentAction.Search -> text(if (browser) R.string.agent_browser_retry else R.string.agent_search, launch.label, step.request.query)
        step is AgentAction.AppSearch && launch.nativeSearch -> text(R.string.agent_search, launch.label, step.query)
        else -> text(R.string.agent_open, launch.label)
    }
    val decision = if (changedDestination && launch.decision == Decision.DIRECT) Decision.REVIEW else launch.decision
    approve(step, label, decision, onlyThisScreen = browser)

    val intent = readHere { launch.checkedIntent(service) }
    if (intent == null) {
        // Something was installed, removed or made the default meanwhile. The approval was for what was there before.
        apps = emptyList()
        namedApps = emptyList()
        availableApps = emptyList()
        changedDestination = true
        throw Rethink("${launch.label} could not be opened directly, so do not try that again. Go home and tap its icon, " +
            "or look for it in All Apps.", R.string.agent_missing)
    }
    if (!journal.begin(screen, step)) throw Rethink("You opened this app before. Try another step.")
    changedDestination = false
    onResults = false
    followedInto = null
    phase = TaskRun.Phase.CHECKING
    feed?.follow(null)
    val opening = Opening(launch, step)
    try {
        service.startActivity(intent)
    } catch (_: RuntimeException) {
        throw Halt(R.string.agent_missing)
    }
    if (launch.systemPage) {
        source = null
        done(text(R.string.agent_system_handoff, launch.label), DriftMood.PAUSED)
    }
    if (sharing && step is AgentAction.Search) strip.update(DriftMood.THINKING, heading, text(R.string.agent_wait))
    return settleInto(opening, awaitPage(opening))
}

/** Waits for the app's window, and then for a page in it that holds still. */
private suspend fun TaskRun.awaitPage(opening: Opening): AgentScreen? {
    val handsOver = !sharing || opening.step.launchOnly
    var window: SelectionSource? = null
    var last: ControlScreen? = null
    changeWithin(100)
    while (true) {
        holdBetweenWindows()
        if (opening.late) throw Halt(R.string.agent_unverified)
        val shown = read(tree::launchWindow)
        holdBetweenWindows()
        if (opening.staysClosed(shown)) done(text(R.string.agent_protected_handoff), DriftMood.PAUSED)
        val now = shown.destination
        val wanted = now?.packageName == opening.launch.packageName
        if (now == null || !wanted && now == source && opening.firstWindowAt == null) {
            window = null
            last = null
            changeWithin(100)
            continue
        }
        if (!wanted) throw Halt(R.string.agent_handoff)
        if (opening.firstWindowAt == null) opening.firstWindowAt = elapsedRealtime()
        if (now != window) {
            // A splash screen can be another window of the same app, so a new window has to prove itself.
            window = now
            last = null
            val animation = service.resources.getInteger(android.R.integer.config_mediumAnimTime).toLong()
            delay(if (handsOver) animation else 65)
            continue
        }
        if (handsOver) {
            source = now
            if (sharing) done(text(R.string.agent_evidence, opening.launch.label))
            done(text(R.string.agent_opened, opening.launch.label), DriftMood.PAUSED, opened = true)
        }
        var busy = false
        val page = read {
            val name = opening.launch.app?.label ?: service.appLabel(now.packageName)
            tree.agentObservation(now, { busy = true }, ::valid)?.screen?.forAgent(name)
        }
        holdBetweenWindows()
        if (tree.activeWindowId() != now.windowId) {
            window = null
            last = null
            continue
        }
        if (page == null) {
            val patience = if (busy) BUSY_SCREEN else if (opening.sent == null) CLOSED_SCREEN else RESULTS_WITHIN
            if (opening.sinceWindow >= patience) {
                if (!leavesOut(now)) throw Halt(R.string.agent_private)
                source = now
                return null
            }
            last = null
            changeWithin(160)
            continue
        }
        if (page.source.requiresPerson()) throw Halt(R.string.agent_challenge)
        when (val wait = notYet(opening, page, last)) {
            null -> return page.also { source = now }
            else -> {
                last = if (wait.slidingIn) null else page.source
                if (wait.forChange) changeWithin(wait.time) else delay(wait.time)
            }
        }
    }
}

/** A search that Android has passed on to the app. */
private val Opening.sent get() = search?.takeUnless { it.input == PendingSearch.Input.MISSING }

private class NotYet(val time: Long, val forChange: Boolean = false, val slidingIn: Boolean = false)

/** Why [page] is not the page to work with yet, or null if it is. */
private fun TaskRun.notYet(opening: Opening, page: AgentScreen, last: ControlScreen?): NotYet? {
    val elapsed = opening.sinceWindow
    if (elapsed < 750 && slidingIn(page)) return NotYet(65, slidingIn = true)
    val sent = opening.sent
    if (sent != null && elapsed < RESULTS_WITHIN) {
        opening.search = sent.observe(page)
        if (!sent.verifiedOn(page)) return NotYet(240, forChange = true)
        if (sent.resultsOnly) return null
    }
    // A splash screen can hold still for seconds without a single control.
    if (opening.search?.input == PendingSearch.Input.MISSING && page.awaitingSearchControls(elapsed)) return NotYet(145)
    val patience = if (sent == null) STEADY_WITHIN else RESULTS_WITHIN
    if (elapsed < patience && page.source != last) return NotYet(if (sent == null) 85 else 140)
    val tab = (opening.step as? AgentAction.Open)?.target
    if (sent == null && elapsed < 750 && page.hasLoadingTabs(tab)) return NotYet(120, forChange = true)
    return null
}

/** Android can report the whole window where it was in the middle of its opening animation. */
private fun TaskRun.slidingIn(page: AgentScreen): Boolean {
    val display = manager.maximumWindowMetrics.bounds
    return page.items.any { row ->
        with(row.target) { actionable && !display.contains(left, top, right, bottom) }
    }
}

private suspend fun TaskRun.settleInto(opening: Opening, page: AgentScreen?): AgentScreen? {
    val launch = opening.launch
    val step = opening.step
    launched = launch.app
    navigatedInApp = false
    // An earlier search is over once its results were seen.
    search = opening.search ?: search?.takeUnless { it.verifiedOn(screen) || wasSeen(it) }
    startWatching()
    journal.observed(opening.summary(), "opened ${launch.label}")
    settleUntil = elapsedRealtime() + PAGE_SETTLES
    settles = 0
    task.reached(launch.label)
    if (scope !is ScopedTask.Previews) screen = page
    phase = TaskRun.Phase.OBSERVING
    if (page == null || step !is AgentAction.Open || step.target == null || !quick) return page

    val next = page.namedTarget(goal, step.target, step.pointOnly) ?: return page
    countTurn()
    feed?.follow(source?.windowId)
    val already = next is AgentAction.Tap && page.item(next.id)?.target?.selected == true
    if (already) finishWithProof(step.target, selectedIn = page)
    return touch(next, page, fromLaunch = true)
}

// ---- Showing where an app is

/** Goes to the home screen and points at the icon. The model sees none of what is there. */
internal suspend fun TaskRun.showIcon(step: AgentAction.LocateApp): Nothing {
    val app = apps.uniqueApp(step.app) ?: throw Rethink("No single app goes by that name.", R.string.agent_missing)
    val origin = here()
    service.watchContent(true)
    val asked = call == null && goal.supplies(app.label)
    approve(step, text(R.string.agent_locate, app.label), if (asked) Decision.DIRECT else Decision.REVIEW)
    val launcher = readHere {
        val home = service.homePackage()?.takeIf { controlApp(it, service.packageName) }
        home?.takeIf { service.agentDirectory().entries().uniqueApp(app.label) == app && tree.sessionSource() == origin }
    } ?: throw Halt(R.string.agent_focus)
    feed?.follow(null)
    screen = null
    observing = false
    phase = TaskRun.Phase.CHECKING
    val names = apps.mapTo(mutableSetOf()) { it.label }
    if (!service.performGlobalAction(SystemNavigation.HOME.action)) throw Halt(R.string.agent_unverified)
    val until = elapsedRealtime() + WINDOW_WITHIN
    fun missing(): Nothing = done(text(R.string.agent_icon_missing, app.label), DriftMood.PAUSED)

    delay(90)
    val home = steadyLauncher(launcher, until, expected = null) ?: missing()
    phase = TaskRun.Phase.CHECKING
    if (!service.performGlobalAction(SystemNavigation.ALL_APPS.action)) missing()
    delay(service.resources.getInteger(android.R.integer.config_mediumAnimTime).toLong())
    var drawer = steadyLauncher(launcher, until, expected = null) ?: missing()
    val window = here()
    // Over another app some launchers open a taskbar instead of the drawer.
    if (drawer == home) missing()

    val pages = mutableSetOf<List<String>>()
    while (true) {
        val icon = drawer.launcherIcon(app.label, names)
        if (icon != null && service.area.contains(icon.left, icon.top, icon.right, icon.bottom)) pointAt(icon, app, launcher, names)
        val buttons = drawer.targets.filter { it.clickable }
        if (icon == null && buttons.any { it.label.equals(app.label, true) }) missing()
        val list = drawer.launcherList(names) ?: missing()
        if (pages.size >= 12 || !pages.add(buttons.map { it.label })) missing()
        val page = drawer
        val sent = readHere {
            tree.agentPerform(window, list, ControlStep.Scroll(ScrollDirection.DOWN), page, running = ::valid)
        }
        if (sent != AgentDispatch.Sent) missing()
        delay(180)
        drawer = steadyLauncher(launcher, until, expected = window) ?: missing()
        if (drawer == home) missing()
    }
}

/** The launcher, once two looks in a row agree. Null if that takes until [until]. */
private suspend fun TaskRun.steadyLauncher(launcher: String, until: Long, expected: SelectionSource?): ControlScreen? {
    var last: ControlScreen? = null
    var window = expected
    while (true) {
        holdBetweenWindows()
        if (elapsedRealtime() >= until) return null
        val (now, view) = read {
            val front = tree.sessionSource()
            front to front?.takeIf { it.packageName == launcher }?.let { tree.agentSnapshot(it, ::valid) }
        }
        holdBetweenWindows()
        if (now?.packageName != launcher) {
            if (window != null || now != null && now != source) throw Halt(R.string.agent_focus)
            changeWithin(110)
            continue
        }
        if (window != null && now != window) throw Halt(R.string.agent_focus)
        window = now
        source = now
        phase = TaskRun.Phase.ACTING
        hold()
        if (view != null && view == last) {
            if (view.requiresPerson() || view.editorSizes.any { it > 0 }) throw Halt(R.string.agent_challenge)
            return view
        }
        last = view
        delay(90)
    }
}

private suspend fun TaskRun.pointAt(icon: ControlTarget, app: LaunchableApp, launcher: String, names: Set<String>): Nothing {
    if (service.keyboardVisible()) done(text(R.string.agent_icon_missing, app.label), DriftMood.PAUSED)
    strip.reveal(icon)
    service.cursor.showIcon(icon)
    hold()
    val window = here()
    val same = readHere {
        service.homePackage() == launcher && service.agentDirectory().entries().uniqueApp(app.label) == app &&
            tree.agentSnapshot(window, ::valid)?.launcherIcon(app.label, names) == icon
    }
    if (!same || service.keyboardVisible()) throw Halt(R.string.agent_focus)
    done(text(R.string.agent_point, app.label), keepCursor = true)
}
