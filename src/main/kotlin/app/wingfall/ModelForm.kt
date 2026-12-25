package app.wingfall

import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.isGone
import java.math.BigDecimal

/** The page for a model that needs an address, a key or just a yes, filled in from [previous] if there is one. */
internal class ModelForm(
    private val host: ModelSettings, private val provider: ModelProvider, private val previous: ModelSession?
) {
    private val views = host.views
    private val custom = provider == ModelProvider.CUSTOM
    private val laptop = provider == ModelProvider.LAPTOP

    fun show() = if (provider == ModelProvider.PHONE) showPhone() else showServer()

    private val change = views.button(R.string.model_change, R.id.model_provider).opens { host.showProviders() }
    private val forget = with(views) {
        button(R.string.model_forget, R.id.model_reset).opens {
            host.forgetModel()
            host.finish()
        }.apply {
            setTextColor(rose)
            background = ripple(ink)
            isGone = ModelSession.current == null
        }
    }

    // --- the model inside the phone

    private fun showPhone() = with(views) {
        val status = label(R.string.phone_checking).apply {
            id = R.id.model_status
            announceChanges()
        }
        val use = button(R.string.model_use, R.id.model_apply, mint)
            .opens { host.use(ModelSession(PlannerConfig.phone(), null)) }
        use.isGone = true
        host.setContentView(page {
            header(provider.title) { host.finish() }
            line(label(R.string.phone_disclosure), 24)
            line(status, 20)
            line(use)
            line(change)
            line(forget)
        })
        host.worker.execute {
            val available = phoneModelAvailable()
            host.runOnUiThread {
                // The user may have gone to another page by now.
                if (!host.isDestroyed && host.findViewById<View>(R.id.model_status) === status) {
                    status.setText(if (available) R.string.phone_ready else R.string.phone_unavailable)
                    use.isGone = !available
                }
            }
        }
    }

    // --- a server

    private val address by lazy {
        input(R.string.model_url_hint, R.id.model_url, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            previous?.config?.baseUrl ?: if (laptop) defaultLaptopUrl else provider.url)
    }
    private val name by lazy {
        input(R.string.model_id_hint, R.id.model_id, null, previous?.config?.model ?: when (provider) {
            ModelProvider.LAPTOP -> LAPTOP_DEFAULT_MODEL
            ModelProvider.GROQ -> GROQ_DEFAULT_MODEL
            else -> ""
        })
    }
    private val key by lazy {
        input(R.string.model_key_hint, R.id.model_token,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, previous?.config?.token)
            // Password fields switch to a fixed-width font.
            .apply { typeface = views.font }
    }
    private val priceIn by lazy { price(R.string.model_in, R.id.model_input_rate, previous?.rates?.input) }
    private val priceOut by lazy { price(R.string.model_out, R.id.model_output_rate, previous?.rates?.output) }
    private val noThinking by lazy {
        views.check(R.string.model_no_thinking, R.id.model_short).apply { isChecked = previous?.config?.noThinking == true }
    }
    private val note by lazy {
        views.label(size = 14).apply {
            id = R.id.model_quote
            announceChanges()
        }
    }
    private val limits by lazy { views.label(R.string.laptop_limits_unknown, 14).apply { announceChanges() } }
    private val liveHint by lazy { views.label(size = 14) }

    private fun input(hint: Int, id: Int, type: Int?, value: String?) = views.field(hint, id).apply {
        if (type != null) inputType = type
        setText(value.orEmpty())
    }

    private fun price(hint: Int, id: Int, value: BigDecimal?) = input(hint, id,
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL, value?.toPlainString())

    private fun TextView.announceChanges() { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }

    private fun EditText.complain(message: Int) {
        error = host.getString(message)
        requestFocus()
    }

    private val modelId get() = name.text.toString().trim()
    private val rates get() = TokenRates.parse(priceIn.text.toString(), priceOut.text.toString())
    private val noPrices get() = priceIn.text.isBlank() && priceOut.text.isBlank()

    private fun config() = PlannerConfig(address.text.toString().trim(), modelId, key.text.toString(),
        noThinking.isChecked, provider)

    private fun showPrice() {
        val rates = rates
        note.text = when {
            rates != null -> rates.estimate(host)
            else -> host.getString(if (noPrices) R.string.model_unknown else R.string.model_bad_rates)
        }
    }

    private fun modelChanged() {
        limits.isGone = modelId == "codex"
        val realtime = provider.isRealtime(modelId)
        noThinking.isGone = realtime
        liveHint.setText(when {
            realtime -> R.string.model_live_ready
            custom -> R.string.model_live_server
            else -> R.string.model_live_key
        })
    }

    /** Thinking and prices belong to one model, so another one starts without them. */
    private fun clearModelOptions() {
        host.cancelLookup()
        noThinking.isChecked = false
        priceIn.text.clear()
        priceOut.text.clear()
        showPrice()
    }

    private fun usableServer(config: PlannerConfig): Boolean {
        if (provider.requiresKey && config.token.isEmpty()) {
            key.complain(R.string.model_key_required)
            return false
        }
        val clear = !address.text.hasAmbiguousFormatting() && !key.text.hasAmbiguousFormatting()
        if (clear && config.modelsEndpoint != null) return true
        note.setText(R.string.model_bad_config)
        return false
    }

    private fun listModels(button: Button) {
        if (host.cancelLookup()) return
        val config = config()
        if (!usableServer(config)) return
        host.lookUp(button, config) { catalog ->
            if (catalog.models.isEmpty()) {
                val field = if (catalog.error == PlannerError.KEY && key.isAttachedToWindow) key else name
                field.complain(catalog.error?.message ?: R.string.model_list_failed)
            } else {
                showLimits(config)
                host.pickModel(catalog.models) {
                    name.setText(it.id)
                    name.error = null
                }
            }
        }
    }

    private fun apply() {
        val config = config()
        if (!usableServer(config)) return
        val rates = rates
        when {
            !provider.acceptsPlanner(config.model) -> name.complain(R.string.talk_not_a_planner)
            !config.isValid || name.text.hasAmbiguousFormatting() -> name.complain(R.string.model_bad_id)
            rates == null && !noPrices -> note.setText(R.string.model_bad_rates)
            else -> {
                key.text.clear()
                host.use(ModelSession(config, rates))
            }
        }
    }

    /** How much of the laptop's Claude plan is left. */
    private fun showLimits(config: PlannerConfig) {
        if (!laptop || !config.isValid || config.model == "codex") return
        limits.setText(R.string.laptop_limits_checking)
        host.worker.execute {
            val found = config.claudeLimits()
            host.runOnUiThread {
                if (!host.isDestroyed) limits.text = if (found == null) host.getString(R.string.laptop_limits_unknown)
                    else host.getString(R.string.laptop_limits, found.fiveHourPercent, found.weekPercent)
            }
        }
    }

    private fun showServer() = with(views) {
        modelChanged()
        showPrice()
        address.onEdit {
            // A key is only ever for the server it was typed for.
            key.text.clear()
            clearModelOptions()
        }
        key.onEdit { host.cancelLookup() }
        name.onEdit {
            clearModelOptions()
            modelChanged()
        }
        priceIn.onEdit(::showPrice)
        priceOut.onEdit(::showPrice)

        val options = panel {
            line(title(R.string.model_rates, 16), 0)
            line(label(R.string.model_rate_hint, 14))
            row(priceIn, priceOut, stack = compact)
            if (!provider.requiresKey) line(noThinking, 2)
        }
        val more = button(R.string.drift_options, R.id.model_options)
        host.foldable(more, options)
        val list = button(R.string.model_list, R.id.model_list)
        list.opens { listModels(list) }

        host.setContentView(page {
            header(provider.title) { host.finish() }
            if (provider.editableUrl) {
                section(R.string.model_address)
                line(address)
                line(label(if (laptop) R.string.laptop_url_hint else R.string.model_url_local, 14))
            } else line(label(size = 14).apply { text = provider.url }, 16)
            if (custom || provider.requiresKey) {
                section(if (custom) R.string.model_key else R.string.model_with_key)
                line(key)
                line(label(R.string.model_memory, 14))
            }
            section(R.string.model_identifier)
            line(name)
            if (custom || provider == ModelProvider.OPENAI) line(liveHint, 6)
            if (laptop) line(limits, 6)
            line(list)
            line(note, 12)
            line(button(R.string.model_use, R.id.model_apply, mint).opens(::apply), 16)
            row(change, more, stack = compact)
            line(options, 8)
            line(forget)
        })
        previous?.config?.let(::showLimits)
    }
}
