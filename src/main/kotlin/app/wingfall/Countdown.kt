package app.wingfall

import java.util.Locale

/** A timer that stores when it ends, not how many ticks it saw, so a slow screen cannot stretch it. */
internal class Countdown(seconds: Int, now: Long) {
    private val length = seconds.also { require(it in 1..DAY) } * 1000L
    /** When the timer ends, or null while it is paused. */
    private var end: Long? = now + length
    private var left = length

    val paused get() = end == null

    fun milliseconds(now: Long): Long = end?.let { (it - now).coerceIn(0, left) } ?: left

    fun toggle(now: Long) {
        left = milliseconds(now)
        end = if (paused && left > 0) now + left else null
    }

    private companion object {
        const val DAY = 24 * 60 * 60
    }
}

internal fun durationLabel(seconds: Int): String {
    val hours = seconds / 3600
    val clock = "%02d:%02d".format(Locale.ROOT, seconds % 3600 / 60, seconds % 60)
    return if (hours == 0) clock else "$hours:$clock"
}

/** The command that starts this timer again, written with the largest whole unit. */
internal fun Command.Timer.example(): String = when {
    seconds % 3600 == 0 -> "Timer ${seconds / 3600} h"
    seconds % 60 == 0 -> "Timer ${seconds / 60} min"
    else -> "Timer $seconds s"
}
