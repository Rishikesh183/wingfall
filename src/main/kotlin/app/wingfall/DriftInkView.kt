package app.wingfall

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val LEAVES_IN = 300L

/** How long it takes to play what has queued up. A long queue is played faster, but still so that one can follow it. */
private fun playingTime(queued: Long) =
    if (queued <= 2_000) queued else (2_000 + (queued - 2_000) / 3).coerceAtMost(20_000)

/**
 * Drift drawing with a pen. With a [paper] it draws on a sheet of its own, and strokes can still arrive
 * meanwhile. Without one it only shows the pen, while an app underneath gets the actual touches.
 */
@SuppressLint("ViewConstructor")
internal class DriftInkView(
    context: Context,
    drawing: InkDrawing?,
    /** Where the 100 by 100 units of the drawing go. */
    private val page: RectF,
    private val paper: RectF?,
    /** The controls, which always stay visible and are never drawn on. */
    private val stop: RectF
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val pen = DriftPointer(resources)
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheet = paper?.let(::Sheet)
    /** Moves the finished sheet when the controls need its place. */
    private val moved = Matrix()
    var detached: (() -> Unit)? = null
    val covered get() = RectF.intersects(page, stop)

    // ---- The timetable

    /** When each line begins, in the time of the drawing itself. */
    private val starts = mutableListOf<Long>()
    val lines = mutableListOf<InkLine>()
    /** More strokes may come. */
    private var arriving = drawing == null && paper != null
    private val opening = if (arriving) 110L else 180L
    private var inkEnds = opening
    val duration get() = inkEnds + LEAVES_IN
    private var time = 0L
    private var motion: OverlayMotion? = null
    private var whenDone: (() -> Unit)? = null

    // ---- What is visible now

    private var current = 0
    private var share = 0f
    private var penX = 0f
    private var penY = 0f
    /** How far the pen is above the paper, from 0 to 1. */
    private var lift = 0f
    private var arrival = 0f
    private var leaving = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
        drawing?.strokes?.forEach(::schedule)
    }

    private fun schedule(stroke: InkStroke) {
        lines += InkLine(stroke, page)
        val begin = inkEnds + if (lines.size == 1) 0 else travelTime(lines.lastIndex)
        starts += begin
        inkEnds = begin + lines.last().duration
    }

    /** The time the pen needs through the air to line [i]. */
    fun travelTime(i: Int): Long {
        val gap = hypot(lines[i].startX - lines[i - 1].endX, lines[i].startY - lines[i - 1].endY)
        return (80 + gap / dp * 0.7f).toLong().coerceAtMost(230)
    }

    fun append(stroke: InkStroke): Boolean {
        if (!arriving || lines.size == InkDrawing.MAX_STROKES) return false
        schedule(stroke)
        goOn()
        return true
    }

    /** The reply is complete. The pen goes on from where it is, unless [drawing] differs from what was drawn already. */
    fun complete(drawing: InkDrawing, finished: () -> Unit): Boolean {
        val drawn = lines.map { it.stroke }
        if (!arriving || drawing.strokes.take(drawn.size) != drawn) return false
        drawing.strokes.drop(drawn.size).forEach(::schedule)
        play(finished)
        return true
    }

    fun play(finished: () -> Unit) {
        arriving = false
        whenDone = finished
        goOn()
    }

    /** Plays everything there is so far. If the model is slower than the pen, the pen waits on the paper. */
    private fun goOn() {
        val from = time
        val until = if (arriving) inkEnds else duration
        if (motion != null || lines.isEmpty() || from >= until) return
        motion = OverlayMotion(playingTime(until - from)) { part ->
            if (motion !== this) return@OverlayMotion
            seek(from + ((until - from) * part).toLong())
            if (part < 1f) return@OverlayMotion
            motion = null
            time = until
            if (until < duration) goOn() else whenDone?.also { whenDone = null }?.invoke()
        }.also { it.start() }
    }

    fun cancel() {
        arriving = false
        whenDone = null
        motion?.cancel()
        motion = null
    }

    override fun onDetachedFromWindow() {
        cancel()
        sheet?.forget()
        detached?.invoke()
        super.onDetachedFromWindow()
    }

    // ---- Moving the pen

    fun seek(at: Long) {
        arrival = (at / opening.toFloat()).coerceIn(0f, 1f)
        leaving = ((at - inkEnds) / LEAVES_IN.toFloat()).coerceIn(0f, 1f)
        val begun = starts.indexOfLast { it <= at }
        if (begun < 0) return touch(0, 0f)
        val end = starts[begun] + lines[begun].duration
        val next = begun + 1
        if (at >= end && next < lines.size) {
            return approach(next, (at - end) / (starts[next] - end).toFloat())
        }
        val t = ((at - starts[begun]) / lines[begun].duration.toFloat()).coerceIn(0f, 1f)
        // It starts and stops gently, but does not slow down in between.
        touch(begun, 0.55f * t + 0.45f * t * t * (3 - 2 * t))
    }

    /** On the way to line [i], after the share [t] of it. */
    fun approach(i: Int, t: Float) {
        val from = lines[i - 1]
        val to = lines[i]
        current = i
        share = 0f
        lift = sin(t * PI).toFloat()
        val eased = (1 - kotlin.math.cos(t * PI).toFloat()) / 2
        penX = from.endX + (to.startX - from.endX) * eased
        penY = from.endY + (to.startY - from.endY) * eased - 9 * dp * lift
        invalidate()
    }

    /** On line [i], after the share [t] of it. */
    fun touch(i: Int, t: Float) {
        current = i
        share = t
        lift = 0f
        val at = FloatArray(2)
        lines[i].point(t, at)
        penX = at[0]
        penY = at[1]
        invalidate()
    }

    // ---- Where it goes

    /** The pixels on screen that a finger may touch while drawing, with the last one on both sides. */
    fun gestureBounds(area: Rect) = Rect().also {
        page.roundOut(it)
        it.offset(area.left, area.top)
        it.right += 1
        it.bottom += 1
    }

    /** The controls changed to [controls]. [fit] finds a new place for the sheet, if there is one. */
    fun avoid(controls: RectF, fit: () -> RectF?) {
        stop.set(controls)
        if (paper != null) {
            val place = fit()
            visibility = if (place == null) INVISIBLE else VISIBLE
            if (place != null) moved.setRectToRect(paper, place, Matrix.ScaleToFit.CENTER)
        }
        invalidate()
    }

    // ---- Drawing it

    override fun onDraw(canvas: Canvas) = canvas.withSave {
        if (lines.isEmpty()) return@withSave
        clipOutRect(stop)
        if (sheet != null && paper != null) {
            concat(moved)
            val size = 0.95f + 0.05f * arrival
            scale(size, size, paper.centerX(), paper.centerY())
            sheet.draw(this)
            lines[current].paint(this, brush, share)
        }
        val visible = if (paper == null) 1f - leaving else minOf(arrival, 1f - leaving)
        if (visible > 0f) drawPen(this, visible)
    }

    private fun drawPen(canvas: Canvas, visible: Float) {
        val around = 40 * dp
        val layer = if (visible < 1f) canvas.saveLayerAlpha(penX - around, penY - around, penX + around, penY + around,
            (visible * 255).roundToInt()) else canvas.save()
        pen.draw(canvas, penX, penY - 6 * dp * leaving, 0.8f + 0.12f * (lift + leaving), -6f - 11f * lift)
        canvas.restoreToCount(layer)
    }

    /** The paper with all lines that are done. They are painted once and then kept as a picture. */
    private inner class Sheet(private val bounds: RectF) {
        private val margin = 18 * dp
        private val radius = 20 * dp
        private var picture: Bitmap? = null
        private var done = 0

        fun draw(canvas: Canvas) {
            if (current < done) forget()
            val kept = picture ?: blank().also { picture = it }
            if (done < current) {
                val onto = Canvas(kept)
                onto.translate(margin - bounds.left, margin - bounds.top)
                while (done < current) lines[done++].paint(onto, brush, 1f)
            }
            canvas.drawBitmap(kept, bounds.left - margin, bounds.top - margin, smooth)
        }

        private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)

        private fun blank(): Bitmap {
            val image = createBitmap((bounds.width() + 2 * margin).roundToInt(), (bounds.height() + 2 * margin).roundToInt())
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = bounds.inkPaper()
                setShadowLayer(8 * dp, 0f, 3 * dp, 0x4D06202A)
            }
            Canvas(image).apply {
                translate(margin - bounds.left, margin - bounds.top)
                drawRoundRect(bounds, radius, radius, fill)
            }
            return image
        }

        fun forget() {
            picture = null
            done = 0
        }
    }
}
