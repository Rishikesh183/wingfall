package app.wingfall

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val PLANNER_MAX_TOKENS = 512
internal const val AGENT_MAX_TOKENS = 1024
internal const val DRAW_MAX_TOKENS = 4096
internal const val PHONE_DRAW_MAX_TOKENS = 1536

/** Any turn that can use tools may end in a drawing, which is by far the longest reply. */
internal fun outputBudget(turn: AgentTurn?, phone: Boolean = false) = when {
    turn == null -> PLANNER_MAX_TOKENS
    turn.standalone -> AGENT_MAX_TOKENS
    else -> if (phone) PHONE_DRAW_MAX_TOKENS else DRAW_MAX_TOKENS
}

private const val SHORT_WAIT_MS = 30_000
private const val LONG_WAIT_MS = 120_000

/**
 * A first turn may have to wake a model up, and a drawing takes long to write. Once a task is
 * moving through ordinary screens, giving up early leaves time to look again and retry.
 */
internal fun plannerDeadlineMs(turn: AgentTurn?): Int {
    if (turn == null || turn.standalone) return SHORT_WAIT_MS
    val moving = turn.progressed && turn.screen?.items?.none { it.canvas } == true
    return if (moving) SHORT_WAIT_MS else LONG_WAIT_MS
}

/**
 * Mobile networks and Tailscale can drop a quiet connection without telling the phone, so the
 * first request after a pause may fail for no good reason. Asking a model twice does no harm.
 */
internal inline fun <T> onceMoreOnFreshSocket(canRetry: () -> Boolean, evict: () -> Unit, attempt: () -> T): T {
    try {
        return attempt()
    } catch (dropped: IOException) {
        if (!canRetry()) throw dropped
    }
    evict()
    return attempt()
}

internal data class PlannerUsage(val promptTokens: Int, val completionTokens: Int)

internal data class ModelCatalog(val models: List<ListedModel> = emptyList(), val error: PlannerError? = null)

internal class PlannerResult(
    val steps: List<ControlStep> = emptyList(), val usage: PlannerUsage? = null, val error: PlannerError? = null,
    val action: AgentAction? = null, val retryAfterMs: Long? = null, val note: String? = null
) {
    constructor(reply: AgentReply, usage: PlannerUsage? = null) : this(usage = usage, action = reply.action, note = reply.note)
}

/** One request to one model. It can be sent once and stopped from any thread. */
internal class PlannerClient(private val config: PlannerConfig, private val shared: ModelTransport? = null) {
    private val transport = shared ?: ModelTransport()
    private val used = AtomicBoolean()
    /** Why the request was given up. Set before the connection closes, so it wins over the resulting I/O error. */
    private val givenUp = AtomicReference<PlannerError?>()
    private val call = AtomicReference<Call?>()
    private val onPhone = if (config.phone) Job() else null
    private val chatGpt = config.provider == ModelProvider.CHATGPT

    fun cancel() = giveUp(PlannerError.CANCELLED) {
        // Closing a secure connection writes to the network, which the main thread may not do.
        Dispatchers.IO.asExecutor().execute(it)
    }

    private fun giveUp(why: PlannerError, run: (Runnable) -> Unit) {
        if (!givenUp.compareAndSet(null, why)) return
        onPhone?.cancel()
        call.get()?.let { open -> run(Runnable(open::cancel)) }
    }

    // --- what can be asked

    /** A few known steps for a single request. */
    fun plan(goal: String, labels: List<String> = emptyList()): PlannerResult {
        val shown = labels.toList()
        val problem = unusable() ?: plannerInputError(goal, shown)
        return if (problem != null) PlannerResult(error = problem) else ask(goal, shown, null, null)
    }

    /** The next action of a running task. [delta] sees the reply while it is being written. */
    fun next(turn: AgentTurn, delta: ((String) -> Unit)? = null): PlannerResult {
        unusable()?.let { return PlannerResult(error = it) }
        val allowed = if (turn.scope == null) validAgentGoal(turn.goal)
            else validTaskGoal(turn.goal) && turn.scope == scopedTask(turn.goal) && turn.image == null
        val imageFits = turn.image == null || turn.screen != null && config.supportsVision
        return if (allowed && imageFits) ask(turn.goal, emptyList(), turn, delta) else PlannerResult(error = PlannerError.REFUSED)
    }

    /** Live talk: hands over words as the model writes them. Null means it finished normally. */
    fun talk(history: List<TalkHistory.Line>, said: String, screen: TalkScreen?, words: (String) -> Unit): PlannerError? {
        unusable()?.let { return it }
        return within<PlannerError?>(SHORT_WAIT_MS, { it }) {
            if (onPhone != null) phoneTalk(transport, onPhone, talkPrompt(history, said, screen), words)
            else post(requireNotNull(config.endpoint), talkBody(config, history, said, screen), streaming = true) {
                if (chatGpt || it.isEventStream()) readTalkStream(it.body.byteStream(), words)
                else words(wholeTalkReply(it.bytes(MAX_REPLY).decodeToString()))
            }
            null
        }
    }

    fun listModels(): ModelCatalog {
        val address = config.modelsEndpoint
        if (address == null || !used.compareAndSet(false, true)) return ModelCatalog(error = PlannerError.INVALID_INPUT)
        return within(SHORT_WAIT_MS, { ModelCatalog(error = it) }) {
            val request = request(address, streaming = false)
            if (config.provider == ModelProvider.ANTHROPIC) request.header("anthropic-version", "2023-06-01")
            fetch(request.build()) {
                val reply = it.bytes(MAX_CATALOG)
                ModelCatalog(if (chatGpt) chatGptCatalog(reply)
                    else parseModelIds(reply, config.provider).map { id -> ListedModel(id, id) })
            }
        }
    }

    // --- sending it

    private fun unusable() = givenUp.get() ?:
        if (used.compareAndSet(false, true) && config.isValid) null else PlannerError.INVALID_INPUT

    private fun ask(goal: String, labels: List<String>, turn: AgentTurn?, delta: ((String) -> Unit)?) =
        within(plannerDeadlineMs(turn), { PlannerResult(error = it) }) {
            try {
                if (onPhone != null) phonePlan(transport, onPhone, goal, labels, turn, delta)
                else askServer(goal, labels, turn, delta)
            } catch (failure: ProviderFailure) {
                // The task paces its next try by the wait the server asked for.
                PlannerResult(error = failure.reason, retryAfterMs = failure.retryAfterMs)
            }
        }

    private fun askServer(goal: String, labels: List<String>, turn: AgentTurn?, delta: ((String) -> Unit)?): PlannerResult {
        val body = plannerBody(config.model, goal, labels, config.noThinking, config.provider, turn, config.effort)
        val most = when {
            turn == null -> 24
            turn.image == null -> 64
            else -> 768
        }
        if (body.size > most * 1024) return PlannerResult(error = PlannerError.INPUT_LIMIT)
        val agent = turn != null
        val signedIn = config.account != null
        val result = post(requireNotNull(config.endpoint), body, streaming = agent || chatGpt) {
            when {
                chatGpt -> chatGptReply(it.body.byteStream(), goal, labels, agent, delta)
                agent && it.isEventStream() -> agentStream(it.body.byteStream(), signedIn, delta)
                else -> {
                    // Some servers ignore the wish for a stream.
                    val reply = it.bytes(MAX_REPLY)
                    parsePlannerReply(reply, reply.size, goal, labels, agent, signedIn)
                }
            }
        }
        return if (agent) result else result.checkedFor(goal, labels)
    }

    /** Runs [work] with a time limit, and turns every way it can go wrong into a [failed] result. */
    private fun <T> within(limitMs: Int, failed: (PlannerError) -> T, work: () -> T): T {
        givenUp.get()?.let { return failed(it) }
        if (!transport.begin(this)) return failed(PlannerError.CANCELLED)
        val alarm = clock.schedule({ giveUp(PlannerError.TIMEOUT, Runnable::run) }, limitMs.toLong(), MILLISECONDS)
        val result = try {
            work()
        } catch (problem: Exception) {
            failed(when (problem) {
                is ProviderFailure -> problem.reason
                is PlanPermissionMissing -> PlannerError.SIGN_IN
                is SocketTimeoutException -> PlannerError.TIMEOUT
                is IOException -> PlannerError.NETWORK
                else -> PlannerError.INVALID_REPLY
            })
        } finally {
            alarm.cancel(false)
            call.set(null)
            transport.end(this)
            if (shared == null) transport.close()
        }
        // A reply that came in just as the user pressed stop doesn't count.
        return givenUp.get()?.let(failed) ?: result
    }

    private fun bearer(): String = config.account?.bearer { address, form ->
        val renew = Request.Builder().url(address).header("Accept", "application/json").post(form.toRequestBody(FORM)).build()
        fetch(renew) { it.bytes(128 * 1024).decodeToString(throwOnInvalidSequence = true) }
    } ?: config.token

    private fun request(address: URL, streaming: Boolean): Request.Builder {
        val key = bearer()
        val builder = Request.Builder().url(address)
            // Compression would hold a stream back until a block is full.
            .header("Accept-Encoding", "identity")
            .header("Accept", if (streaming) "text/event-stream, application/json" else "application/json")
        return if (key.isEmpty()) builder else builder.header(AUTHORIZATION, "Bearer $key")
    }

    private fun <T> post(address: URL, body: ByteArray, streaming: Boolean, read: (Response) -> T) =
        fetch(request(address, streaming).post(body.toRequestBody(JSON)).build(), read = read)

    private fun <T> fetch(request: Request, mayRenew: Boolean = true, read: (Response) -> T): T {
        val response = onceMoreOnFreshSocket({ givenUp.get() == null }, transport::evict) {
            val next = transport.call(request, config.provider)
            call.set(next)
            // Stop may have come between the last check and here.
            stopIfGivenUp()
            next.execute()
        }
        return response.use {
            if (it.code == 200) return@use read(it)
            val sent = request.header(AUTHORIZATION)
            if (it.code == 401 && mayRenew && chatGpt && sent != null && config.account?.rejected(sent) == true) {
                it.close()
                stopIfGivenUp()
                val again = request.newBuilder().header(AUTHORIZATION, "Bearer " + bearer()).build()
                return@use fetch(again, mayRenew = false, read = read)
            }
            throw ProviderFailure(failedResponse(it.code, it.body.byteStream(), config.account != null),
                retryAfterMs(it.header("Retry-After")))
        }
    }

    private fun stopIfGivenUp() {
        givenUp.get()?.let { throw ProviderFailure(it) }
    }

    private fun Response.isEventStream() = body.contentType()?.subtype == "event-stream"

    private fun Response.bytes(limit: Int): ByteArray {
        val all = if (body.contentLength() > limit) null else body.byteStream().boundedBytes(limit) { givenUp.get() != null }
        return all ?: throw ProviderFailure(PlannerError.INVALID_REPLY)
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
        const val MAX_REPLY = 64 * 1024
        const val MAX_CATALOG = 4 * 1024 * 1024
        val JSON = "application/json".toMediaType()
        val FORM = "application/x-www-form-urlencoded".toMediaType()
        val clock = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    }
}
