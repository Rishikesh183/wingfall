package app.wingfall

import java.net.Proxy
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MINUTES
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_MESSAGE = 768 * 1024
private const val MAX_WAITING = 2L * 1024 * 1024
private const val MAX_IMAGE = 656_000
private const val MAX_SCREEN = 65_536

private val thinkingRealtime = Regex("""gpt-realtime-2(\.1)?(-\d{4}-\d{2}-\d{2})?""")

/** These versions think before answering unless told to keep it short. */
internal fun minimalRealtimeReasoning(provider: ModelProvider, model: String) =
    provider == ModelProvider.OPENAI && thinkingRealtime.matches(model)

private fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply { for ((name, value) in fields) put(name, value) }
private fun words() = JSONArray().put("text")

private fun fromUser(text: String, image: String?) = json("type" to "message", "role" to "user", "content" to
    JSONArray().put(json("type" to "input_text", "text" to text)).apply {
        if (image != null) put(json("type" to "input_image", "image_url" to image))
    })

/**
 * An open line to a realtime model. The screen and the words being spoken are sent ahead, so
 * that the question itself is small. On a slow line only the newest of each is ever waiting.
 */
internal class RealtimeChannel(private val config: PlannerConfig) : WebSocketListener(), AutoCloseable {
    /** Something the server keeps under [id] until it is replaced. */
    private class Note(val id: String, val kind: String, val text: String, val image: String? = null)

    private val sender = ScheduledThreadPoolExecutor(1)
    private val lock = Any()

    // Changed only while holding the lock.
    private var line: WebSocket? = null
    private var screen: Note? = null
    private var speech: Note? = null
    private var question: Question? = null
    private var count = 0
    private var updating = false
    @Volatile private var ended: PlannerError? = null

    /** What the server has. Used only by the sender. */
    private val delivered = LinkedHashSet<String>()

    val available get() = ended == null

    init {
        if (config.isValid && config.isRealtime) {
            // Never leave a screen feed running because something forgot to close it.
            sender.schedule({ end(PlannerError.TIMEOUT) }, 5, MINUTES)
            sender.execute { guarded(PlannerError.NETWORK, ::connect) }
        } else end(PlannerError.INVALID_INPUT)
    }

    private inline fun guarded(otherwise: PlannerError, work: () -> Unit) {
        try {
            work()
        } catch (failure: ProviderFailure) {
            end(failure.reason)
        } catch (_: Exception) {
            end(otherwise)
        }
    }

    private fun connect() {
        val server = checkNotNull(config.endpoint).toString().removeSuffix("/chat/completions").toHttpUrl()
        val address = server.newBuilder().addPathSegment("realtime")
            .addQueryParameter("model", config.model.removePrefix("realtime/")).build()
        val request = Request.Builder().url(address)
        if (config.token.isNotEmpty()) request.header("Authorization", "Bearer ${config.token}")
        val http = if (address.isHttps) http else http.newBuilder().proxy(Proxy.NO_PROXY).build()
        synchronized(lock) {
            if (ended != null) return
            line = http.newWebSocket(request.build(), this)
        }
        // We decide when a turn ends, and only ever want text back.
        send("session.update", "session" to json("type" to "realtime", "output_modalities" to words(),
            "audio" to json("input" to json("turn_detection" to JSONObject.NULL)),
            "tools" to JSONArray(), "tool_choice" to "none"))
    }

    // --- keeping the server up to date

    private fun allowed(image: String?) = image == null || config.supportsVision && image.length <= MAX_IMAGE &&
        listOf("jpeg", "png").any { image.startsWith("data:image/$it;base64,") }

    /** Replaces the screen the server knows. Something that may not be sent leaves it with none. */
    fun screen(text: String, image: String?) = synchronized(lock) {
        val old = screen
        if (ended != null || old != null && old.text == text && old.image == image) return
        screen = if (text.length in 1..MAX_SCREEN && allowed(image))
            Note("screen_${++count}", "untrusted_screen", text, image) else null
        update()
    }

    /** Replaces what the user has said so far. */
    fun speech(partial: String) = synchronized(lock) {
        if (ended != null || speech?.text == partial) return
        val shareable = validAgentGoal(partial) && !wantsEmailDraft(partial) && !privateAnswer.containsMatchIn(partial)
        speech = if (shareable) Note("partial_${++count}", "partial_speech", partial) else null
        update()
    }

    /** Call with the lock held. Many changes in a row become one update. */
    private fun update() {
        if (updating || ended != null) return
        updating = true
        sender.execute { guarded(PlannerError.INVALID_INPUT, ::sendChanges) }
    }

    private fun sendChanges() {
        val notes: List<Note>
        val asking: Question?
        synchronized(lock) {
            if (ended != null) return
            updating = false
            notes = listOfNotNull(screen, speech)
            asking = question
        }
        // A note the model is reading right now must stay, even if there is a newer one.
        val needed = notes.map { it.id } + asking?.uses.orEmpty()
        for (id in delivered.filterNot(needed::contains)) {
            send("conversation.item.delete", "item_id" to id)
            delivered -= id
        }
        for (note in notes) if (delivered.add(note.id)) {
            val item = fromUser(json(note.kind to note.text).toString(), note.image).put("id", note.id)
            send("conversation.item.create", "item" to item)
        }
        if (asking != null && !asking.sent) {
            val body = asking.body(notes)
            asking.sent = true
            send("response.create", "response" to body)
        }
    }

    private fun send(type: String, vararg fields: Pair<String, Any?>) {
        val open = synchronized(lock) { line } ?: throw ProviderFailure(PlannerError.NETWORK)
        val message = json("type" to type, *fields).toString()
        if (message.toByteArray().size > MAX_MESSAGE) throw ProviderFailure(PlannerError.INPUT_LIMIT)
        if (ended == null && (open.queueSize() > MAX_WAITING || !open.send(message))) end(PlannerError.NETWORK)
    }

    // --- asking

    /** Waits for the next action. One question at a time. */
    fun next(turn: AgentTurn, delta: ((String) -> Unit)? = null): PlannerResult {
        if (!validAgentGoal(turn.goal) || !allowed(turn.image) || turn.image != null && turn.screen == null) {
            return PlannerResult(error = PlannerError.REFUSED)
        }
        val mine = synchronized(lock) {
            ended?.let { return PlannerResult(error = it) }
            if (question != null) return PlannerResult(error = PlannerError.INVALID_INPUT)
            Question("${++count}", turn, delta).also {
                question = it
                update()
            }
        }
        return try {
            val answer = mine.answer.get(120, SECONDS)
            ended?.let { PlannerResult(error = it) } ?: answer
        } catch (_: TimeoutException) {
            end(PlannerError.TIMEOUT)
            PlannerResult(error = PlannerError.TIMEOUT)
        } catch (_: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            PlannerResult(error = PlannerError.CANCELLED)
        } finally {
            synchronized(lock) {
                question = null
                speech = null
                update()
            }
        }
    }

    private inner class Question(private val id: String, private val turn: AgentTurn, delta: ((String) -> Unit)?) {
        val answer = CompletableFuture<PlannerResult>()
        /** The notes this question refers to. */
        val uses = mutableSetOf<String>()
        @Volatile var sent = false
        private val show = delta
        private val text = StringBuilder()
        private var response: String? = null
        private var item: String? = null
        private var textDone = false

        /**
         * Asks outside the running conversation, so the model sees only what is listed here: a note
         * when it says exactly what we would have sent, and the rest of the turn in full.
         */
        fun body(notes: List<Note>): JSONObject {
            val messages = turn.messages(config.provider)
            val content = messages.getJSONObject(1).get("content")
            var image: String? = null
            val payload = JSONObject(if (content is JSONArray) {
                image = turn.image
                content.getJSONObject(0).getString("text")
            } else content as String)

            val input = JSONArray()
            fun refer(note: Note) {
                uses += note.id
                input.put(json("type" to "item_reference", "id" to note.id))
            }
            notes.firstOrNull { it.kind == "untrusted_screen" }?.let { seen ->
                val now = if (!payload.has("screen")) null
                    else json("app" to payload.get("app"), "screen" to payload.get("screen")).toString()
                if (seen.text == now && seen.image == image) {
                    refer(seen)
                    payload.remove("app")
                    payload.remove("screen")
                    image = null
                }
            }
            val fresh = turn.screen != null && !turn.progressed && !wantsEmailDraft(turn.goal)
            notes.firstOrNull { it.kind == "partial_speech" && fresh && it.text == turn.goal }?.let(::refer)
            input.put(fromUser(payload.toString(), image))

            val body = json("conversation" to "none", "output_modalities" to words(), "metadata" to json("turn" to id),
                "max_output_tokens" to outputBudget(turn), "input" to input,
                "instructions" to messages.getJSONObject(0).getString("content"))
            if (minimalRealtimeReasoning(config.provider, config.model)) body.put("reasoning", json("effort" to "minimal"))
            return body
        }

        /** Events about anything other than this question are passed over. */
        fun hear(type: String, event: JSONObject) {
            if (!sent || answer.isDone) return
            when (type) {
                "response.created" -> {
                    val started = event.getJSONObject("response")
                    if (started.optJSONObject("metadata")?.opt("turn") != id) return
                    require(response == null)
                    response = (started.get("id") as String).also { require(it.isNotEmpty()) }
                }
                "response.output_text.delta" -> if (ours(event)) {
                    val part = event.get("delta") as String
                    require(text.length + part.length <= AGENT_REPLY_LIMIT)
                    text.append(part)
                    if (part.isNotEmpty()) show?.invoke(part)
                }
                "response.output_text.done" -> if (ours(event)) {
                    require(event.get("text") == text.toString())
                    textDone = true
                }
                "response.done" -> {
                    val done = event.getJSONObject("response")
                    if (response == null || done.get("id") != response) return
                    require(done.getJSONObject("metadata").get("turn") == id)
                    answer.complete(result(done))
                }
            }
        }

        private fun ours(event: JSONObject): Boolean {
            if (response == null || event.get("response_id") != response) return false
            val from = event.get("item_id") as String
            require(!textDone && event.get("output_index") == 0 && event.get("content_index") == 0)
            require(from.isNotEmpty() && (item ?: from) == from)
            item = from
            return true
        }

        private fun result(done: JSONObject): PlannerResult {
            val details = done.optJSONObject("status_details")
            when (done.get("status")) {
                "completed" -> require(done.isNull("status_details"))
                "cancelled" -> return PlannerResult(error = PlannerError.CANCELLED)
                "failed", "incomplete" -> return PlannerResult(error = reason(details?.optJSONObject("error") ?: details))
                else -> error("Unknown status")
            }
            val message = done.getJSONArray("output").objects().single()
            require(message.get("type") == "message" && message.get("role") == "assistant" && message.get("status") == "completed")
            val part = message.getJSONArray("content").objects().single()
            require(part.get("type") == "output_text")
            val said = part.get("text") as String
            // If it was streamed, the stream has to have ended with the very same words.
            require(item == null || message.get("id") == item && textDone && said == text.toString())
            val usage = done.optJSONObject("usage")?.usageCounts("input_tokens", "output_tokens")
            val reply = runCatching { parseAgentReply(said) }.getOrNull()
            // A useless answer ends this turn, not the connection.
            return if (reply == null) PlannerResult(error = PlannerError.INVALID_REPLY)
                else PlannerResult(reply, usage)
        }
    }

    // --- the connection

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (ended != null) return
        guarded(PlannerError.INVALID_REPLY) {
            require(text.length <= MAX_MESSAGE)
            val event = checkedObject(text)
            val type = event.get("type") as String
            if (type == "error") end(reason(event.getJSONObject("error")))
            else synchronized(lock) { question }?.hear(type, event)
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = end(PlannerError.INVALID_REPLY)

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = end(PlannerError.NETWORK)

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = end(when {
        response != null -> providerError(response.code, null, account = false)
        t is SocketTimeoutException -> PlannerError.TIMEOUT
        else -> PlannerError.NETWORK
    })

    override fun close() = end(PlannerError.CANCELLED)

    /** Ends the line for good. The first reason is the one that counts. */
    private fun end(why: PlannerError) {
        val open: WebSocket?
        synchronized(lock) {
            if (ended != null) return
            ended = why
            screen = null
            speech = null
            question?.answer?.complete(PlannerResult(error = why))
            open = line
        }
        sender.shutdownNow()
        // Closing writes to the network, and nobody should have to wait for that.
        if (open != null) http.dispatcher.executorService.execute(open::cancel)
    }

    private companion object {
        val http by lazy {
            OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(8)).pingInterval(Duration.ofSeconds(15))
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        }

        fun reason(error: JSONObject?): PlannerError {
            val code = error?.optString("code").orEmpty().ifEmpty { error?.optString("reason") }
            return providerError(code?.toIntOrNull() ?: 200, code, account = false)
        }
    }
}
