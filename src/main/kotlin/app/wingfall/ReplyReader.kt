package app.wingfall

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import org.json.JSONArray
import org.json.JSONObject

// Turns what a model server sends into one checked result. Streams are shown as they arrive,
// but nothing is acted on until the whole reply has been received and agrees with itself.

private const val EVENT_LIMIT = 256 * 1024
private const val STREAM_LIMIT = 16 * 1024 * 1024
private const val DONE = "[DONE]"

/** Hands out lines as soon as they end, whichever of the three line endings the server uses. */
private class LineReader(private val input: InputStream) {
    private val buffer = ByteArray(8 * 1024)
    private val line = ByteArrayOutputStream()
    private var next = 0
    private var size = 0
    private var total = 0
    private var endedWithCr = false
    private var first = true

    private fun fill(): Boolean {
        size = try {
            input.read(buffer)
        } catch (_: SocketTimeoutException) {
            throw ProviderFailure(PlannerError.TIMEOUT)
        } catch (_: IOException) {
            throw ProviderFailure(PlannerError.NETWORK)
        }
        next = 0
        total += maxOf(size, 0)
        require(total <= STREAM_LIMIT)
        return size >= 0
    }

    fun next(): String? {
        while (true) {
            if (next >= size && !fill()) return if (line.size() > 0) finish() else null
            while (next < size) {
                val byte = buffer[next++].toInt().toChar()
                val restOfCrLf = byte == '\n' && endedWithCr
                endedWithCr = byte == '\r'
                if (restOfCrLf) continue
                if (byte == '\n' || byte == '\r') return finish()
                line.write(byte.code)
                require(line.size() <= EVENT_LIMIT)
            }
        }
    }

    private fun finish(): String {
        val text = line.toByteArray().decodeToString(throwOnInvalidSequence = true)
        line.reset()
        return if (first) text.removePrefix("\uFEFF").also { first = false } else text
    }
}

/** Notices when the text so far closes every brace it opened. */
private class BraceCounter {
    private var depth = 0
    private var quoted = false
    private var escaped = false

    fun complete(text: String): Boolean {
        for (char in text) when {
            escaped -> escaped = false
            quoted && char == '\\' -> escaped = true
            char == '"' -> quoted = !quoted
            quoted -> Unit
            char == '{' -> depth++
            char == '}' -> require(--depth >= 0)
        }
        return depth == 0 && !quoted
    }
}

/**
 * Server-sent events, each one JSON object. Some servers leave out the blank line between events
 * and some proxies split an object over several "data:" lines, so the braces decide where one ends.
 */
internal fun InputStream.events(readEvent: (String) -> Unit) {
    val lines = LineReader(this)
    val pending = StringBuilder()
    var bytes = 0
    var braces = BraceCounter()
    while (true) {
        val line = lines.next() ?: break
        if (line.isEmpty()) require(pending.isEmpty())
        if (line != "data" && !line.startsWith("data:")) continue
        val part = line.substringAfter(':', "").trim(' ', '\t')
        if (part.isEmpty()) continue
        if (pending.isNotEmpty()) pending.append('\n')
        pending.append(part)
        bytes += part.toByteArray().size + 1
        require(bytes <= EVENT_LIMIT)
        if (!braces.complete(part)) continue
        val event = pending.toString()
        pending.setLength(0)
        bytes = 0
        braces = BraceCounter()
        readEvent(event)
        if (event == DONE) return
    }
    require(pending.isEmpty())
}

/** Collects streamed words, passing each piece on for display. */
private class ReplyText(private val show: ((String) -> Unit)?) {
    private val text = StringBuilder()

    fun add(part: String) {
        if (part.isEmpty()) return
        require(text.length + part.length <= AGENT_REPLY_LIMIT)
        text.append(part)
        show?.invoke(part)
    }

    override fun toString() = text.toString()
}

private inline fun checkedReply(usage: () -> PlannerUsage? = { null }, read: () -> PlannerResult): PlannerResult = try {
    read()
} catch (failure: ProviderFailure) {
    PlannerResult(usage = usage(), error = failure.reason)
} catch (_: Exception) {
    PlannerResult(usage = usage(), error = PlannerError.INVALID_REPLY)
}

// --- the chat completions format, used by almost every provider

private fun JSONObject.throwReportedError(account: Boolean) {
    if (!isNull("error")) throw reportedFailure(getJSONObject("error"), account)
}

private fun JSONObject.chatUsage() =
    if (isNull("usage")) null else getJSONObject("usage").usageCounts("prompt_tokens", "completion_tokens")

/** The model was given no tools, so a call to one is as wrong as an unknown speaker. */
private fun JSONObject.requirePlainText() {
    if (!isNull("refusal")) throw ProviderFailure(PlannerError.PROVIDER_REFUSED)
    require(isNull("function_call") && (isNull("tool_calls") || getJSONArray("tool_calls").length() == 0))
}

/** True when the reply is complete, false while it goes on. */
private fun JSONObject.finished() = when (textOrNull("finish_reason")) {
    null -> false
    "stop" -> true
    "length" -> throw ProviderFailure(PlannerError.OUTPUT_LIMIT)
    "content_filter" -> throw ProviderFailure(PlannerError.PROVIDER_REFUSED)
    else -> throw ProviderFailure(PlannerError.INVALID_REPLY)
}

private fun JSONArray.onlyChoice(account: Boolean): JSONObject {
    require(length() == 1)
    return getJSONObject(0).also { choice ->
        choice.throwReportedError(account)
        require(!choice.has("index") || choice.get("index") == 0)
    }
}

/** A streamed reply. Reasoning and other extras in the stream are left out. */
internal fun agentStream(stream: InputStream, account: Boolean, delta: ((String) -> Unit)? = null) = checkedReply {
    val text = ReplyText(delta)
    var usage: PlannerUsage? = null
    var complete = false
    stream.events { data ->
        if (data == DONE) {
            require(complete)
            return@events
        }
        val chunk = checkedObject(data)
        chunk.throwReportedError(account)
        val counted = chunk.chatUsage()?.also { usage = it }
        val choices = chunk.getJSONArray("choices")
        if (choices.length() == 0) {
            // After the last words only the bill may follow.
            require(!complete || counted != null)
            return@events
        }
        require(!complete)
        val choice = choices.onlyChoice(account)
        require(!choice.has("message"))
        val part = choice.getJSONObject("delta")
        part.requirePlainText()
        require((part.textOrNull("role") ?: "assistant") == "assistant")
        part.textOrNull("content")?.let(text::add)
        complete = choice.finished()
    }
    require(complete)
    PlannerResult(parseAgentReply(text.toString()), usage)
}

/** A reply sent in one piece. The usage is kept even when the answer turns out to be useless. */
internal fun parsePlannerReply(
    bytes: ByteArray, size: Int, goal: String, labels: List<String>, agent: Boolean = false, account: Boolean = false
): PlannerResult {
    var usage: PlannerUsage? = null
    return checkedReply({ usage }) {
        val reply = checkedObject(bytes.decodeToString(endIndex = size, throwOnInvalidSequence = true))
        usage = reply.chatUsage()
        reply.throwReportedError(account)
        val choice = reply.getJSONArray("choices").onlyChoice(account)
        require(!choice.has("delta"))
        val message = choice.getJSONObject("message")
        message.requirePlainText()
        require(message.get("role") == "assistant" && choice.finished())
        val content = requireNotNull(message.textOrNull("content"))
        if (agent) PlannerResult(parseAgentReply(content), usage)
        else PlannerResult(parseSteps(content, goal, labels), usage)
    }
}

internal fun parseModelIds(bytes: ByteArray, provider: ModelProvider): List<String> {
    val reply = checkedObject(bytes.decodeToString(throwOnInvalidSequence = true))
    require(reply.isNull("error"))
    val models = reply.optJSONArray("data") ?: return emptyList()
    require(models.length() <= MAX_LISTED)
    return models.objects().mapNotNull { it.textOrNull("id") }
        .map { if (provider == ModelProvider.GEMINI) it.removePrefix("models/") else it }
        .filter { it.validModelId() && provider.acceptsPlanner(it) }
        .toSortedSet().toList()
}

private const val MAX_LISTED = 4096

// --- the responses format, used with a ChatGPT login

internal data class ListedModel(val id: String, val name: String, val effort: String? = null) {
    // The picker shows this.
    override fun toString() = name
}

internal fun chatGptCatalog(bytes: ByteArray): List<ListedModel> {
    val models = checkedObject(bytes.decodeToString(throwOnInvalidSequence = true)).getJSONArray("models")
    require(models.length() <= MAX_LISTED)
    return models.objects().filter { it.optString("visibility") == "list" }.mapNotNull { model ->
        val id = (model.get("slug") as String).takeIf { it.validModelId() } ?: return@mapNotNull null
        // Efforts come as plain names or as objects with a name inside.
        val listed = model.optJSONArray("supported_reasoning_efforts") ?: JSONArray()
        val efforts = List(listed.length()) { listed.optJSONObject(it)?.optString("effort") ?: listed.optString(it) }
        ListedModel(id, model.optString("display_name").takeIf { it.validModelId() } ?: id,
            listOf("none", "minimal", "low").firstOrNull(efforts::contains))
    }.distinctBy { it.id }
}

private fun JSONObject.responseFailure(): ProviderFailure {
    val response = optJSONObject("response") ?: this
    val detail = response.optJSONObject("error") ?: optJSONObject("error") ?:
        response.optJSONObject("incomplete_details") ?: response
    val code = detail.optString("code").ifEmpty { detail.optString("reason") }
    return ProviderFailure(providerError(200, code, account = true))
}

/** The one message of a finished response. A model may think first, but may not say two things. */
private fun JSONObject.onlyMessage(): String {
    if (!isNull("error")) throw responseFailure()
    require(getString("status") == "completed" && isNull("incomplete_details"))
    val message = getJSONArray("output").objects().single { it.getString("type") != "reasoning" }
    require(message.getString("type") == "message" && message.getString("role") == "assistant" &&
        message.getString("status") == "completed")
    val part = message.getJSONArray("content").objects().single()
    if (part.getString("type") == "refusal") throw ProviderFailure(PlannerError.PROVIDER_REFUSED)
    require(part.getString("type") == "output_text")
    return part.get("text") as String
}

internal fun chatGptReply(bytes: ByteArray, goal: String, labels: List<String>, agent: Boolean = false) =
    chatGptReply(bytes.inputStream(), goal, labels, agent)

internal fun chatGptReply(
    stream: InputStream, goal: String, labels: List<String>, agent: Boolean = false, delta: ((String) -> Unit)? = null
) = checkedReply {
    val shown = ReplyText(delta)
    var response: JSONObject? = null
    stream.events { data ->
        if (data == DONE) {
            require(response != null)
            return@events
        }
        require(response == null)
        val event = checkedObject(data)
        when (event.getString("type")) {
            "response.output_text.delta" -> if (agent) shown.add(event.get("delta") as String)
            "response.completed" -> response = event.getJSONObject("response")
            "response.refusal.delta", "response.refusal.done" -> throw ProviderFailure(PlannerError.PROVIDER_REFUSED)
            "response.failed", "response.incomplete", "error" -> throw event.responseFailure()
        }
    }
    val finished = requireNotNull(response)
    val text = finished.onlyMessage()
    // What was shown while waiting must be what was finally said.
    require(shown.toString().let { it.isEmpty() || it == text })
    val usage = finished.optJSONObject("usage")?.usageCounts("input_tokens", "output_tokens")
    if (agent) PlannerResult(parseAgentReply(text), usage)
    else PlannerResult(parseSteps(text, goal, labels), usage)
}
