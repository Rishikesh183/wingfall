package app.wingfall

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** In the order of the numbers in the prompt: ink, coral, gold, green, blue, violet, pink, white. */
internal val inkColors = intArrayOf(
    0xFF16323F.toInt(), 0xFFFF6F5E.toInt(), 0xFFF2AE2E.toInt(), 0xFF1F9E83.toInt(),
    0xFF2B8DF0.toInt(), 0xFF7A5FD6.toInt(), 0xFFEC6AA0.toInt(), 0xFFFFFFFF.toInt()
)

/**
 * A stroke at its real size on [page]. It is drawn as a row of short pieces with their own width, as
 * from a pen with a slanted tip: broad across the slant, thin along it, and lighter at both ends.
 */
internal class InkLine(val stroke: InkStroke, page: RectF) {
    private val unit = page.width() / InkStroke.PAGE
    private val color = inkColors[stroke.colorIndex]
    private val thickness = unit * (0.5f + 0.33f * stroke.width)

    val path = Path().apply {
        val first = stroke.points.first()
        moveTo(page.left + first.x * unit, page.top + first.y * unit)
        stroke.trace { ax, ay, bx, by, x, y ->
            cubicTo(page.left + ax * unit, page.top + ay * unit, page.left + bx * unit, page.top + by * unit,
                page.left + x * unit, page.top + y * unit)
        }
    }
    val startX = page.left + stroke.points.first().x * unit
    val startY = page.top + stroke.points.first().y * unit
    val endX = page.left + stroke.points.last().x * unit
    val endY = page.top + stroke.points.last().y * unit

    private val measure = PathMeasure(path, false)
    private val length = measure.length
    private val isDot = length == 0f

    /** A long line is drawn faster than a short one, as by hand. */
    val duration = (90 + 62 * sqrt(length / unit)).toLong().coerceAtMost(1_500)
    /** Apps expect a finger that moves neither too fast nor as slowly as for a long press. */
    val gestureDuration = duration.coerceIn(150, 400)

    private val pieces = (length / unit * 2).roundToInt().coerceIn(16, 600)
    /** x, y and width for the ends of all pieces. Only worked out once the line is about to be drawn. */
    private val ribbon by lazy(LazyThreadSafetyMode.NONE) {
        FloatArray((pieces + 1) * 3).also { for (i in 0..pieces) measureAt(i / pieces.toFloat(), it, i * 3) }
    }
    private val here = FloatArray(2)
    private val way = FloatArray(2)
    private val tip = FloatArray(3)

    private fun locate(t: Float) {
        if (isDot || !measure.getPosTan(length * t, here, way)) {
            here[0] = startX
            here[1] = startY
            way.fill(0f)
        }
    }

    private fun measureAt(t: Float, into: FloatArray, at: Int) {
        locate(t)
        val across = abs(way[0] - way[1]) * 0.707f
        val fromEnd = minOf(t, 1 - t) * length / (thickness * 3)
        val lightness = if (stroke.closed) 1f else sqrt((0.15f + fromEnd).coerceAtMost(1f))
        into[at] = here[0]
        into[at + 1] = here[1]
        into[at + 2] = thickness * (0.74f + 0.26f * across) * lightness
    }

    /** Where the pen is after the share [t] of the line. */
    fun point(t: Float, out: FloatArray) {
        locate(t)
        here.copyInto(out)
    }

    fun paint(canvas: Canvas, paint: Paint, t: Float) {
        if (t <= 0f) return
        paint.color = color
        if (isDot) {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(startX, startY, thickness * (0.3f + 0.4f * t), paint)
            return
        }
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        val whole = (t * pieces).toInt()
        fun piece(from: Int, to: FloatArray, at: Int) {
            paint.strokeWidth = (ribbon[from + 2] + to[at + 2]) / 2
            canvas.drawLine(ribbon[from], ribbon[from + 1], to[at], to[at + 1], paint)
        }
        for (i in 0 until whole) piece(i * 3, ribbon, i * 3 + 3)
        if (whole < pieces) {
            measureAt(t, tip, 0)
            piece(whole * 3, tip, 0)
        }
    }

    /** Whether the finger soon gets further than [slop]. Android could take anything less for a tap. */
    fun movesPast(slop: Float) = (1..12).any {
        locate(it / 13f)
        hypot(here[0] - startX, here[1] - startY) > slop
    }
}
