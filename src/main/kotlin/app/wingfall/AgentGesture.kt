package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo as Window
import java.util.concurrent.RejectedExecutionException

// Swiping and dragging. Unlike a tap, a swipe goes to whatever is under the finger, so it must
// not start on, end on or pass over anything that it could change.

private fun ControlTarget.delicate() = editor || checked != null || "$label ${node.role}".riskyControl()

/** [reading] is a quick swipe up or down, too short to count as a long press on what it passes. */
private fun ControlTarget.blocksSwipe(reading: Boolean = false): Boolean {
    val slider = listOf("SeekBar", "RatingBar").any(node.className.orEmpty()::endsWith)
    if (reading) return slider || draggable || delicate()
    val onlyHeld = longClickable && !clickable && !scrollable
    return slider || draggable || onlyHeld || clickable && !available || delicate()
}

internal fun ControlScreen.canAgentDrag(from: ControlTarget, to: ControlTarget): Boolean {
    val harmless = !requiresPerson() && !from.delicate() && !to.delicate()
    return harmless && from == resolve(ControlStep.Drag(from.label, to.label)) && to == resolve(ControlStep.Point(to.label))
}

/** Without a [target], the swipe is for the screen as a whole. */
internal fun ControlScreen.canAgentSwipe(target: ControlTarget? = null): Boolean {
    if (requiresPerson()) return false
    if (target == null) return targets.any { it.available }
    val alone = targets.singleOrNull { it.node == target.node } == target
    if (!alone || !target.available || target.caption != null || target.blocksSwipe()) return false
    if (target.label.isNotEmpty()) return resolve(ControlStep.Point(target.label)) == target
    return target.scrollable && targets.singleOrNull { it.label.isEmpty() && it.scrollable } == target
}

// --- where a finger may go

private fun Rect.region() = Region(this)
private fun ControlTarget.bounds() = Rect(left, top, right, bottom)
private fun Region.keepOnly(part: Rect) = op(part, Region.Op.INTERSECT)
private fun Region.without(part: Rect) = op(part, Region.Op.DIFFERENCE)

/** All of [part] is inside. */
private fun Region.holds(part: Rect) = !part.isEmpty && !part.region().op(this, Region.Op.DIFFERENCE)

private fun AccessibilityService.magnified() = magnificationController.run {
    @Suppress("DEPRECATION")
    when {
        Build.VERSION.SDK_INT >= 34 -> magnificationConfig?.isActivated != false
        Build.VERSION.SDK_INT >= 33 -> magnificationConfig?.scale != 1f
        else -> scale != 1f
    }
}

/** The part of the app's window that a touch would reach, not counting our own [strip] or anything on top. */
private fun ControlService.reachable(source: SelectionSource, strip: Rect): Region? = try {
    val clear = !strip.isEmpty && !magnified() && !keyboardVisible() && tree.activeWindowId() == source.windowId
    if (!clear) null else withWindows { windows ->
        val app = windows.singleOrNull { it.id == source.windowId }?.takeIf {
            it.type == Window.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY &&
                it.isActive && it.isFocused && !it.isInPictureInPictureMode
        } ?: return@withWindows null
        val free = Region().also(app::getRegionInScreen)
        free.keepOnly(area)
        free.without(strip)
        for (other in windows) {
            if (other.id == app.id || other.displayId != app.displayId || other.layer < app.layer) continue
            free.op(Region().also(other::getRegionInScreen), Region.Op.DIFFERENCE)
        }
        if (free.isEmpty) null else free
    }
} catch (_: RuntimeException) {
    null
}

private class Swipe(val from: PointF, val to: PointF, val lane: Rect)

/**
 * A free lane for a swipe through the middle, or else a quarter to either side. With a [scope] it
 * stays inside of that. This uses the region up.
 */
private fun Region.lane(direction: ScrollDirection, screen: ControlScreen, margin: Int, scope: ControlTarget?, reading: Boolean): Swipe? {
    if (scope != null && !keepOnly(scope.bounds())) return null
    val space = bounds.apply { inset(margin, margin) }
    val sideways = direction == ScrollDirection.LEFT || direction == ScrollDirection.RIGHT
    val along = if (sideways) space.width() else space.height()
    val across = if (sideways) space.height() else space.width()
    if (space.isEmpty || along < 4 * margin || scope == null && across < 4 * margin) return null
    for (target in screen.targets) {
        // Inside a list, its rows would take the swipe for themselves.
        val inTheWay = scope != null && target != scope && target.actionable && !scope.node.inside(target.node)
        if (inTheWay || target.blocksSwipe(reading)) without(target.bounds())
    }
    val reachX = if (sideways) space.width() / 4 else 0
    val reachY = if (sideways) 0 else space.height() / 4
    return listOf(0, -1, 1).firstNotNullOfOrNull { side ->
        val x = space.centerX() + if (sideways) 0 else side * space.width() / 4
        val y = space.centerY() + if (sideways) side * space.height() / 4 else 0
        val lane = Rect(x - reachX, y - reachY, x + reachX, y + reachY).apply { inset(-margin / 2, -margin / 2) }
        val start = PointF((x - reachX).toFloat(), (y - reachY).toFloat())
        val end = PointF((x + reachX).toFloat(), (y + reachY).toFloat())
        val forward = direction == ScrollDirection.DOWN || direction == ScrollDirection.RIGHT
        when {
            !holds(lane) -> null
            forward -> Swipe(start, end, lane)
            else -> Swipe(end, start, lane)
        }
    }
}

// --- doing it

/** Runs [check] where the screen is read, and [then] back on the main thread. */
private fun ControlService.afterReading(check: () -> Boolean, then: (Boolean) -> Unit) {
    val work = Runnable {
        val result = runCatching(check).getOrDefault(false)
        mainExecutor.execute { then(result) }
    }
    try {
        reads.execute(work)
    } catch (_: RejectedExecutionException) {
        then(false)
    }
}

/** With [reading], the page may keep moving, as a countdown or a video does, while its fields stay the same. */
internal fun ControlService.agentSwipe(
    source: SelectionSource, screen: ControlScreen, direction: ScrollDirection, strip: () -> Rect,
    running: () -> Boolean, complete: (Boolean) -> Unit, target: ControlTarget? = null,
    reading: Boolean = false
) {
    val possible = running() && screen.canAgentSwipe(target)
    val swipe = (if (possible) reachable(source, strip()) else null)?.lane(direction, screen, size / 3, target, reading)
        ?: return complete(false)
    cursor.showSwipe(swipe.from, swipe.to) {
        // Showing the way took a moment, so make sure that nothing has moved into it.
        fun unchanged(): Boolean {
            if (!reading) return screen.stillMatches(tree.agentSnapshot(source, running))
            val now = tree.agentObservation(source, running = running)?.screen
            return now != null && screen.canRefresh(now) && now.canAgentSwipe(target)
        }
        afterReading(::unchanged) { same ->
            val clear = same && running() && reachable(source, strip())?.holds(swipe.lane) == true
            if (!clear || !send(swipe) { finished -> complete(finished && running()) }) complete(false)
        }
    }
}

/**
 * Presses like a finger would. The press answers null where it can't reach the app, such as under the
 * keyboard or our own [strip]. Then nothing was sent.
 */
internal fun ControlService.fingerPress(source: SelectionSource, strip: Rect): ((Int, Int) -> Boolean?)? {
    val free = reachable(source, strip) ?: return null
    return { x, y ->
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(StrokeDescription(path, 0, FINGER_DOWN)).build()
        if (!free.contains(x, y)) null else runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }
}

private const val FINGER_DOWN = 60L

private fun AccessibilityService.send(swipe: Swipe, ended: (Boolean) -> Unit): Boolean {
    val path = Path()
    path.moveTo(swipe.from.x, swipe.from.y)
    path.lineTo(swipe.to.x, swipe.to.y)
    val gesture = GestureDescription.Builder().addStroke(StrokeDescription(path, 0, 300)).build()
    return try {
        dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) = ended(true)
            override fun onCancelled(gestureDescription: GestureDescription) = ended(false)
        }, null)
    } catch (_: RuntimeException) {
        false
    }
}

internal fun ControlService.agentDrag(
    source: SelectionSource, screen: ControlScreen, from: ControlTarget, to: ControlTarget,
    strip: () -> Rect, running: () -> Boolean, complete: (Boolean) -> Unit
) {
    fun bothInReach(bar: Rect): Boolean {
        val free = reachable(source, bar) ?: return false
        return free.holds(from.bounds()) && free.holds(to.bounds())
    }
    if (!running() || !screen.canAgentDrag(from, to) || !bothInReach(strip())) return complete(false)
    cursor.showDrag(from, to) {
        // Our views can only be measured here, on the main thread.
        val bar = strip()
        afterReading({ tree.agentDrag(source, screen, from, to, running) { bothInReach(bar) } }) { dropped ->
            complete(dropped && running())
        }
    }
}
