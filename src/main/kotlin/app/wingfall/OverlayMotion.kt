package app.wingfall

import android.animation.ValueAnimator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Runs a short movement in a window that floats over other apps. Some phones stop
 * sending display frames once our last screen is in the background, and a tap waits
 * for its movement to land, so this keeps time with a plain main-thread timer.
 */
internal class OverlayMotion(private val lengthMs: Long, private val step: OverlayMotion.(Float) -> Unit) {
    private val clock = Handler(Looper.getMainLooper())
    private var beganAt = -1L
    private val beat = object : Runnable {
        override fun run() {
            if (beganAt < 0) return
            val length = lengthMs * speed()
            val done = if (length < 1f) 1f else ((SystemClock.uptimeMillis() - beganAt) / length).coerceIn(0f, 1f)
            if (done >= 1f) beganAt = -1L
            step(done)
            if (beganAt >= 0) clock.postDelayed(this, FRAME_MS)
        }
    }

    // Follow the system's animation speed, including "off".
    private fun speed() = when {
        !ValueAnimator.areAnimatorsEnabled() -> 0f
        Build.VERSION.SDK_INT >= 33 -> ValueAnimator.getDurationScale()
        else -> 1f
    }

    fun start() {
        check(beganAt < 0)
        beganAt = SystemClock.uptimeMillis()
        clock.post(beat)
    }

    fun cancel() {
        beganAt = -1L
        clock.removeCallbacks(beat)
    }

    private companion object { const val FRAME_MS = 8L }
}
