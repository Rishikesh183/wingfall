package app.wingfall

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.roundToInt

/** A small folded glider whose nose marks one exact spot. Drawn, so it stays sharp at any size. */
internal class DriftPointer(resources: Resources) {
    private val dp = resources.displayMetrics.density

    // The nose sits at 0,0. The wings open down and to the right, with a notch between them.
    private val outline = Path().apply {
        moveTo(0f, 0f)
        lineTo(26f, 9.2f)
        quadTo(29.6f, 10.8f, 26.2f, 12.8f)
        lineTo(18f, 17f)
        quadTo(17.3f, 17.3f, 17f, 18f)
        lineTo(12.8f, 26.2f)
        quadTo(10.8f, 29.6f, 9.2f, 26f)
        close()
    }
    private val shadedWing = Path().apply {
        moveTo(0f, 0f)
        lineTo(17.4f, 17.4f)
        lineTo(12.8f, 26.2f)
        quadTo(10.8f, 29.6f, 9.2f, 26f)
        close()
    }
    private val paper = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 24f, 20f,
            intArrayOf(0xFFB6FFF0.toInt(), 0xFF4FE3CF.toInt(), 0xFF2B8DF0.toInt()), floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP)
    }
    private val fold = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4D06304F }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4D020B10 }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** [pulse], between 0 and 1, sends rings out from the nose. */
    fun draw(
        canvas: Canvas, x: Float, y: Float, scale: Float = 1f, tilt: Float = 0f, pulse: Float = 0f,
        preferAbove: Boolean = false
    ) {
        // Turn the body inwards near an edge so the whole glider stays on the screen.
        val reach = 30f * dp * scale
        val flipX = x + reach > canvas.width && x > canvas.width / 2f
        val flipY = preferAbove && y >= reach || y + reach > canvas.height && y > canvas.height / 2f
        val saved = canvas.save()
        canvas.translate(x, y)
        canvas.scale(dp, dp)
        if (pulse > 0f && pulse < 1f) rings(canvas, pulse)
        canvas.rotate(tilt)
        canvas.scale(if (flipX) -scale else scale, if (flipY) -scale else scale)
        canvas.translate(1.4f, 2.4f)
        canvas.drawPath(outline, shade)
        canvas.translate(-1.4f, -2.4f)
        canvas.drawPath(outline, paper)
        canvas.drawPath(shadedWing, fold)
        line.color = 0xFFFFFFFF.toInt()
        line.strokeWidth = 1.8f
        canvas.drawPath(outline, line)
        canvas.restoreToCount(saved)
    }

    private fun rings(canvas: Canvas, pulse: Float) {
        for (ring in 0..1) {
            val age = pulse - ring * 0.2f
            if (age <= 0f) continue
            line.color = if (ring == 0) 0xFF4FE3CF.toInt() else 0xFFFF9B7E.toInt()
            line.alpha = ((1f - age) * 235).roundToInt().coerceIn(0, 255)
            line.strokeWidth = 2.8f - 1.8f * age
            canvas.drawCircle(0f, 0f, 4f + 24f * age, line)
        }
    }
}
