package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction as Action
import android.view.accessibility.AccessibilityWindowInfo as Window

/** Lends out the open windows. Before Android 13 they have to be given back by hand. */
internal inline fun <T> AccessibilityService.withWindows(read: (List<Window>) -> T): T {
    val open = windows
    try {
        return read(open)
    } finally {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 33) for (window in open) window.recycle()
    }
}

/** What became of an action. After [Changed] it was not carried out, and [Changed.screen] is what is there now. */
internal sealed interface AgentDispatch {
    data object Sent : AgentDispatch
    data object Rejected : AgentDispatch
    /** The screen moved while it was being read, before anything was tried. */
    data object Unsettled : AgentDispatch
    data class Changed(val screen: ControlScreen) : AgentDispatch
}

/** A screen, and whether it took a second look to read it. */
internal data class AgentObservation(val screen: ControlScreen, val retried: Boolean)

/** The screen moved while it was being read. */
internal class StaleRead : RuntimeException()

/**
 * Reads the app in front and acts on it. Every action starts with a complete new read, and only
 * goes ahead if that still shows what was decided on. Anything unexpected ends in null or false.
 */
internal class ControlTree(private val service: AccessibilityService) {
    private val keyguard = service.getSystemService(KeyguardManager::class.java)
    private val power = service.getSystemService(PowerManager::class.java)
    private val settingsApp by lazy {
        val found = service.packageManager.resolveActivity(Intent(Settings.ACTION_SETTINGS),
            PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY)
        found?.activityInfo?.packageName?.takeIf { it != "android" }
    }

    // --- which app is in front

    /** Apps that can be opened and left again, but are never read or used: Android's settings and payment apps. */
    private fun handsOff(pkg: String) = pkg == settingsApp || moneyApp(pkg)

    fun handsOff(source: SelectionSource) = handsOff(source.packageName)

    /** The one app window the user is looking at, while the phone is on and unlocked. */
    internal fun <T> active(read: (Window) -> T): T? {
        val usable = power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
        if (!usable) return null
        return service.withWindows { windows ->
            val inFront = windows.filter {
                (it.isActive || it.isFocused) && it.displayId == Display.DEFAULT_DISPLAY &&
                    it.type != Window.TYPE_INPUT_METHOD && it.type != Window.TYPE_ACCESSIBILITY_OVERLAY
            }.singleOrNull()
            inFront?.takeIf { it.type == Window.TYPE_APPLICATION && !it.isInPictureInPictureMode }?.let(read)
        }
    }

    fun activeWindowId(): Int? = try {
        active { it.id }
    } catch (_: RuntimeException) {
        null
    }

    private fun inFront(
        allowHandsOff: Boolean, allowSelf: Boolean = false, refused: (window: Int, unreadable: Boolean) -> Unit = { _, _ -> }
    ): SelectionSource? = try {
        active { window ->
            val root = window.root
            val pkg = root?.packageName?.toString()
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) root?.recycle()
            val allowed = when {
                pkg == null -> false
                handsOff(pkg) -> allowHandsOff
                pkg == service.packageName -> allowSelf
                else -> controlApp(pkg, service.packageName)
            }
            if (allowed) SelectionSource(window.id, pkg.orEmpty()) else {
                refused(window.id, root == null)
                null
            }
        }
    } catch (_: RuntimeException) {
        null
    }

    /** The app in front, if it may be read and used. */
    fun selectionSource() = inFront(allowHandsOff = false)

    /** The app in front, if a task may start there. */
    fun sessionSource() = inFront(allowHandsOff = true)

    /** The app under the floating panel, which may be Wingfall itself when it was opened from there. */
    fun panelSource() = inFront(allowHandsOff = true, allowSelf = true)

    /** What a launch led to: an app, or a window that can't be read (yet). */
    data class LaunchWindow(val destination: SelectionSource?, val inaccessible: Int?, val waitingForRoot: Boolean)

    fun launchWindow(): LaunchWindow {
        var closed: Int? = null
        var loading = false
        val app = inFront(allowHandsOff = true) { window, unreadable ->
            closed = window
            loading = unreadable
        }
        return LaunchWindow(app, closed, loading)
    }

    // --- reading

    /**
     * Reads the whole window and hands it to [use], along with the native nodes behind it. Null if
     * the window is not [expected], changes meanwhile, or holds anything that must not be read.
     */
    private fun <T> inspect(
        expected: SelectionSource? = null, selection: SelectionProbe? = null, agent: Boolean = false,
        running: () -> Boolean = { true }, moved: () -> Unit = {}, use: (ControlScreen, ControlScan) -> T
    ): T? {
        val nodes = ArrayList<Node>()
        try {
            if (!running()) return null
            val fresh = Build.VERSION.SDK_INT >= 33 && service.clearCache()
            val scan = active { window ->
                val wanted = running() && (expected == null || expected.windowId == window.id)
                val root = (if (wanted) window.root else null) ?: return@active null
                nodes += root
                val pkg = root.packageName?.toString().orEmpty()
                val allowed = !handsOff(pkg) && controlApp(pkg, service.packageName) &&
                    (expected == null || expected.packageName == pkg)
                if (!allowed) return@active null
                val area = Rect().also(window::getBoundsInScreen)
                ControlScan(pkg, window.id, nodes, fresh, selection, running, agent, service) { isLauncher(pkg) }.also {
                    it.windowBounds = area
                    it.visit(root, "0", area, true)
                }
            } ?: return null
            val screen = scan.screen()
            // What follows must come from the app and not from the cache this read has filled.
            if (Build.VERSION.SDK_INT >= 33) service.clearCache()
            if (!running()) return null
            val sameWindow = if (expected != null) selectionSource() == expected else active { it.id } == screen.windowId
            return if (sameWindow && running()) use(screen, scan) else null
        } catch (_: StaleRead) {
            moved()
            return null
        } catch (_: RuntimeException) {
            // Windows can vanish at any moment, and private contents are reported this way too.
            return null
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) for (node in nodes) node.recycle()
        }
    }

    private fun isLauncher(pkg: String): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return home.resolveActivity(service.packageManager)?.packageName == pkg
    }

    fun snapshot(): ControlScreen? = inspect { screen, _ -> screen }

    /** The screen, if the field Drift filled in still says the same. */
    fun snapshot(entry: VerifiedEntry?): ControlScreen? =
        inspect { screen, scan -> if (entry == null || scan.matches(entry.target, entry.text)) screen else null }

    /** Our own window appearing can disturb the first read, so this tries twice. */
    fun initialScreen(windowId: Int): ControlScreen? = (snapshot() ?: snapshot())?.takeIf { it.windowId == windowId }

    fun agentSnapshot(source: SelectionSource, running: () -> Boolean): ControlScreen? =
        inspect(source, agent = true, running = running) { screen, _ -> screen }

    /**
     * Like [agentSnapshot], but looks again if the screen was moving. For looking only, never before
     * an action. Calls [unsettled] if it was still moving the second time, so that the caller can
     * tell a busy screen, which is worth another try, from one that must not be read.
     */
    fun agentObservation(
        source: SelectionSource, unsettled: () -> Unit = {}, running: () -> Boolean
    ): AgentObservation? {
        repeat(2) { attempt ->
            var moving = false
            val screen = inspect(source, agent = true, running = running, moved = { moving = true }) { now, _ -> now }
            if (screen != null) return AgentObservation(screen, retried = attempt > 0)
            if (!moving || !running() || selectionSource() != source) return null
        }
        unsettled()
        return null
    }

    /** Whether the choice called [label] is selected, if two looks in a row agree. */
    fun selectedState(source: SelectionSource, label: String, running: () -> Boolean): Boolean? {
        if (!selectableLabel(label)) return null
        fun look(): SelectionAnswer? {
            val probe = SelectionProbe(label)
            return inspect(source, selection = probe, running = running) { _, _ -> probe.answer() }
        }
        val answer = look() ?: return null
        return if (running() && look() == answer) answer.target.selected else null
    }

    // --- acting for a model

    /** Runs right before something is sent, when a stop or a switch of apps can still prevent it. */
    private fun inPlace(source: SelectionSource, running: () -> Boolean) =
        running() && selectionSource() == source && running()

    /**
     * Carries out [step] on [target], if the screen still looks as [observed]. A plain tap may be
     * given some leeway: [searchButton] and [targetOnly] allow other things to have moved.
     */
    fun agentPerform(
        source: SelectionSource, target: ControlTarget, step: ControlStep, observed: ControlScreen,
        searchButton: Boolean = false, targetOnly: Boolean = false, finger: ((Int, Int) -> Boolean?)? = null,
        running: () -> Boolean
    ): AgentDispatch {
        var moving = false
        // Asked right before something is sent. After that a failure is no longer harmless.
        var attempted = false
        val result = inspect(source, agent = true, running = running, moved = { moving = true }) { now, scan ->
            tryStep(now, scan, target, step, observed, searchButton, targetOnly, finger, running) {
                attempted = true
                inPlace(source, running)
            }
        }
        return when {
            attempted -> result ?: AgentDispatch.Rejected
            result == null -> if (moving) AgentDispatch.Unsettled else AgentDispatch.Rejected
            // The target was there, but a busy app took too long to confirm it.
            result == AgentDispatch.Rejected && step is ControlStep.Tap && !step.hold && target.clickable -> AgentDispatch.Unsettled
            else -> result
        }
    }

    private fun tryStep(
        now: ControlScreen, scan: ControlScan, target: ControlTarget, step: ControlStep, observed: ControlScreen,
        searchButton: Boolean, targetOnly: Boolean, finger: ((Int, Int) -> Boolean?)?, running: () -> Boolean, ready: () -> Boolean
    ): AgentDispatch {
        val plainTap = step is ControlStep.Tap && !step.hold
        val same = observed.stillMatches(now) || plainTap &&
            (searchButton && observed.sameSearchButton(now, target) || targetOnly && observed.keepsTarget(now, target)) ||
            step is ControlStep.Scroll && observed.keepsList(now, target, step.direction)
        val possible = when (step) {
            is ControlStep.Tap -> if (step.hold) target.longClickable else target.clickable
            is ControlStep.Type -> target.editable
            is ControlStep.Scroll -> step.direction in target.scrollActions
            else -> true
        }
        return when {
            !same -> AgentDispatch.Changed(now)
            possible && now.targets.singleOrNull { it.node == target.node } == target &&
                scan.perform(target, step, running, ready, finger) -> AgentDispatch.Sent
            else -> AgentDispatch.Rejected
        }
    }

    /** The field still says what Drift typed there. */
    fun agentMatches(source: SelectionSource, entry: VerifiedEntry, running: () -> Boolean) =
        inspect(source, agent = true, running = running) { screen, scan ->
            scan.matches(entry.target, entry.text, screen.searchField) && !screen.requiresPerson()
        } == true

    fun agentSubmitSearch(source: SelectionSource, entry: VerifiedEntry, running: () -> Boolean) =
        inspect(source, agent = true, running = running) { screen, scan ->
            val field = screen.searchField?.takeIf { it.node == entry.target.node && !screen.requiresPerson() }
            field != null && scan.matches(entry.target, entry.text, field) &&
                scan.submit(field) { inPlace(source, running) }
        } == true

    /** Starts a search that the user typed, if they haven't changed it since. */
    fun agentSubmitFocusedSearch(source: SelectionSource, observed: ControlScreen, running: () -> Boolean) =
        inspect(source, agent = true, running = running) { screen, scan ->
            val field = observed.searchField
            field != null && observed.stillMatches(screen) && scan.submit(field) { inPlace(source, running) }
        } == true

    fun agentDrag(
        origin: SelectionSource, screen: ControlScreen, from: ControlTarget, to: ControlTarget,
        running: () -> Boolean, unobscured: () -> Boolean
    ) = inspect(origin, agent = true, running = running) { now, scan ->
        screen.stillMatches(now) && now.canAgentDrag(from, to) &&
            drag(now, scan, from, ControlStep.Drag(from.label, to.label), running, origin) {
                inPlace(origin, running) && unobscured() && running()
            }
    } == true

    // --- acting on the user's own words

    fun perform(screen: ControlScreen, step: ControlStep, entries: List<VerifiedEntry>, running: () -> Boolean): Boolean {
        val target = screen.resolve(step) ?: return false
        return inspect { now, scan ->
            val same = now == screen && running() && entries.all { scan.matches(it.target, it.text) }
            when {
                !same -> false
                step is ControlStep.Drag -> drag(now, scan, target, step, running, null, running)
                else -> scan.perform(target, step, running)
            }
        } == true
    }

    /** The screen once [step] has shown an effect, and [next] can follow if there is a next step. */
    fun observedAfter(before: ControlScreen, step: ControlStep, next: ControlStep?): ControlScreen? = inspect { now, scan ->
        val done = when {
            !before.sameApp(now) -> true
            step is ControlStep.Type -> before.resolve(step)?.let { scan.matches(it, step.text) } == true
            next != null -> before.canContinue(step, next, now)
            else -> now != before
        }
        if (done) now else null
    }

    // --- dragging

    private fun Node.offers(action: Action) = actionList.any { it.id == action.id }

    /** Picks [source] up, looks again for where it can go, and drops it there or puts it back. */
    private fun drag(
        screen: ControlScreen, scan: ControlScan, source: ControlTarget, step: ControlStep.Drag,
        running: () -> Boolean, origin: SelectionSource?, ready: () -> Boolean
    ): Boolean {
        if (Build.VERSION.SDK_INT < 32 || screen.decision(step, false, false) != Decision.REVIEW) return false
        val place = screen.resolve(ControlStep.Point(step.destination)) ?: return false
        val held = scan.ready(source, running) ?: return false
        // Something is being dragged already.
        if (!held.offers(Action.ACTION_DRAG_START) || held.offers(Action.ACTION_DRAG_CANCEL)) return false
        if (!ready() || !held.performAction(Action.ACTION_DRAG_START.id)) return false
        var dropped = false
        try {
            // Places only say that they accept a drop while something is being dragged.
            dropped = inspect(origin, agent = origin != null, running = running) { now, fresh ->
                val from = if (now == screen && running()) fresh.ready(source, running) else null
                val to = from?.let { fresh.ready(place, running) }
                to != null && from.offers(Action.ACTION_DRAG_CANCEL) && to.offers(Action.ACTION_DRAG_DROP) &&
                    ready() && to.performAction(Action.ACTION_DRAG_DROP.id)
            } == true
        } finally {
            val stillHeld = !dropped && held.refresh() && held.windowId == screen.windowId &&
                held.key(source.node.path) == source.node && held.offers(Action.ACTION_DRAG_CANCEL)
            if (stillHeld) held.performAction(Action.ACTION_DRAG_CANCEL.id)
        }
        return dropped
    }
}
