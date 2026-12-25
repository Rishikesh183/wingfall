package app.wingfall

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.isGone
import java.net.SocketTimeoutException

/** Signing in with the browser, and the page of an account that is signed in. */
internal class AccountPages(private val host: ModelSettings) {
    private val views = host.views
    private val notes get() = host.getSharedPreferences("model_registration", Context.MODE_PRIVATE)
    private val keepAlive by lazy { Intent(host, SignInService::class.java) }
    private var login: ProviderLogin? = null
    @Volatile private var browser: BrowserSignIn? = null
    /** Waits until the user is back from the browser. */
    private var onReturn: (() -> Unit)? = null

    /** True once this phone has signed in to ChatGPT, or tried to. */
    val registered get() = notes.contains("client") || notes.contains("pending_client")

    fun openChatGpt() {
        val saved = host.savedChat.config
        val account = saved?.account
        if (account == null) signIn(ModelProvider.CHATGPT) else show(account, saved.model)
    }

    fun returned() {
        val next = onReturn ?: return
        onReturn = null
        next()
    }

    // --- signing in

    fun cancelLogin() {
        if (login == null) return
        login = null
        browser?.close()
        browser = null
        host.stopService(keepAlive)
    }

    private fun failed(why: Int) {
        cancelLogin()
        host.showProviders(why)
    }

    fun signIn(provider: ModelProvider, newAccount: Boolean = false): Unit = with(views) {
        val attempt = ProviderLogin(provider, host, newAccount)
        login = attempt
        fun stop() {
            cancelLogin()
            host.showProviders()
        }
        host.setContentView(page {
            header(provider.title, ::stop)
            line(label(R.string.sign_in_waiting), 24)
            line(button(android.R.string.cancel, R.id.login_cancel).opens(::stop))
        })
        host.worker.execute {
            var account: ProviderAccount? = null
            val problem = try {
                account = throughBrowser(attempt)
                if (account == null) R.string.sign_in_denied else null
            } catch (failure: Exception) {
                when (failure) {
                    is ProviderFailure -> failure.reason.message
                    is PlanPermissionMissing -> R.string.sign_in_scope
                    is SocketTimeoutException -> R.string.sign_in_timeout
                    else -> R.string.sign_in_failed
                }
            }
            host.runOnUiThread {
                if (login === attempt) {
                    cancelLogin()
                    if (problem != null) host.showProviders(problem)
                    else account?.let {
                        attempt.rememberRegistration()
                        show(it, null)
                    }
                }
            }
        }
    }

    /** Waits for the user on the worker thread. Null means that they said no, or left. */
    private fun throughBrowser(attempt: ProviderLogin): ProviderAccount? = BrowserSignIn(attempt.provider).use { waiting ->
        val page = attempt.authorize(waiting.callback)
        host.runOnUiThread { openBrowser(attempt, waiting, page) }
        val answer = waiting.await(attempt.state, host.getString(R.string.sign_in_return))
        waiting.close()
        if (answer == null || browser !== waiting) null else attempt.exchange(waiting.callback, answer)
    }

    private fun openBrowser(attempt: ProviderLogin, waiting: BrowserSignIn, page: Uri) {
        if (login !== attempt || !host.resumed) return waiting.close()
        browser = waiting
        try {
            // Without this Android may stop listening while the browser is in front.
            host.startForegroundService(keepAlive)
            host.startActivity(Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: RuntimeException) {
            failed(R.string.sign_in_failed)
        }
    }

    // --- signed in

    /** [model] is the one in use, or null right after signing in, when one has to be chosen. */
    fun show(account: ProviderAccount, model: String?): Unit = with(views) {
        val chat = account.provider == ModelProvider.CHATGPT
        val ready = model ?: host.getString(R.string.sign_in_ready)
        val status = label(size = 16, color = mint).apply {
            id = R.id.model_status
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = ready
        }
        val again = button(if (chat) R.string.sign_in_chatgpt else R.string.sign_in_openrouter,
            if (chat) R.id.login_chatgpt else R.id.login_openrouter).opens {
            host.cancelLookup()
            signIn(account.provider)
        }
        again.isGone = true
        val list = button(R.string.model_list, R.id.model_list, mint)
        list.opens { if (!host.cancelLookup()) chooseModel(account, list, status, ready, again) }

        host.setContentView(page {
            header(account.provider.title) { host.finish() }
            line(label(if (chat) R.string.chatgpt_usage else R.string.openrouter_usage), 24)
            line(panel {
                line(status, 0)
                line(again)
                line(list, 14)
                val saved = host.savedChat.config?.takeIf { chat && it.account === account }
                if (saved != null && ModelSession.current?.config?.account !== account) {
                    line(button(R.string.chat_resume).opens {
                        host.cancelLookup()
                        host.use(ModelSession(saved, null))
                    })
                }
            }, 18)
            line(button(R.string.sign_in_manage).opens {
                val page = if (chat) "https://chatgpt.com/settings/usage" else "https://openrouter.ai/settings/keys"
                try {
                    host.startActivity(Intent(Intent.ACTION_VIEW, page.toUri()))
                } catch (_: ActivityNotFoundException) {
                    status.text = page
                }
            }, 16)
            line(button(R.string.model_change, R.id.model_provider).opens { host.showProviders() })
            line(button(R.string.sign_in_out, R.id.model_reset, rose).opens { signOut(account) })
        })
        if (model == null) {
            onReturn = { if (chat && !notes.getBoolean("welcomed", false)) welcome(list) else list.performClick() }
            if (host.resumed) returned()
        }
    }

    private fun welcome(list: View) {
        notes.edit { putBoolean("welcomed", true) }
        AlertDialog.Builder(host).setTitle(R.string.provider_chatgpt).setMessage(R.string.chatgpt_welcome)
            .setPositiveButton(android.R.string.ok) { _, _ -> list.performClick() }.show()
    }

    private fun chooseModel(
        account: ProviderAccount, list: Button, status: TextView, ready: String, again: View
    ) {
        fun config(id: String, effort: String? = null) =
            PlannerConfig(account.provider.url, id, provider = account.provider, account = account, effort = effort)
        // The first request to the chosen model goes over the connection that fetched the list.
        val connection = ModelTransport()
        host.lookUp(list, config(""), connection) { catalog ->
            val found = catalog.models.isNotEmpty()
            again.isGone = catalog.error != PlannerError.SIGN_IN
            status.setTextColor(if (found) views.mint else views.rose)
            if (!found) {
                status.setText(catalog.error?.message ?: R.string.sign_in_no_models)
                return@lookUp connection.close()
            }
            status.text = ready
            var taken = false
            host.pickModel(catalog.models, onDismiss = { if (!taken) connection.close() }) { chosen ->
                if (!taken) {
                    taken = true
                    host.use(ModelSession(config(chosen.id, chosen.effort), null, connection))
                }
            }
        }
    }

    private fun signOut(account: ProviderAccount) {
        host.cancelLookup()
        host.savedChat.forget(account)
        if (ModelSession.current?.config?.account === account) host.forgetModel()
        host.worker.execute {
            val outcome = try {
                account.signOut()
                if (account.provider == ModelProvider.CHATGPT) R.string.sign_in_signed_out else R.string.openrouter_signed_out
            } catch (_: Exception) {
                R.string.sign_in_revoke_failed
            }
            host.runOnUiThread { Toast.makeText(host.applicationContext, outcome, Toast.LENGTH_LONG).show() }
        }
        host.showProviders()
    }
}
