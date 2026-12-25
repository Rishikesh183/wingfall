package app.wingfall

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import kotlin.math.PI
import kotlin.properties.Delegates
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** What the assistant is doing. [tide] is how full the orb is, from 0 at the bottom to 1. */
internal enum class DriftMood(val accent: Int, val deep: Int, val tide: Float) {
    IDLE(0xFF4FE3CF.toInt(), 0xFF127C93.toInt(), 0.46f),
    LISTENING(0xFFFF8A6B.toInt(), 0xFFC23A6B.toInt(), 0.40f),
    THINKING(0xFFFFCB6B.toInt(), 0xFFC9762B.toInt(), 0.52f),
    WORKING(0xFF56B9FF.toInt(), 0xFF2458C9.toInt(), 0.55f),
    PAUSED(0xFFA9BFC4.toInt(), 0xFF55707A.toInt(), 0.34f),
    ERROR(0xFFFF6B7F.toInt(), 0xFF96203F.toInt(), 0.24f),
    DONE(0xFF7BEBA2.toInt(), 0xFF1F9A73.toInt(), 0.78f)
}

/** A glass orb of moving water. The colour, level and speed of the water say what is going on. */
internal class DriftButton(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glass = Path()
    private val wave = Path()
    private var night: Shader? = null
    private var shadow: Shader? = null
    private var tide = DriftMood.IDLE.tide
    private var loudness = 0f
    private var heardAt = 0L
    private var changedAt = SystemClock.uptimeMillis()
    private val next = Runnable(::invalidate)

    var move: (Int, Int) -> Unit = { _, _ -> }
    var stopping by Delegates.observable(false) { _, _, _ -> invalidate() }
    var mood by Delegates.observable(DriftMood.IDLE) { _, before, now ->
        if (now != before) {
            changedAt = SystemClock.uptimeMillis()
            invalidate()
        }
    }
    var level = 0f
        set(value) {
            field = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
            heardAt = SystemClock.uptimeMillis()
            if (mood == DriftMood.LISTENING) invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        filterTouchesWhenObscured = true
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val half = minOf(w, h) / 2f
        if (half <= 0f) return
        val x = w / 2f
        val y = h / 2f
        glass.reset()
        glass.addCircle(x, y, half * BODY, Path.Direction.CW)
        night = LinearGradient(0f, y - half, 0f, y + half, 0xFF1B4C5B.toInt(), 0xFF07161C.toInt(), Shader.TileMode.CLAMP)
        shadow = RadialGradient(x, y + half * 0.1f, half, intArrayOf(0x66020A0E, 0x66020A0E, 0), floatArrayOf(0f, 0.76f, 1f),
            Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val moving = ValueAnimator.areAnimatorsEnabled()
        val age = if (moving) now - changedAt else 5_000L
        val x = width / 2f
        val y = height / 2f
        val half = minOf(x, y)
        val radius = half * BODY
        var wait = FRAME_MS

        val heard = if (mood == DriftMood.LISTENING) level * (1f - (now - heardAt) / 380f).coerceIn(0f, 1f) else 0f
        loudness += (heard - loudness) * 0.35f
        val goal = mood.tide + 0.34f * loudness
        tide = if (moving) tide + (goal - tide) * 0.14f else goal

        val saved = canvas.save()
        val shake = if (mood == DriftMood.ERROR && age < 420) sin(age / 420f * 5 * PI).toFloat() * (1 - age / 420f) * 3 * dp else 0f
        val size = if (isPressed) 0.92f else 1f
        canvas.translate(shake, 0f)
        canvas.scale(size, size, x, y)
        fill(shadow)
        canvas.drawCircle(x, y, half, paint)
        if (mood == DriftMood.LISTENING) rings(canvas, x, y, half, age)

        canvas.save()
        canvas.clipPath(glass)
        fill(night)
        canvas.drawPaint(paint)
        val pace = when (mood) {
            DriftMood.WORKING -> 620f
            DriftMood.THINKING -> 1_100f
            DriftMood.LISTENING -> 850f
            DriftMood.PAUSED -> Float.MAX_VALUE
            else -> 1_900f
        }
        val swell = radius * (0.07f + 0.16f * loudness + if (mood == DriftMood.WORKING) 0.05f else 0f)
        val top = y + radius * (1f - 2f * tide)
        val phase = if (moving) (now % 100_000L) / pace else 0f
        water(canvas, top - radius * 0.10f, swell * 1.2f, phase * 0.7f + 2f, x, radius, mood.deep, 150)
        water(canvas, top, swell, -phase, x, radius, blend(mood.deep, mood.accent, 0.55f), 215)
        water(canvas, top + radius * 0.13f, swell * 0.8f, phase * 1.3f + 4f, x, radius, mood.accent, 255)
        canvas.restore()

        line.color = Color.WHITE
        line.alpha = 70
        line.strokeWidth = 1.2f * dp
        canvas.drawCircle(x, y, radius, line)
        line.alpha = 190
        line.strokeWidth = 1.9f * dp
        val glint = radius * 0.80f
        canvas.drawArc(x - glint, y - glint, x + glint, y + glint, 205f, 42f, false, line)
        symbol(canvas, x, y, radius, (age / 260f).coerceAtMost(1f), now)
        canvas.restoreToCount(saved)
        if (stopping) stopMark(canvas)

        // At rest the water only swells now and then, to spare the battery.
        if (mood == DriftMood.IDLE && age > 1_500) {
            val beat = (now - changedAt) % 7_000
            if (beat > 1_800) wait = 7_000 - beat
        } else if (mood == DriftMood.PAUSED && age > 900) wait = 0
        else if ((mood == DriftMood.DONE || mood == DriftMood.ERROR) && age > 2_500) wait = 0
        removeCallbacks(next)
        if (moving && wait > 0 && isShown) postDelayed(next, wait)
    }

    private fun fill(shader: Shader?) {
        paint.color = Color.BLACK
        paint.shader = shader
    }

    private fun water(canvas: Canvas, top: Float, swell: Float, phase: Float, x: Float, radius: Float, color: Int, alpha: Int) {
        wave.rewind()
        wave.moveTo(x - radius, height.toFloat())
        for (step in 0..STEPS) {
            val across = step / STEPS.toFloat()
            wave.lineTo(x - radius + 2 * radius * across, top + swell * sin(across * 1.25 * 2 * PI + phase).toFloat())
        }
        wave.lineTo(x + radius, height.toFloat())
        wave.close()
        paint.shader = null
        paint.color = color
        paint.alpha = alpha
        canvas.drawPath(wave, paint)
    }

    private fun rings(canvas: Canvas, x: Float, y: Float, half: Float, age: Long) {
        for (ring in 0..1) {
            val out = (age % 1_300 / 1_300f + ring * 0.5f) % 1f
            line.color = mood.accent
            line.alpha = ((0.35f + 0.6f * loudness) * (1f - out) * 255).roundToInt().coerceIn(0, 255)
            line.strokeWidth = (1.2f + 1.8f * loudness) * dp
            canvas.drawCircle(x, y, half * (BODY + (1f - BODY) * out), line)
        }
    }

    private fun symbol(canvas: Canvas, x: Float, y: Float, radius: Float, grown: Float, now: Long) {
        line.color = Color.WHITE
        line.strokeWidth = radius * 0.15f
        val r = radius * grown
        when (mood) {
            DriftMood.DONE -> {
                canvas.drawLine(x - r * 0.34f, y + r * 0.02f, x - r * 0.08f, y + r * 0.28f, line)
                canvas.drawLine(x - r * 0.08f, y + r * 0.28f, x + r * 0.38f, y - r * 0.26f, line)
            }
            DriftMood.ERROR -> {
                canvas.drawLine(x, y - r * 0.40f, x, y + r * 0.06f, line)
                canvas.drawLine(x, y + r * 0.36f, x, y + r * 0.361f, line)
            }
            DriftMood.PAUSED -> {
                canvas.drawLine(x - r * 0.18f, y - r * 0.28f, x - r * 0.18f, y + r * 0.28f, line)
                canvas.drawLine(x + r * 0.18f, y - r * 0.28f, x + r * 0.18f, y + r * 0.28f, line)
            }
            DriftMood.THINKING -> for (bubble in 0..2) {
                val rise = (now % 1_500 / 1_500f + bubble / 3f) % 1f
                paint.shader = null
                paint.color = Color.WHITE
                paint.alpha = (sin(rise * PI) * 230).roundToInt()
                canvas.drawCircle(x + (bubble - 1) * radius * 0.36f, y + radius * (0.55f - 1.05f * rise), radius * (0.07f + 0.03f * bubble), paint)
            }
            else -> Unit
        }
    }

    private fun stopMark(canvas: Canvas) {
        val r = 8.6f * dp
        val x = width - r - dp
        val y = height - r - dp
        paint.shader = null
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, r, paint)
        paint.color = 0xFFD92B4B.toInt()
        val s = 3.7f * dp
        canvas.drawRoundRect(x - s, y - s, x + s, y + s, 1.4f * dp, 1.4f * dp, paint)
    }

    private var lastX = 0f
    private var lastY = 0f
    private var travelled = false

    override fun performClick(): Boolean = super.performClick()

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Stop must work the moment it is touched.
                if (stopping) return performClick()
                isPressed = true
                travelled = false
                lastX = event.rawX
                lastY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> if (isPressed) {
                val dx = event.rawX - lastX
                val dy = event.rawY - lastY
                if (travelled || abs(dx) > slop || abs(dy) > slop) {
                    travelled = true
                    move(dx.roundToInt(), dy.roundToInt())
                    lastX = event.rawX
                    lastY = event.rawY
                }
            }
            MotionEvent.ACTION_UP -> {
                val tapped = isPressed && !travelled
                isPressed = false
                if (tapped) performClick()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> isPressed = false
        }
        invalidate()
        return true
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(next)
        isPressed = false
        super.onDetachedFromWindow()
    }

    private companion object {
        const val BODY = 0.82f
        const val STEPS = 18
        const val FRAME_MS = 33L

        fun blend(from: Int, to: Int, part: Float): Int {
            fun mix(a: Int, b: Int) = (a + (b - a) * part).roundToInt()
            return Color.rgb(mix(Color.red(from), Color.red(to)), mix(Color.green(from), Color.green(to)),
                mix(Color.blue(from), Color.blue(to)))
        }
    }
}
