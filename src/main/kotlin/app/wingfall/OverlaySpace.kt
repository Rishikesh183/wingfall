package app.wingfall

import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred

/** Positions on the screen count from its left edge, in every language. */
internal val fromTheLeft = Gravity.getAbsoluteGravity(Gravity.START, View.LAYOUT_DIRECTION_LTR)

/** Where Drift can put its windows, and where its handle sits. */
internal class OverlaySpace(private val service: ControlService, private val manager: WindowManager) {
    private val dp = service.resources.displayMetrics.density
    /** The side of the handle, and the least that a finger can hit. */
    val handle = (48 * dp).roundToInt()

    /** The screen without the bars and the camera hole. */
    var area = Rect()
        private set
    /** The handle's place as a part of the free room, so that it survives turning the phone. */
    private var across = 0.985f
    private var down = 0.66f

    private val freeWidth get() = (area.width() - handle).coerceAtLeast(0)
    private val freeHeight get() = (area.height() - handle).coerceAtLeast(0)
    val handleX get() = (freeWidth * across).toInt()
    val handleY get() = (freeHeight * down).toInt()

    /** False if nothing has changed. */
    fun measure(): Boolean {
        val window = manager.currentWindowMetrics
        val covered = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        val now = Rect(window.bounds).apply { inset(window.windowInsets.getInsetsIgnoringVisibility(covered)) }
        val changed = now != area
        area = now
        return changed
    }

    fun drag(dx: Int, dy: Int) {
        across = (across + dx / freeWidth.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        down = (down + dy / freeHeight.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    }

    /** A window in the top left corner of the [area] that leaves the keyboard and every touch beside it to the app. */
    fun window(width: Int = LayoutParams.WRAP_CONTENT): LayoutParams {
        val place = LayoutParams(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        place.width = width
        place.height = LayoutParams.WRAP_CONTENT
        place.format = PixelFormat.TRANSLUCENT
        place.flags = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_HARDWARE_ACCELERATED
        // Kept out of screenshots and recordings, unless the user allows it for a demo.
        if (!service.allowLocalCapture || VoiceService.talking) place.flags = place.flags or LayoutParams.FLAG_SECURE
        place.gravity = Gravity.TOP or fromTheLeft
        place.x = area.left
        place.y = area.top
        // The area already leaves the bars out, and Android 12 doesn't always do that for these windows.
        place.fitInsetsTypes = 0
        place.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        if (Build.VERSION.SDK_INT >= 34) place.setCanPlayMoveAnimation(false)
        return place
    }

    fun handlePlace() = window(handle).apply {
        height = handle
        x += handleX
        y += handleY
    }
}

/** The cursor that shows what is about to be touched. It has a window over the whole area while it is out. */
internal class CursorLayer(private val service: ControlService, private val manager: WindowManager, private val space: OverlaySpace) {
    private val cursor = DriftCursor(service)
    private val room = 40 * service.resources.displayMetrics.density
    /** Where it was last, so the next flight begins there and not at the handle. */
    private var rested: PointF? = null
    /** A mark that a call left on this window while it goes on listening. */
    private var markedWindow: Int? = null

    /** Flies to [target] and shows [step] there. [drop] is where something will be dragged to. */
    suspend fun show(target: ControlTarget, step: ControlStep, drop: ControlTarget?) {
        val middle = target.middle
        val above = target.top - space.area.top >= room
        when {
            drop != null -> fly(middle, drop.middle.minus(middle), above = above)
            step is ControlStep.TapAt -> fly(PointF(step.x.toFloat(), step.y.toFloat()), above = above)
            step is ControlStep.Point -> {
                // At the edge, so that the label stays readable.
                val inset = minOf(room * 0.35f, (target.bottom - target.top) / 4f)
                val y = if (above) target.top + inset else target.bottom - inset
                fly(PointF(middle.x, y), indicate = true, above = above)
            }
            step is ControlStep.Scroll -> {
                val swipe = step.direction.finger(target)
                fly(PointF(middle.x - swipe.x / 2, middle.y - swipe.y / 2), swipe, above = above)
            }
            else -> fly(middle, above = above)
        }
    }

    /** On the picture of an app icon, not on the name below it. */
    suspend fun showIcon(icon: ControlTarget) {
        val y = icon.top + (icon.bottom - icon.top) * 0.28f
        fly(PointF(icon.middle.x, y), indicate = true, above = y - space.area.top >= room)
    }

    /** The same for code that waits with a callback. */
    fun showDrag(from: ControlTarget, to: ControlTarget, arrived: () -> Unit) =
        take(from.middle, to.middle.minus(from.middle), indicate = false, above = from.top - space.area.top >= room, arrived)

    fun showSwipe(from: PointF, to: PointF, arrived: () -> Unit) = take(from, to.minus(from), indicate = false, above = true, arrived)

    private suspend fun fly(at: PointF, slide: PointF? = null, indicate: Boolean = false, above: Boolean) {
        val arrived = CompletableDeferred<Unit>()
        take(at, slide, indicate, above) { arrived.complete(Unit) }
        arrived.await()
    }

    /** [at] is a place on the screen. */
    private fun take(at: PointF, slide: PointF?, indicate: Boolean, above: Boolean, arrived: () -> Unit) {
        if (cursor.parent == null) {
            val whole = space.window(space.area.width())
            whole.height = space.area.height()
            whole.flags = whole.flags or LayoutParams.FLAG_NOT_TOUCHABLE
            if (runCatching { manager.addView(cursor, whole) }.isFailure) {
                // Nothing may be touched that the user hasn't been shown, so the task ends here.
                return service.collapse()
            }
        }
        val from = rested ?: PointF(space.handleX + space.handle / 2f, space.handleY + space.handle / 2f)
        val tip = PointF(at.x - space.area.left, at.y - space.area.top)
        cursor.fly(from, tip, slide, indicate, above) {
            rested = PointF(tip.x + (slide?.x ?: 0f), tip.y + (slide?.y ?: 0f))
            arrived()
        }
    }

    fun clear() {
        markedWindow = null
        cursor.clear()
        if (cursor.parent != null) manager.removeViewImmediate(cursor)
    }

    /** Leaves the cursor where it points, as long as that window is there. */
    fun keepOver(window: Int?) {
        if (window != null && cursor.isShown && service.sameWindow(window)) markedWindow = window else clear()
    }

    fun checkMark() {
        val window = markedWindow ?: return
        if (!cursor.isShown || !service.sameWindow(window)) clear()
    }

    fun forgetPlace() {
        rested = null
    }
}

private val ControlTarget.middle get() = PointF((left + right) / 2f, (top + bottom) / 2f)
private fun PointF.minus(other: PointF) = PointF(x - other.x, y - other.y)

/** To see more below, a finger moves up. */
private fun ScrollDirection.finger(on: ControlTarget): PointF {
    val wide = (on.right - on.left) * 0.36f
    val high = (on.bottom - on.top) * 0.36f
    return when (this) {
        ScrollDirection.UP -> PointF(0f, high)
        ScrollDirection.DOWN -> PointF(0f, -high)
        ScrollDirection.LEFT -> PointF(wide, 0f)
        ScrollDirection.RIGHT -> PointF(-wide, 0f)
    }
}
