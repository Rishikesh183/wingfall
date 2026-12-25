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
import android.view.View
import java.time.LocalTime
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** The sky for each part of the day. All are dark enough for light text at the bottom. */
internal enum class TideHour(val sky: IntArray, val sea: IntArray, val light: Int, val stars: Float, val lightHeight: Float) {
    NIGHT(intArrayOf(0xFF040B1A.toInt(), 0xFF0A2138.toInt(), 0xFF17505F.toInt()),
        intArrayOf(0xFF1D6470.toInt(), 0xFF124754.toInt(), 0xFF0C2F3B.toInt()), 0xFFEAF6FF.toInt(), 1f, 0.24f),
    DAWN(intArrayOf(0xFF1A1C3E.toInt(), 0xFF6A4470.toInt(), 0xFFF59A7F.toInt()),
        intArrayOf(0xFFA6617A.toInt(), 0xFF4A4468.toInt(), 0xFF1B2F47.toInt()), 0xFFFFDDAA.toInt(), 0.35f, 0.46f),
    DAY(intArrayOf(0xFF0A3A5E.toInt(), 0xFF1A7591.toInt(), 0xFF7BD0C6.toInt()),
        intArrayOf(0xFF3AA6AA.toInt(), 0xFF1B6F82.toInt(), 0xFF0E3F50.toInt()), 0xFFFFF4D2.toInt(), 0f, 0.22f),
    DUSK(intArrayOf(0xFF171338.toInt(), 0xFF6F3163.toInt(), 0xFFFF915F.toInt()),
        intArrayOf(0xFFA8506A.toInt(), 0xFF4B2F5C.toInt(), 0xFF172A3E.toInt()), 0xFFFFC583.toInt(), 0.5f, 0.47f);

    companion object {
        fun at(hour: Int) = when (hour) {
            in 5..7 -> DAWN
            in 8..16 -> DAY
            in 17..19 -> DUSK
            else -> NIGHT
        }
    }
}

/** A small boat on a moving tide, under a sky that follows the clock. Tap it for a ripple. */
internal class TideScene(context: Context, private val hour: TideHour = TideHour.at(LocalTime.now().hour)) : View(context) {
    private class Star(val x: Float, val y: Float, val size: Float, val beat: Float)

    private val dp = resources.displayMetrics.density
    private val ground = context.getColor(R.color.drift_paper)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val stars = Random(7).let { random ->
        List(70) { Star(random.nextFloat(), random.nextFloat() * 0.62f, 0.5f + random.nextFloat() * 1.3f, random.nextFloat() * 6f) }
    }
    /** Where the sea begins, as a part of the height. Whatever is written on the page starts below the boat. */
    private var shoreline = 0.5f
    private var sky: Shader? = null
    private var glow: Shader? = null
    private var fade: Shader? = null
    private var touchedAt = -10_000L
    private val next = Runnable(::invalidate)

    init {
        contentDescription = context.getString(R.string.drift_wave)
        setOnClickListener {
            touchedAt = SystemClock.uptimeMillis()
            invalidate()
        }
    }

    /** Moves the sea so that the boat floats just above [y]. */
    fun floatAbove(y: Int) {
        if (height == 0) return
        val line = ((y - 40 * dp) / height).coerceIn(0.2f, 0.5f)
        if (line == shoreline) return
        shoreline = line
        prepareShaders()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = prepareShaders()

    private fun prepareShaders() {
        val h = height
        if (width == 0 || h == 0) return
        sky = LinearGradient(0f, 0f, 0f, h * shoreline, hour.sky, floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        glow = RadialGradient(0f, 0f, 1f, intArrayOf(hour.light and 0x66FFFFFF, hour.light and 0x1FFFFFFF, hour.light and 0xFFFFFF),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        fade = LinearGradient(0f, h * (shoreline + 0.16f), 0f, h * (shoreline + 0.40f), ground and 0xFFFFFF, ground, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val moving = ValueAnimator.areAnimatorsEnabled()
        val now = SystemClock.uptimeMillis()
        val t = if (moving) (now % 1_000_000L) / 1000f else 0f
        shade(sky)
        canvas.drawPaint(paint)
        paint.shader = null

        for (star in stars) {
            if (hour.stars == 0f) break
            // None shine through the moon.
            if (hour == TideHour.NIGHT && star.x in 0.60f..0.86f && star.y in 0.28f..0.58f) continue
            paint.color = Color.WHITE
            paint.alpha = ((0.45f + 0.45f * sin(t * 1.3f + star.beat)) * hour.stars * 255).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(star.x * w, star.y * h * shoreline, star.size * dp, paint)
        }
        light(canvas, w, h)

        val sinceTouch = (now - touchedAt) / 1000f
        val stir = if (moving && sinceTouch < 2.4f) (1f - sinceTouch / 2.4f) else 0f
        val shore = h * shoreline
        sea(canvas, w, h, shore, 5f * dp, 1.6f, t * 0.5f, hour.sea[0])
        gleam(canvas, w, shore, t)
        boat(canvas, w, h, shore + 13f * dp, t, stir)
        sea(canvas, w, h, shore + 20f * dp, (8f + 7f * stir) * dp, 1.25f, -t * 0.75f, hour.sea[1])
        sea(canvas, w, h, shore + 46f * dp, 11f * dp, 0.95f, t * 0.9f, hour.sea[2])
        shade(fade)
        canvas.drawRect(0f, h * (shoreline + 0.16f), w, h, paint)

        removeCallbacks(next)
        if (moving && isShown) postDelayed(next, 33)
    }

    private fun shade(shader: Shader?) {
        paint.color = Color.BLACK
        paint.shader = shader
    }

    private fun light(canvas: Canvas, w: Float, h: Float) {
        val x = w * 0.73f
        val y = h * shoreline * (hour.lightHeight / 0.5f)
        val r = 25f * dp
        canvas.save()
        canvas.translate(x, y)
        canvas.save()
        canvas.scale(r * 4.6f, r * 4.6f)
        shade(glow)
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restore()
        paint.shader = null
        paint.color = hour.light
        if (hour == TideHour.NIGHT) {
            // A crescent, cut from the disc.
            path.rewind()
            path.addCircle(0f, 0f, r, Path.Direction.CW)
            val bite = Path().apply { addCircle(r * 0.48f, -r * 0.26f, r * 0.86f, Path.Direction.CW) }
            path.op(bite, Path.Op.DIFFERENCE)
            canvas.drawPath(path, paint)
        } else canvas.drawCircle(0f, 0f, r, paint)
        canvas.restore()
    }

    private fun gleam(canvas: Canvas, w: Float, shore: Float, t: Float) {
        paint.color = hour.light
        for (bar in 0..5) {
            val length = (30f - bar * 3f + 9f * sin(t * 1.7f + bar * 1.9f)) * dp
            paint.alpha = 105 - bar * 15
            val y = shore + (7f + bar * 6f) * dp
            canvas.drawRoundRect(w * 0.73f - length, y, w * 0.73f + length, y + 1.8f * dp, dp, dp, paint)
        }
    }

    private fun height(x: Float, w: Float, swell: Float, waves: Float, phase: Float) =
        swell * (sin(x / w * waves * 2 * PI + phase) + 0.45 * sin(x / w * waves * 4.6 * PI - phase * 1.4)).toFloat()

    private fun sea(canvas: Canvas, w: Float, h: Float, top: Float, swell: Float, waves: Float, phase: Float, color: Int) {
        path.rewind()
        path.moveTo(0f, h)
        var x = 0f
        while (x < w + 10 * dp) {
            path.lineTo(x, top + height(x, w, swell, waves, phase))
            x += 9 * dp
        }
        path.lineTo(w + 10 * dp, h)
        path.close()
        paint.shader = null
        paint.color = color
        canvas.drawPath(path, paint)
    }

    private fun boat(canvas: Canvas, w: Float, h: Float, water: Float, t: Float, stir: Float) {
        // It drifts slowly across and comes back, tilting with the slope of the water under it.
        val x = w * (0.34f + 0.13f * sin(t * 0.09f))
        val swell = 5f * dp
        val slope = (height(x + 14 * dp, w, swell, 1.6f, t * 0.5f) - height(x - 14 * dp, w, swell, 1.6f, t * 0.5f)) / (28 * dp)
        val y = water - 6 * dp + height(x, w, swell, 1.6f, t * 0.5f) - 16f * dp * stir * sin(stir * PI).toFloat()
        if (stir > 0f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f * dp
            paint.color = hour.light
            for (ring in 1..2) {
                paint.alpha = (stir * 150 / ring).roundToInt()
                val wide = (1f - stir) * 96f * ring * dp
                canvas.drawOval(x - wide, y + 5 * dp - wide * 0.16f, x + wide, y + 5 * dp + wide * 0.16f, paint)
            }
            paint.style = Paint.Style.FILL
        }
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(Math.toDegrees(atan(slope.toDouble())).toFloat() * 0.8f + 9f * stir * cos(t * 9f))
        canvas.scale(dp * 1.25f, dp * 1.25f)
        path.rewind()
        path.moveTo(-1.4f, -30f)
        path.lineTo(-1.4f, -4f)
        path.lineTo(-17f, -4f)
        path.close()
        paint.color = 0xFFF6FBF8.toInt()
        canvas.drawPath(path, paint)
        path.rewind()
        path.moveTo(1.2f, -25f)
        path.cubicTo(10f, -17f, 13f, -10f, 13.5f, -4f)
        path.lineTo(1.2f, -4f)
        path.close()
        paint.color = 0xFFFF8A6B.toInt()
        canvas.drawPath(path, paint)
        path.rewind()
        path.moveTo(-20f, -2f)
        path.lineTo(20f, -2f)
        path.cubicTo(17f, 5f, 12f, 8f, 6f, 8f)
        path.lineTo(-9f, 8f)
        path.cubicTo(-14f, 7f, -18f, 3f, -20f, -2f)
        path.close()
        paint.color = 0xFF10313C.toInt()
        canvas.drawPath(path, paint)
        paint.color = 0xFF4FE3CF.toInt()
        canvas.drawRoundRect(-18.6f, -2.6f, 19.6f, -0.9f, 0.9f, 0.9f, paint)
        // The lantern
        paint.color = 0xFFFFD98A.toInt()
        paint.alpha = (150 + 60 * sin(t * 3.1f)).roundToInt()
        canvas.drawCircle(16f, -7f, 4.6f, paint)
        paint.alpha = 255
        canvas.drawCircle(16f, -7f, 2.1f, paint)
        canvas.restore()
    }


}
