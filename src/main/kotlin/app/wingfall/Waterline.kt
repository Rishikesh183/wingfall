package app.wingfall

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/** The line of water between what happened, above it, and what can be done, below it. */
internal class Waterline(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val ends = intArrayOf(context.getColor(R.color.drift_iris), context.getColor(R.color.drift_coral))
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2 * dp
    }
    private val wave = Path()
    private var swell: ValueAnimator? = null
    private var energy = 0f

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** One wave runs through the line when something worked. */
    fun ripple() {
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled() || swell?.isRunning == true) return
        swell = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 700
            addUpdateListener {
                energy = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        stroke.shader = LinearGradient(0f, 0f, w.toFloat().coerceAtLeast(1f), 0f, ends, null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val left = stroke.strokeWidth
        val span = width - 2 * left
        if (span <= 0f) return
        val height = (1.8f + 4.2f * energy) * dp
        wave.rewind()
        for (step in 0..STEPS) {
            val part = step / STEPS.toFloat()
            val y = this.height / 2f + height * sin(part * WAVES * 2 * PI - energy * 9).toFloat() * sin(part * PI).toFloat()
            if (step == 0) wave.moveTo(left, y) else wave.lineTo(left + span * part, y)
        }
        canvas.drawPath(wave, stroke)
    }

    override fun onDetachedFromWindow() {
        swell?.cancel()
        energy = 0f
        super.onDetachedFromWindow()
    }

    private companion object {
        const val STEPS = 72
        const val WAVES = 5
    }
}
