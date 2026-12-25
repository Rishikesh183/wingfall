package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

private const val FRAME = 8L

/** Lets Drift draw above the open app: on a sheet of paper, or with real strokes on the app's own canvas. */
internal class DriftInkOverlay(
    private val service: ControlService,
    /** Android took the drawing away. */
    private val onLost: () -> Unit = {}
) : AutoCloseable {
    private val manager = service.getSystemService(WindowManager::class.java)
    private val dp = service.resources.displayMetrics.density
    private val line = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var writing: Job? = null
    private var shown: DriftInkView? = null
    /** Drift's finger is on the app's canvas, so touches that are reported now are not the user's. */
    var touching = false
        private set

    // ---- On paper

    /** Adds a stroke from a reply that is still arriving. */
    fun append(stroke: InkStroke, stopBounds: Rect): Boolean {
        val view = shown ?: create(null, null, stopBounds)?.takeIf(::attach) ?: return false
        return view.append(stroke)
    }

    fun show(drawing: InkDrawing, stopBounds: Rect, onFinished: () -> Unit): Boolean {
        val begun = shown
        val view = begun ?: create(drawing, null, stopBounds)?.takeIf(::attach) ?: return false
        val finished = { if (shown === view) onFinished() }
        if (begun == null) view.play(finished) else if (!view.complete(drawing, finished)) {
            clear()
            return false
        }
        return true
    }

    fun onBoundsChange(stop: Rect) {
        if (!stop.isEmpty) shown?.avoid(onLayer(stop)) { place(null, stop) }
    }

    // ---- On the canvas of an app

    /**
     * Draws with touches in [canvas]. Before every stroke, [verify] checks on the reader thread that
     * this still is the canvas that the user agreed to. [finished] tells whether all of it was drawn.
     */
    fun write(
        drawing: InkDrawing, canvas: Rect, stopBounds: Rect, verify: () -> Boolean, finished: (Boolean) -> Unit
    ): Boolean {
        clear()
        val view = create(drawing, canvas, stopBounds) ?: return false
        val shortest = ViewConfiguration.get(service).scaledTouchSlop * 1.5f
        val window = service.tree.activeWindowId()
        if (window == null || !view.lines.all { it.movesPast(shortest) }) return false
        val target = Target(view, Rect(service.area), window, verify)
        if (!target.free() || !attach(view)) return false
        view.touch(0, 0f)
        writing = line.launch {
            val complete = target.writeAll()
            if (shown !== view) return@launch
            clear()
            finished(complete)
        }
        return true
    }

    private inner class Target(
        val view: DriftInkView, val area: Rect, val window: Int, val verify: () -> Boolean
    ) {
        private val touched = view.gestureBounds(area)

        suspend fun writeAll(): Boolean {
            delay(FRAME)
            for (i in view.lines.indices) {
                if (i > 0) follow(view.travelTime(i)) { view.approach(i, it) }
                if (!approved() || !draw(i)) return false
            }
            return approved()
        }

        private suspend fun approved() =
            service.reads.result(verify).getOrDefault(false) && view.isAttachedToWindow && free()

        private suspend fun draw(i: Int): Boolean = coroutineScope {
            val stroke = view.lines[i]
            touching = true
            val pen = launch { follow(stroke.gestureDuration) { view.touch(i, it) } }
            val sent = send(stroke)
            touching = false
            pen.cancel()
            if (sent) view.touch(i, 1f)
            sent
        }

        /** A gesture takes real time, whatever speed the user chose for animations. */
        private suspend fun follow(time: Long, move: (Float) -> Unit) {
            val since = SystemClock.uptimeMillis()
            var t = 0f
            while (t < 1f) {
                t = ((SystemClock.uptimeMillis() - since) / time.toFloat()).coerceAtMost(1f)
                move(t)
                delay(FRAME)
            }
        }

        private suspend fun send(stroke: InkLine): Boolean = suspendCancellableCoroutine { caller ->
            val path = Path(stroke.path)
            path.offset(area.left.toFloat(), area.top.toFloat())
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, stroke.gestureDuration)).build()
            val report = object : AccessibilityService.GestureResultCallback() {
                private fun end(done: Boolean) {
                    if (caller.isActive) caller.resume(done)
                }

                override fun onCompleted(gestureDescription: GestureDescription) = end(true)
                override fun onCancelled(gestureDescription: GestureDescription) = end(false)
            }
            val accepted = runCatching { service.dispatchGesture(gesture, report, null) }.getOrDefault(false)
            if (!accepted && caller.isActive) caller.resume(false)
        }

        /** The canvas belongs to the app in front, nothing lies on top of it and the screen isn't zoomed. */
        fun free(): Boolean = runCatching {
            area == service.area && !view.covered && !zoomed() && !service.keyboardVisible() &&
                service.tree.activeWindowId() == window && service.withWindows(::reachable)
        }.getOrDefault(false)

        private fun zoomed(): Boolean {
            val zoom = service.magnificationController
            if (Build.VERSION.SDK_INT >= 34) return zoom.magnificationConfig?.isActivated != false
            if (Build.VERSION.SDK_INT >= 33) return zoom.magnificationConfig?.scale != 1f
            @Suppress("DEPRECATION") return zoom.scale != 1f
        }

        private fun reachable(windows: List<AccessibilityWindowInfo>): Boolean {
            val here = windows.filter { it.displayId == Display.DEFAULT_DISPLAY }
            val app = here.singleOrNull { it.id == window } ?: return false
            val inFront = app.type == AccessibilityWindowInfo.TYPE_APPLICATION && app.isActive && app.isFocused &&
                !app.isInPictureInPictureMode
            fun AccessibilityWindowInfo.region() = Region().also(::getRegionInScreen)
            return inFront && clearInkPage(touched, app.region(),
                here.filter { it !== app && it.layer >= app.layer }.map { it.region() })
        }
    }

    // ---- The layer

    private fun create(drawing: InkDrawing?, canvas: Rect?, stop: Rect): DriftInkView? {
        val place = place(canvas, stop) ?: return null
        val paper = place.takeIf { canvas == null }
        return DriftInkView(service, drawing, paper?.inkPage() ?: place, paper, onLayer(stop))
    }

    /** The layer starts at the usable area, not at the corner of the screen. */
    private fun onLayer(bounds: Rect) =
        RectF(bounds).apply { offset(-service.area.left.toFloat(), -service.area.top.toFloat()) }

    /** The largest square in [canvas], or anywhere on screen, that leaves the [stop] button free. */
    private fun place(canvas: Rect?, stop: Rect): RectF? {
        val room = Rect(service.area)
        if (stop.isEmpty || !Rect.intersects(room, stop) || canvas != null && !room.intersect(canvas)) return null
        val gap = (12 * dp).roundToInt()
        room.inset(gap, gap)
        val most = minOf(room.width(), room.height(), if (canvas == null) (440 * dp).roundToInt() else Int.MAX_VALUE)
        val least = (96 * dp).roundToInt()
        fun Rect.box() = InkBox(left, top, right, bottom)
        for (side in most downTo least step (4 * dp).roundToInt()) {
            val spot = inkPlacement(room.box(), side, side, null, listOf(stop.box()), gap) ?: continue
            return onLayer(Rect(spot.left, spot.top, spot.right, spot.bottom))
        }
        return null
    }

    private fun attach(view: DriftInkView): Boolean {
        view.detached = {
            if (shown === view) {
                clear()
                onLost()
            }
        }
        val layout = service.layout(service.area.width()).apply {
            height = service.area.height()
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (runCatching { manager.addView(view, layout) }.isFailure) return false
        shown = view
        return true
    }

    fun clear() {
        val view = shown
        shown = null
        touching = false
        writing?.cancel()
        writing = null
        view?.cancel()
        if (view?.isAttachedToWindow == true) manager.removeViewImmediate(view)
    }

    override fun close() = clear()
}

/** Whether a touch anywhere on [page] reaches the window [owner]. It goes to the topmost of the [higher] ones otherwise. */
internal fun clearInkPage(page: Rect, owner: Region, higher: List<Region>): Boolean {
    if (page.isEmpty) return false
    val outside = Region(page).apply { op(owner, Region.Op.DIFFERENCE) }
    return outside.isEmpty && higher.all { Region(it).apply { op(page, Region.Op.INTERSECT) }.isEmpty }
}
