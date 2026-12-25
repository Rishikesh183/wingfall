package app.wingfall

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Rect
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.doOnLayout
import androidx.core.view.isGone
import java.util.concurrent.Executors

internal fun EditText.onEdit(changed: () -> Unit) = addTextChangedListener(object : TextWatcher {
    override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
    override fun afterTextChanged(text: Editable?) = changed()
})

/**
 * Choosing the model. This holds what its pages share: the list of providers here,
 * a form for keys and servers in [ModelForm], and signed-in accounts in [AccountPages].
 */
class ModelSettings : Activity() {
    internal val views by lazy { ControlViews(this) }
    internal val worker = Executors.newSingleThreadExecutor()
    internal val savedChat get() = (application as WingfallApp).chat
    private val accounts by lazy { AccountPages(this) }
    private var lookup: PlannerClient? = null
    private var picker: AlertDialog? = null
    internal var resumed = false
        private set

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ControlService.connected?.hide()
        prepareDriftWindow(credentials = true)
        val session = ModelSession.current
        val account = session?.config?.account
        when {
            session == null -> showProviders()
            account == null -> showForm(session.config.provider, session)
            else -> accounts.show(account, session.config.model)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        accounts.returned()
    }

    override fun onPause() {
        resumed = false
        cancelLookup()
        picker?.dismiss()
        super.onPause()
    }

    override fun onDestroy() {
        accounts.cancelLogin()
        worker.shutdown()
        super.onDestroy()
    }

    // --- shared by the pages

    internal fun use(session: ModelSession) {
        choose(session)
        finish()
    }

    /** Forgets the model along with what it was allowed to see. */
    internal fun forgetModel() {
        agentScreenAccess = false
        choose(null)
    }

    private fun choose(session: ModelSession?) {
        ModelSession.current = session
        if (!savedChat.select(session?.config)) {
            Toast.makeText(this, R.string.chat_session_only, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Fetches the list of models, with [button] turning into a stop button meanwhile. A shared
     * [connection] is closed if the answer comes too late to matter.
     */
    internal fun lookUp(button: Button, config: PlannerConfig, connection: ModelTransport? = null, show: (ModelCatalog) -> Unit) {
        val client = PlannerClient(config, connection)
        lookup = client
        button.setText(R.string.model_list_stop)
        worker.execute {
            val catalog = client.listModels()
            runOnUiThread {
                if (lookup !== client) connection?.close()
                else {
                    cancelLookup()
                    show(catalog)
                }
            }
        }
    }

    /** True if there was something to cancel. */
    internal fun cancelLookup(): Boolean {
        val running = lookup ?: return false
        lookup = null
        running.cancel()
        findViewById<Button>(R.id.model_list)?.setText(R.string.model_list)
        return true
    }

    internal fun pickModel(models: List<ListedModel>, onDismiss: () -> Unit = {}, picked: (ListedModel) -> Unit) = with(views) {
        val rows = ArrayAdapter(this@ModelSettings, android.R.layout.simple_list_item_1, models.toMutableList())
        val filter = field(R.string.model_filter, R.id.model_filter)
        filter.onEdit {
            val part = filter.text.toString()
            rows.clear()
            rows.addAll(models.filter { part.lowercase() in it.name.lowercase() || part.lowercase() in it.id.lowercase() })
        }
        val nothing = label(R.string.model_no_match).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(20))
        }
        val list = ListView(this@ModelSettings).apply {
            adapter = rows
            filterTouchesWhenObscured = true
            setOnItemClickListener { _, _, row, _ ->
                rows.getItem(row)?.let(picked)
                picker?.dismiss()
            }
        }
        val content = column().apply {
            setPadding(dp(20), dp(22), dp(20), 0)
            line(title(R.string.model_title, 23), 0)
            line(filter, 16)
            line(nothing)
            line(list)
        }
        list.emptyView = nothing
        val dialog = AlertDialog.Builder(this@ModelSettings).setView(content)
            .setNegativeButton(android.R.string.cancel, null).create()
        dialog.window?.run {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setBackgroundDrawable(shape(card, 26))
        }
        dialog.setOnDismissListener {
            picker = null
            onDismiss()
        }
        picker = dialog
        dialog.show()
    }

    /** Lets [heading] fold [body] away, starting folded. */
    internal fun foldable(heading: TextView, body: View) {
        val icon = heading.compoundDrawablesRelative[0]
        fun fold(away: Boolean) {
            body.isGone = away
            heading.stateDescription = getString(if (away) R.string.model_collapsed else R.string.model_expanded)
            val arrow = views.icon(if (away) R.drawable.model_expand else R.drawable.model_collapse, views.muted)
            arrow?.setBounds(0, 0, arrow.intrinsicWidth, arrow.intrinsicHeight)
            heading.setCompoundDrawablesRelative(icon, null, arrow, null)
        }
        fold(true)
        heading.setOnClickListener {
            fold(!body.isGone)
            // Bring what just opened into view, together with its heading.
            if (!body.isGone) body.doOnLayout {
                val bar = it.rootWindowInsets.getInsets(WindowInsets.Type.systemBars()).bottom
                it.requestRectangleOnScreen(Rect(0, -heading.height, it.width, it.height + bar + views.dp(12)))
            }
        }
    }

    // --- the pages

    internal fun showForm(provider: ModelProvider, previous: ModelSession?) = ModelForm(this, provider, previous).show()

    internal fun showProviders(problem: Int? = null): Unit = with(views) {
        cancelLookup()
        setContentView(page {
            header(R.string.model_title) { finish() }
            if (problem != null) line(label(problem, 15, rose))

            section(R.string.sign_in_title)
            line(option(R.string.sign_in_chatgpt, R.string.sign_in_plan, R.drawable.model_chat,
                R.drawable.model_external, R.id.login_chatgpt).opens { accounts.openChatGpt() }, 12)
            if (accounts.registered) {
                line(button(R.string.sign_in_another).opens { accounts.signIn(ModelProvider.CHATGPT, newAccount = true) })
            }
            line(option(R.string.sign_in_openrouter, R.string.sign_in_credits, R.drawable.model_route,
                R.drawable.model_external, R.id.login_openrouter).opens { accounts.signIn(ModelProvider.OPENROUTER) })

            section(R.string.laptop_section)
            line(if (tailscaleOn()) option(R.string.provider_laptop, R.string.laptop_detail, R.drawable.model_server,
                R.drawable.model_next).opens { showForm(ModelProvider.LAPTOP, null) }
            else label(R.string.laptop_needs_tailscale, 14), 12)

            section(R.string.model_other_options)
            line(option(R.string.provider_phone, R.string.model_on_phone, R.drawable.model_device,
                R.drawable.model_next).opens { showForm(ModelProvider.PHONE, null) }, 12)
            providerGroup(option(R.string.model_key_choice, R.string.model_key_options, R.drawable.model_key,
                R.drawable.model_expand, R.id.model_keys),
                ModelProvider.entries.filter { it.requiresKey && it != ModelProvider.LAPTOP })
            providerGroup(option(R.string.model_server, R.string.model_server_hint, R.drawable.model_server,
                R.drawable.model_expand, R.id.model_servers),
                ModelProvider.entries.filter { it.selfHosted })
            line(label(R.string.model_disclosure, 14).apply { gravity = Gravity.CENTER }, 20)
        })
    }

    private fun LinearLayout.providerGroup(heading: TextView, providers: List<ModelProvider>) = with(views) {
        val choices = column()
        for (provider in providers) {
            val choice = button(provider.title).opens { showForm(provider, null) }
            if (provider == ModelProvider.CUSTOM) choice.id = R.id.model_custom
            choice.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            choice.setPadding(dp(if (compact) 44 else 54), dp(10), dp(16), dp(10))
            choice.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.model_next, 0)
            choices.line(choice, 4)
        }
        foldable(heading, choices)
        line(heading)
        line(choices, 0)
    }
}

internal fun <T : View> T.opens(action: () -> Unit): T = apply { setOnClickListener { action() } }
