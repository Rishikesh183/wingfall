package app.wingfall

import android.app.Activity
import android.content.ActivityNotFoundException
import android.os.SystemClock
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.isVisible
import java.util.concurrent.Executors

/**
 * What the home screen can do before Accessibility is on: show a model's answer, or
 * offer to open one of the pages and searches this app already knows how to open.
 */
internal class OfflineAsk(
    private val screen: Activity,
    private val goal: EditText,
    private val status: TextView,
    private val confirm: Button,
    private val busyChanged: (Boolean) -> Unit
) : AutoCloseable {
    private class Asking(val text: String, val session: ModelSession, val stop: () -> Unit)
    private class Offer(val asked: Asking, val task: PhoneTask, val expires: Long)

    private val worker = Executors.newSingleThreadExecutor()
    private var asking: Asking? = null
    private var offer: Offer? = null
    private val open = Runnable(::openOffer)
    private val expire = Runnable { cancel(R.string.preview_expired) }

    init {
        confirm.setOnClickListener { openOffer() }
    }

    fun cancel(reason: Int?) {
        asking?.stop?.invoke()
        clear()
        say(reason?.let(screen::getString).orEmpty())
    }

    /** Another window took over. Nothing half-finished may continue behind it. */
    fun leave() {
        if (asking != null || offer != null) cancel(R.string.model_cancelled)
    }

    override fun close() {
        asking?.stop?.invoke()
        clear()
        worker.shutdownNow()
    }

    private fun clear() {
        asking = null
        offer = null
        status.removeCallbacks(open)
        status.removeCallbacks(expire)
        confirm.isVisible = false
        busyChanged(false)
    }

    private fun say(message: String) {
        status.text = message
        status.isVisible = message.isNotEmpty()
    }

    fun ask() {
        val session = ModelSession.current ?: return
        cancel(null)
        val text = goal.text.toString()
        when {
            !screen.hasWindowFocus() || goal.text.hasAmbiguousFormatting() || !text.isVisibleValue(MAX_GOAL) ->
                return cancel(R.string.model_invalid)
            parseCommand(text) == Command.Stop -> return cancel(R.string.stopped)
            !standaloneMessage(text) -> return cancel(R.string.model_refused)
        }
        val turn = AgentTurn(text, null, emptyList(), emptyList(), standalone = true)
        val run: () -> PlannerResult
        val request: Asking
        if (session.config.isRealtime) {
            if (!session.config.isValid) return cancel(R.string.model_invalid)
            val channel = session.connectRealtime()
            request = Asking(text, session, channel::close)
            run = { channel.use { it.next(turn) } }
        } else {
            val client = session.newRequest()
            request = Asking(text, session, client::cancel)
            run = { client.next(turn) }
        }
        asking = request
        busyChanged(true)
        say(screen.getString(R.string.model_pending, session.config.model))
        worker.execute {
            val result = run()
            screen.runOnUiThread { if (asking === request) finished(request, result) }
        }
    }

    private fun current(request: Asking) = screen.hasWindowFocus() && ModelSession.current === request.session &&
        goal.text.toString() == request.text && !goal.text.hasAmbiguousFormatting()

    private fun finished(request: Asking, result: PlannerResult) {
        clear()
        if (!current(request)) return cancel(R.string.model_cancelled)
        fun withCost(message: String) = screen.getString(R.string.model_with_cost, message,
            request.session.usage(screen, result.usage))
        result.problem()?.let { return say(withCost(screen.getString(it))) }

        val search = (result.action as? AgentAction.Search)?.request
        val decision = search?.agentDecision(request.text)
        val task: PhoneTask? = when (val action = result.action) {
            is AgentAction.Open -> action.knownPage(request.text)
            is AgentAction.Search -> search.takeIf { decision == Decision.DIRECT || decision == Decision.REVIEW }
            else -> null
        }
        if (task != null) return propose(request, task, decision == Decision.DIRECT, ::withCost)
        say(when (val action = result.action) {
            is AgentAction.Answer -> if (isValidAnswer(action, null)) action.text
                else withCost(screen.getString(R.string.model_format))
            AgentAction.Inspect -> screen.getString(R.string.agent_needs_screen)
            AgentAction.Blocked -> screen.getString(R.string.agent_declined)
            else -> withCost(screen.getString(R.string.model_format))
        })
    }

    /** Only a page the user named, from this app's own list. */
    private fun AgentAction.Open.knownPage(text: String): Destination? {
        if (target != null) return null
        return Destination.entries.singleOrNull { page ->
            val names = listOf(page.title) + page.aliases
            (names + page.name).any { it.equals(app, ignoreCase = true) } &&
                names.any(text::mentions)
        }
    }

    private fun propose(request: Asking, task: PhoneTask, clear: Boolean, withCost: (String) -> String) {
        val name = task.displayName(screen)
        say(withCost(if (task is WebSearch) screen.getString(R.string.web_search, name, task.query)
            else screen.getString(R.string.handoff_question, name)))
        offer = Offer(request, task, SystemClock.elapsedRealtime() + Session.LIFETIME_MS)
        busyChanged(true)
        if (clear && screen.quickNavigation) status.postDelayed(open, SEARCH_PREVIEW_MS)
        else {
            confirm.text = screen.getString(R.string.model_open, name)
            confirm.isVisible = true
            status.postDelayed(expire, Session.LIFETIME_MS)
        }
    }

    private fun openOffer() {
        val chosen = offer ?: return
        clear()
        if (!current(chosen.asked) || SystemClock.elapsedRealtime() >= chosen.expires) return cancel(R.string.preview_expired)
        say(try {
            screen.startActivity(chosen.task.intent(screen))
            screen.getString(R.string.handoff_result)
        } catch (_: ActivityNotFoundException) {
            screen.getString(R.string.handoff_unavailable, chosen.task.displayName(screen))
        } catch (_: SecurityException) {
            screen.getString(R.string.handoff_blocked)
        })
    }
}
