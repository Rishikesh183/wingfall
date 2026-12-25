package app.wingfall

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Light around the cursor, and the splash it makes when it touches the screen. */
internal class DriftSplash(private val dp: Float) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val halo = light(HALO * dp, 0x8C4FE3CF.toInt(), 0x2E4FE3CF)
    private val flash = light(FLASH * dp, 0xFFFFFFFF.toInt(), 0x8C9FFFEE.toInt())

    private fun light(radius: Float, centre: Int, middle: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, radius, intArrayOf(centre, middle, 0), floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP)
    }

    fun glow(canvas: Canvas, x: Float, y: Float, strength: Float) = spot(canvas, x, y, HALO, 1f, strength, halo)

    private fun spot(canvas: Canvas, x: Float, y: Float, radius: Float, size: Float, strength: Float, paint: Paint) {
        if (strength <= 0f || size <= 0f) return
        paint.alpha = (strength.coerceAtMost(1f) * 255).roundToInt()
        val saved = canvas.save()
        canvas.translate(x, y)
        canvas.scale(size, size)
        canvas.drawCircle(0f, 0f, radius * dp, paint)
        canvas.restoreToCount(saved)
    }

    /** One splash. [age] runs from 0 at the touch to 1 when the water is still again. */
    fun draw(canvas: Canvas, x: Float, y: Float, age: Float) {
        if (age <= 0f || age >= 1f) return
        spot(canvas, x, y, FLASH, 0.45f + 0.55f * out(age / 0.3f), 1f - age / 0.34f, flash)
        ring(canvas, x, y, age, 0f, 46f, 4.4f, MINT)
        ring(canvas, x, y, age, 0.13f, 32f, 3f, CORAL)
        for (drop in 0 until DROPS) {
            val far = 27f + drop * 7 % 5 * 5f
            val travelled = out(age / 0.8f)
            val fade = 1f - (age - 0.25f).coerceAtLeast(0f) / 0.6f
            if (fade <= 0f) return
            val angle = 2 * PI * drop / DROPS - 1.3
            val start = (9f + far * travelled) * dp
            // Drops leave as streaks and end as dots, falling a little as they slow.
            val length = (9f * (1f - travelled) + 0.1f) * dp
            val fall = 9f * age * age * dp
            val dx = cos(angle).toFloat()
            val dy = sin(angle).toFloat()
            stroke.color = SPARKS[drop % SPARKS.size]
            stroke.alpha = (fade * 255).roundToInt().coerceIn(0, 255)
            stroke.strokeWidth = (if (drop % 2 == 0) 3.6f else 2.4f) * (0.45f + 0.55f * fade) * dp
            canvas.drawLine(x + dx * start, y + dy * start + fall,
                x + dx * (start + length), y + dy * (start + length) + fall, stroke)
        }
    }

    private fun ring(canvas: Canvas, x: Float, y: Float, age: Float, delay: Float, reach: Float, width: Float, color: Int) {
        val part = (age - delay) / (0.86f - delay)
        if (part <= 0f || part >= 1f) return
        stroke.color = color
        stroke.alpha = ((1f - part) * 255).roundToInt()
        stroke.strokeWidth = (0.5f + width * (1f - part)) * dp
        canvas.drawCircle(x, y, (5f + (reach - 5f) * out(part)) * dp, stroke)
    }

    private fun out(part: Float): Float {
        val left = 1f - part.coerceIn(0f, 1f)
        return 1f - left * left * left
    }

    private companion object {
        const val HALO = 30f
        const val FLASH = 24f
        const val DROPS = 10
        val MINT = 0xFF4FE3CF.toInt()
        val CORAL = 0xFFFF9B7E.toInt()
        val SPARKS = intArrayOf(MINT, 0xFFFFFFFF.toInt(), CORAL, 0xFF56B9FF.toInt(), 0xFFF4D58D.toInt())
    }
}
