package app.wingfall

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Glides to a control so the user can see what is about to be touched. It banks into the turn with a
 * ribbon of light behind it, and splashes where it lands.
 */
internal class DriftCursor(context: Context) : View(context) {
    /** One flight: a curve from [from] that always lands exactly on [to], then an optional [slide] along the screen. */
    private class Flight(val from: PointF, val to: PointF, val slide: PointF?, bend: Float, val airMs: Float, val afterMs: Float) {
        val totalMs = airMs + afterMs
        private val span = hypot(to.x - from.x, to.y - from.y).coerceAtLeast(1f)
        private val midX = (from.x + to.x) / 2f - (to.y - from.y) / span * bend
        private val midY = (from.y + to.y) / 2f + (to.x - from.x) / span * bend

        fun at(ms: Float, into: PointF) {
            val t = ease(ms / airMs)
            val left = 1f - t
            into.set(left * left * from.x + 2 * left * t * midX + t * t * to.x,
                left * left * from.y + 2 * left * t * midY + t * t * to.y)
            if (slide == null || ms <= airMs) return
            val along = settle((ms - airMs) / afterMs)
            into.offset(slide.x * along, slide.y * along)
        }

        private fun ease(part: Float): Float {
            val left = 1f - part.coerceIn(0f, 1f)
            return 1f - left * left * left
        }

        private fun settle(part: Float): Float {
            val t = part.coerceIn(0f, 1f)
            return t * t * (3 - 2 * t)
        }
    }

    private val dp = resources.displayMetrics.density
    private val glider = DriftPointer(resources)
    private val splash = DriftSplash(dp)
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ribbon = Path()
    private val nose = PointF()
    private val spots = Array(RIBBON + 1) { PointF() }
    private var flight: Flight? = null
    private var clock = 0f
    private var motion: OverlayMotion? = null
    private var pointingSince = -1L
    private var above = false
    private val leave = Runnable(::clear)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
    }

    /** Calls [arrived] once, on the frame that reaches [to]. With [indicate] the cursor then stays to point. */
    fun fly(
        from: PointF, to: PointF, swipe: PointF? = null, indicate: Boolean = false, above: Boolean = false,
        arrived: () -> Unit
    ) {
        clear()
        this.above = above
        val distance = hypot(to.x - from.x, to.y - from.y)
        val bend = minOf(distance * 0.28f, 84f * dp) * if (to.x < from.x) 1f else -1f
        // Long enough for the eye to follow. The tap waits for it, so never longer.
        val air = (130f + distance / dp * 0.2f).coerceAtMost(260f)
        val next = Flight(PointF(from.x, from.y), PointF(to.x, to.y), swipe?.let { PointF(it.x, it.y) }, bend, air,
            if (swipe == null) 620f else 460f)
        flight = next
        visibility = VISIBLE
        alpha = 1f
        var landed = false
        motion = OverlayMotion(next.totalMs.toLong()) { done ->
            if (motion !== this) return@OverlayMotion
            val landing = !landed && done * next.totalMs >= next.airMs
            // A late timer must not skip the frame that touches the target.
            clock = if (landing) next.airMs else done * next.totalMs
            next.at(clock, nose)
            alpha = ((next.totalMs - clock) / 150f).coerceIn(0f, 1f)
            invalidate()
            if (landing) {
                landed = true
                if (indicate) point()
                arrived()
            }
            if (done >= 1f && motion === this) {
                motion = null
                visibility = GONE
            }
        }.also { it.start() }
    }

    private fun point() {
        motion?.cancel()
        motion = null
        alpha = 1f
        pointingSince = SystemClock.uptimeMillis()
        postDelayed(leave, 5_000)
    }

    fun clear() {
        removeCallbacks(leave)
        motion?.cancel()
        motion = null
        flight = null
        pointingSince = -1L
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val now = flight ?: return
        if (pointingSince >= 0) return drawPointing(canvas)
        val since = clock - now.airMs
        val landed = (since / now.afterMs).coerceIn(0f, 1f)
        drawRibbon(canvas, now)
        if (now.slide == null) splash.draw(canvas, now.to.x, now.to.y, landed)
        else splash.draw(canvas, now.to.x, now.to.y, (landed * 1.5f).coerceAtMost(1f))
        splash.glow(canvas, nose.x, nose.y, if (since < 0) 0.9f else 0.9f - 0.5f * landed)
        glider.draw(canvas, nose.x, nose.y, size(since), bank(now), preferAbove = above)
    }

    private fun drawPointing(canvas: Canvas) {
        val age = SystemClock.uptimeMillis() - pointingSince
        val moving = ValueAnimator.areAnimatorsEnabled()
        val pulse = if (moving) age % 1_400 / 1_400f else 0.4f
        if (moving) postInvalidateDelayed(16)
        splash.glow(canvas, nose.x, nose.y, 0.75f + 0.25f * sin(pulse * 2 * PI).toFloat())
        if (moving) splash.draw(canvas, nose.x, nose.y, age / 620f)
        glider.draw(canvas, nose.x, nose.y, 1.2f, pulse = pulse, preferAbove = above)
    }

    /** Presses in on contact, then springs back past its size and settles. */
    private fun size(since: Float): Float {
        if (since <= 0f) return 1.12f
        val press = exp(-since / 95.0) * cos(since / 62.0)
        return (1.12f - 0.3f * press.toFloat()).coerceIn(0.8f, 1.3f)
    }

    private fun bank(now: Flight): Float {
        val left = 1f - (clock / now.airMs).coerceIn(0f, 1f)
        return ((now.to.x - now.from.x) / dp * 0.12f).coerceIn(-24f, 24f) * left
    }

    /** A strip through where the nose has just been, widest just behind the glider and nothing at either end. */
    private fun drawRibbon(canvas: Canvas, now: Flight) {
        val reach = if (now.slide == null) 95f else 190f
        for (step in 0..RIBBON) now.at((clock - reach * step / RIBBON).coerceAtLeast(0f), spots[step])
        val tail = spots[RIBBON]
        if (hypot(tail.x - nose.x, tail.y - nose.y) < 2 * dp) return
        ribbon.rewind()
        for (side in intArrayOf(1, -1)) {
            for (index in 0..RIBBON) {
                val step = if (side == 1) index else RIBBON - index
                val ahead = spots[(step - 1).coerceAtLeast(0)]
                val behind = spots[(step + 1).coerceAtMost(RIBBON)]
                val length = hypot(ahead.x - behind.x, ahead.y - behind.y).coerceAtLeast(0.01f)
                val half = side * 5.5f * dp * minOf(step / 3f, 1f) * (1f - step / RIBBON.toFloat())
                val x = spots[step].x - (ahead.y - behind.y) / length * half
                val y = spots[step].y + (ahead.x - behind.x) / length * half
                if (side == 1 && index == 0) ribbon.moveTo(x, y) else ribbon.lineTo(x, y)
            }
        }
        ribbon.close()
        light.shader = LinearGradient(nose.x, nose.y, tail.x, tail.y,
            intArrayOf(0xF2C8FFF4.toInt(), 0xCC4FE3CF.toInt(), 0x8056B9FF.toInt(), 0x00FF9B7E),
            floatArrayOf(0f, 0.25f, 0.6f, 1f), Shader.TileMode.CLAMP)
        canvas.drawPath(ribbon, light)
    }

    private companion object { const val RIBBON = 16 }
}
