package app.wingfall

import android.content.Context
import java.math.BigDecimal
import java.math.RoundingMode.HALF_UP

/** What a provider charges, in US dollars for a million tokens. The user types these in. */
internal data class TokenRates(val input: BigDecimal, val output: BigDecimal) {
    /** A price to expect for a typical small request, with the limits on how long a reply may get. */
    fun estimate(context: Context) = context.getString(R.string.model_estimate, price(PlannerUsage(1000, 250)),
        PLANNER_MAX_TOKENS, AGENT_MAX_TOKENS, DRAW_MAX_TOKENS)

    fun price(usage: PlannerUsage): String {
        val dollars = (input * BigDecimal(usage.promptTokens) + output * BigDecimal(usage.completionTokens)).movePointLeft(6)
        val shown = when {
            dollars.signum() == 0 -> "0"
            dollars < SMALLEST -> return "< USD ${SMALLEST.toPlainString()}"
            else -> dollars.setScale(6, HALF_UP).stripTrailingZeros().toPlainString()
        }
        return "USD $shown"
    }

    companion object {
        private val SMALLEST = BigDecimal("0.000001")
        private val NUMBER = Regex("""\d{1,7}([.,]\d{1,6})?""")

        fun parse(input: String, output: String): TokenRates? {
            val (first, second) = listOf(input, output).map { text ->
                text.trim().takeIf { it.all { char -> char in "0123456789.," } && NUMBER.matches(it) } ?: return null
            }
            return TokenRates(first.replace(',', '.').toBigDecimal(), second.replace(',', '.').toBigDecimal())
        }
    }
}

/**
 * The model in use, with its open connections and what the user allowed it to see. Choosing
 * another model ends this one, and everything that was allowed ends with it.
 */
internal class ModelSession(
    val config: PlannerConfig, val rates: TokenRates?, private val transport: ModelTransport = ModelTransport()
) {
    private var realtime: RealtimeChannel? = null
    private var prediction: PlannerClient? = null
    private val seesScreen get() = access != ScreenAccess.GOAL

    /** Changes with the permissions, so a conversation can't carry on under different ones. */
    @Volatile var contextId = Any()
        private set

    @Volatile var access = ScreenAccess.GOAL
        set(value) {
            val changed = value != field
            if (changed) {
                contextId = Any()
                VoiceService.revoke(this)
            }
            field = value
        }

    @Volatile var live = false
    @Volatile var opensFreely = false

    @Volatile var earlyPlanning = false
        @Synchronized set(value) {
            field = value && current === this && seesScreen && config.supportsEarlyPlanning
            if (!field) dropPrediction()
        }

    private fun dropPrediction() {
        prediction?.cancel()
        prediction = null
    }

    fun newRequest() = PlannerClient(config, transport)

    /** For asking ahead of time. Only the latest guess is ever worth waiting for. */
    @Synchronized fun predictionClient(): PlannerClient? {
        if (current !== this || !earlyPlanning || !seesScreen) return null
        dropPrediction()
        return newRequest().also { prediction = it }
    }

    @Synchronized fun connectRealtime(): RealtimeChannel {
        check(current === this && config.isValid && config.isRealtime)
        cancelRealtime()
        return RealtimeChannel(config).also { realtime = it }
    }

    @Synchronized fun cancelRealtime() {
        realtime?.close()
        realtime = null
    }

    private fun end() {
        VoiceService.revoke(this)
        earlyPlanning = false
        cancelRealtime()
        transport.close()
    }

    // --- words for the screens

    fun description(context: Context): String = when {
        config.phone -> context.getString(R.string.provider_phone)
        config.account == null -> context.getString(R.string.control_model_ready, config.model, config.baseUrl)
        else -> "${context.getString(config.provider.title)} · ${config.model}"
    }

    /** For models that are not billed by the token. */
    private fun plan() = when (config.provider) {
        ModelProvider.PHONE -> R.string.phone_usage
        ModelProvider.CHATGPT -> R.string.chatgpt_usage
        else -> null
    }

    fun quote(context: Context): String =
        plan()?.let(context::getString) ?: rates?.estimate(context) ?: context.getString(R.string.model_unknown)

    fun usage(context: Context, usage: PlannerUsage?): String {
        plan()?.let { return context.getString(it) }
        if (usage == null) return context.getString(R.string.model_no_usage)
        val cost = rates?.let { context.getString(R.string.model_cost_result, it.price(usage)) }
            ?: context.getString(R.string.model_unknown)
        return context.getString(R.string.model_usage, usage.promptTokens, usage.completionTokens, cost)
    }

    companion object {
        @Volatile var current: ModelSession? = null
            @Synchronized set(value) {
                val old = field
                if (old === value) return
                field = value
                old?.end()
            }
    }
}

/** What to tell the user, or null if the model gave something to act on. */
internal fun PlannerResult.problem(): Int? = when {
    error != null -> error.message
    steps.isEmpty() && action == null -> R.string.model_declined
    else -> null
}
