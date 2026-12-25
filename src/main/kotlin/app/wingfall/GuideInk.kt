package app.wingfall

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** One mark drawn over an app: around, under or towards something, or a small sketch. */
internal class GuideInk(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private fun pen(width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = width * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    /** Keeps the mark visible on light and dark pages alike. */
    private val edge = pen(6f).apply { color = 0xCC06202A.toInt() }
    private val ink = pen(3f)
    private val pointer = DriftPointer(resources)

    private var mark = Path()
    private val drawn = Path()
    private val tip = FloatArray(2)
    private var pointerVisible = false
    private var animation: ValueAnimator? = null

    init {
        visibility = GONE
    }

    /** False if the mark doesn't fit in [safe], or [target] isn't what the [shape] needs. */
    fun drawMark(shape: InkShape, target: Rect?, safe: Rect): Boolean {
        clear()
        val room = RectF(safe).apply { inset(3 * dp, 3 * dp) }
        val onSomething = shape == InkShape.CIRCLE || shape == InkShape.POINT || shape == InkShape.UNDERLINE
        if (room.isEmpty || onSomething != (target != null)) return false
        val around = target?.let(::RectF)
        if (around != null && (around.isEmpty || !safe.contains(target))) return false
        mark = when {
            around == null -> sketch(shape, room)
            shape == InkShape.CIRCLE -> loop(around, room)
            shape == InkShape.UNDERLINE -> underline(around, room)
            else -> arrow(around, room)
        } ?: return false
        val length = PathMeasure(mark, false).length
        ink.shader = LinearGradient(room.left, 0f, room.right, 0f,
            context.getColor(R.color.drift_iris), context.getColor(R.color.drift_coral), Shader.TileMode.CLAMP)
        visibility = VISIBLE
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (240 + length / dp).toLong().coerceAtMost(850)
            addUpdateListener { reveal(it.animatedFraction, length) }
            start()
        }
        // With animations turned off, this is all that is ever drawn.
        if (!ValueAnimator.areAnimatorsEnabled()) reveal(1f, length)
        return true
    }

    private fun reveal(part: Float, length: Float) {
        val measure = PathMeasure(mark, false)
        drawn.rewind()
        measure.getSegment(0f, length * part, drawn, true)
        pointerVisible = part < 1f && measure.getPosTan(length * part, tip, null)
        invalidate()
    }

    // ---- Shapes

    /** A soft frame that leaves the words inside readable, even with long ones. */
    private fun loop(around: RectF, room: RectF): Path? {
        val frame = RectF(around).apply {
            inset(-9 * dp, -3 * dp)
            if (!intersect(room)) return null
        }
        val corner = minOf(frame.height() / 2, 24 * dp)
        return Path().apply { addRoundRect(frame, corner, corner, Path.Direction.CW) }
    }

    /** The same little wave that is under every title in Wingfall. */
    private fun underline(around: RectF, room: RectF): Path? {
        if (around.width() < 10 * dp) return null
        val height = minOf(1.8f * dp, room.bottom - around.bottom)
        val waves = (around.width() / (26 * dp)).coerceIn(1f, 6f)
        return curve(48) { t ->
            around.left + around.width() * t to around.bottom + height * sin(t * waves * 2 * PI).toFloat()
        }.takeIf { height >= 0 }
    }

    /** Comes from the side with the most room and bends towards the middle of the screen. */
    private fun arrow(around: RectF, room: RectF): Path? {
        val space = mapOf(
            (-1f to 0f) to around.left - room.left, (1f to 0f) to room.right - around.right,
            (0f to -1f) to around.top - room.top, (0f to 1f) to room.bottom - around.bottom)
        // Up and down only if it is really tight at the sides, where it would cross other rows.
        val sideways = space.filterKeys { it.first != 0f }.maxBy { it.value }
        val (way, free) = if (sideways.value >= 72 * dp) sideways else space.maxBy { it.value }
        val gap = 6 * dp
        val reach = minOf(free - gap, 76 * dp)
        if (reach < 40 * dp) return null
        val (outX, outY) = way
        val tipX = around.centerX() + outX * (around.width() / 2 + gap)
        val tipY = around.centerY() + outY * (around.height() / 2 + gap)
        // To the side of the way, whichever leads inwards.
        val inwards = if (outX != 0f) room.centerY() - tipY else room.centerX() - tipX
        val bend = minOf(reach * 0.42f, kotlin.math.abs(inwards)) * if (inwards < 0) -1 else 1
        val sideX = kotlin.math.abs(outY)
        val sideY = kotlin.math.abs(outX)
        fun Path.goTo(out: Float, side: Float) = lineTo(tipX + outX * out + sideX * side, tipY + outY * out + sideY * side)
        return Path().apply {
            moveTo(tipX + outX * reach + sideX * bend, tipY + outY * reach + sideY * bend)
            quadTo(tipX + outX * reach * 0.6f, tipY + outY * reach * 0.6f, tipX, tipY)
            val head = 11 * dp
            goTo(head, head * 0.6f)
            goTo(0f, 0f)
            goTo(head, -head * 0.6f)
        }
    }

    private fun sketch(shape: InkShape, room: RectF): Path? {
        val x = room.centerX()
        val y = room.centerY()
        val wide = shape == InkShape.WAVE
        val size = minOf(room.width() / 2, if (wide) room.height() * 1.6f else room.height() / 2, (if (wide) 130 else 90) * dp)
        if (size < (if (wide) 50 else 32) * dp) return null
        return when (shape) {
            InkShape.WAVE -> curve(64) { t -> x + size * (2 * t - 1) to y - size * 0.28f * sin(t * 4 * PI).toFloat() }
            // Every second corner is on the inner circle.
            InkShape.STAR -> curve(10) { t ->
                val corner = Math.round(t * 10)
                val radius = size * if (corner % 2 == 0) 0.98f else 0.42f
                val angle = corner * PI / 5 - PI / 2
                x + radius * cos(angle).toFloat() to y + radius * sin(angle).toFloat()
            }
            InkShape.HEART -> curve(72) { t ->
                val a = t * 2 * PI
                val down = 13 * cos(a) - 5 * cos(2 * a) - 2 * cos(3 * a) - cos(4 * a)
                x + size * 0.95f * sin(a).pow(3).toFloat() to y - size * (down / 17).toFloat() - size * 0.08f
            }
            else -> null
        }
    }

    private fun curve(steps: Int, at: (Float) -> Pair<Float, Float>) = Path().apply {
        for (i in 0..steps) {
            val (x, y) = at(i / steps.toFloat())
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }

    // ----

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(drawn, edge)
        canvas.drawPath(drawn, ink)
        if (pointerVisible) pointer.draw(canvas, tip[0], tip[1], 0.8f)
    }

    fun clear() {
        animation?.cancel()
        animation = null
        pointerVisible = false
        drawn.rewind()
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}
