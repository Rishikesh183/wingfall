package app.wingfall

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME

/** Every way a request can end badly. Each has its own explanation for the user. */
internal enum class PlannerError(val message: Int) {
    INVALID_INPUT(R.string.model_invalid),
    REFUSED(R.string.model_refused),
    CANCELLED(R.string.model_cancelled),
    TIMEOUT(R.string.model_timeout),
    NETWORK(R.string.model_connection),
    HTTP(R.string.model_http),
    INVALID_REPLY(R.string.model_format),
    PHONE_UNAVAILABLE(R.string.phone_unavailable),
    SIGN_IN(R.string.sign_in_again),
    KEY(R.string.model_key_invalid),
    LIMIT(R.string.sign_in_limit),
    TEMPORARY(R.string.model_busy),
    RESTRICTED(R.string.model_restricted),
    PROVIDER_REFUSED(R.string.model_provider_refused),
    INPUT_LIMIT(R.string.model_input_limit),
    OUTPUT_LIMIT(R.string.model_output_limit)
}

internal class ProviderFailure(val reason: PlannerError, val retryAfterMs: Long? = null) : IllegalStateException()

private val knownCodes = mapOf(
    PlannerError.LIMIT to setOf("rate_limit_exceeded", "insufficient_quota", "subscription_sharing_usage_limit_exceeded"),
    PlannerError.TEMPORARY to setOf("server_error", "overloaded_error", "subscription_sharing_usage_unavailable",
        "subscription_sharing_user_unavailable"),
    PlannerError.SIGN_IN to setOf("invalid_grant", "invalid_refresh_token", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused", "subscription_sharing_invalid_user"),
    PlannerError.RESTRICTED to setOf("subscription_sharing_user_not_eligible", "subscription_sharing_route_not_supported",
        "subscription_sharing_unsupported_capability", "chatpass_v2_scope_not_authorized",
        "chatpass_v2_invalid_authorization_context"),
    PlannerError.INPUT_LIMIT to setOf("context_length_exceeded", "input_too_long", "prompt_too_long"),
    PlannerError.OUTPUT_LIMIT to setOf("length", "max_output_tokens"),
    PlannerError.PROVIDER_REFUSED to setOf("content_filter", "content_policy_violation")
).flatMap { (error, codes) -> codes.map { it to error } }.toMap()

/** [account] is true when the user signed in, so a rejected login is not described as a bad key. */
internal fun providerError(status: Int, code: String?, account: Boolean, budgetReason: String? = null): PlannerError {
    // OpenRouter uses "payment required" for three quite different situations.
    if (status == 402) return when (budgetReason) {
        "weight_exceeds_budget" -> PlannerError.INPUT_LIMIT
        "in_flight_budget_exhausted" -> PlannerError.TEMPORARY
        else -> PlannerError.LIMIT
    }
    return knownCodes[code] ?: when (status) {
        401 -> if (account) PlannerError.SIGN_IN else PlannerError.KEY
        403 -> PlannerError.RESTRICTED
        413 -> PlannerError.INPUT_LIMIT
        429 -> PlannerError.LIMIT
        408, 504 -> PlannerError.TIMEOUT
        500, 502, 503, 529 -> PlannerError.TEMPORARY
        else -> PlannerError.HTTP
    }
}

/** An "error" object found inside a reply that was otherwise delivered. Its code may be a status number. */
internal fun reportedFailure(error: org.json.JSONObject, account: Boolean): ProviderFailure {
    val code = error.opt("code")?.toString()
    val reason = error.optJSONObject("metadata")?.optString("reason")
    return ProviderFailure(providerError(code?.toIntOrNull() ?: 200, code, account, reason))
}

/** Works out what a failed response means. The server's own wording is never shown or acted on. */
internal fun failedResponse(status: Int, body: InputStream?, account: Boolean): PlannerError {
    val reply = runCatching {
        body?.use { it.boundedBytes(16 * 1024) }?.let { checkedObject(it.decodeToString(throwOnInvalidSequence = true)) }
    }.getOrNull()
    val error = reply?.optJSONObject("error")
    // OAuth servers send {"error": "code"} instead of an object.
    val code = if (error == null) reply?.opt("error") as? String else error.optString("code")
    return providerError(status, code, account, error?.optJSONObject("metadata")?.optString("reason"))
}

internal fun HttpURLConnection.providerError(account: Boolean) = failedResponse(responseCode, errorStream, account)

/** The wait asked for by a Retry-After header: seconds, or a date. Null for anything unreasonable. */
internal fun retryAfterMs(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val text = value?.trim().orEmpty()
    if (text.length !in 1..64) return null
    val seconds = text.toDoubleOrNull()
    if (seconds != null) return if (seconds in 0.0..86_400.0) (seconds * 1000).toLong() else null
    return try {
        maxOf(0L, ZonedDateTime.parse(text, RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs)
    } catch (_: DateTimeException) {
        null
    }
}

/** Everything in the stream, or null if it is longer than [limit] or [cancelled] while reading. */
internal fun InputStream.boundedBytes(limit: Int, cancelled: () -> Boolean = { false }): ByteArray? {
    val all = ByteArrayOutputStream()
    val part = ByteArray(8 * 1024)
    while (true) {
        if (cancelled()) return null
        val size = read(part)
        if (size < 0) return all.toByteArray()
        if (all.size() + size > limit) return null
        all.write(part, 0, size)
    }
}
