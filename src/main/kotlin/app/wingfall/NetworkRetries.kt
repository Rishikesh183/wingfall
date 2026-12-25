package app.wingfall

import kotlin.random.Random

internal const val TRANSPORT_WINDOW_MS = 30_000L
/** Nobody wants to look at a task that stands still for longer than this. */
internal const val RETRY_AFTER_MAX_MS = 20_000L

private val firstPausesMs = doubleArrayOf(700.0, 1_750.0, 4_375.0)

/**
 * How long to wait before a failed request is sent again, or null to give up. Only the request is
 * repeated and never anything on the screen. [attempt] counts from 0, and [elapsedMs] is the time since
 * the first failure.
 */
internal fun transportRetryDelay(
    error: PlannerError?, attempt: Int, retryAfterMs: Long?, elapsedMs: Long, random: Random = Random.Default
): Long? {
    val pause = firstPausesMs.getOrNull(attempt) ?: return null
    val mayPass = when (error) {
        PlannerError.NETWORK, PlannerError.TIMEOUT, PlannerError.TEMPORARY -> true
        // Unless the service says when to come back, the quota is used up, and waiting won't help.
        PlannerError.LIMIT -> retryAfterMs != null
        else -> false
    }
    val asked = retryAfterMs ?: 0
    if (!mayPass || asked > RETRY_AFTER_MAX_MS) return null
    // Not all phones should come back in the same moment.
    val wait = maxOf(asked, (pause * random.nextDouble(0.8, 1.2)).toLong())
    return if (elapsedMs + wait > TRANSPORT_WINDOW_MS) null else wait
}

/** Counts the failed requests of one task. */
internal class NetworkRetries {
    private var used = 0
    private var since = 0L

    fun next(error: PlannerError?, retryAfterMs: Long?, nowMs: Long, random: Random): Long? {
        if (used == 0) since = nowMs
        return transportRetryDelay(error, used, retryAfterMs, nowMs - since, random)?.also { used++ }
    }
}
