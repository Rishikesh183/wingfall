package app.wingfall

import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.GenAiException.ErrorCode
import com.google.mlkit.genai.common.StreamingCallback
import com.google.mlkit.genai.prompt.Candidate.FinishReason
import com.google.mlkit.genai.prompt.GenerateContentResponse
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// Gemini Nano, for phones that have it. Nothing here downloads a model or falls back to a server.

internal fun phoneModelAvailable() = try {
    val model = Generation.getClient()
    try {
        runBlocking { withTimeout(5_000) { model.checkStatus() == FeatureStatus.AVAILABLE } }
    } finally {
        model.close()
    }
} catch (_: Exception) {
    false
}

/** How long the answer may be once the question has taken its share of the model's small memory. */
internal fun phoneOutputBudget(limit: Int, inputTokens: Int, turn: AgentTurn?): Int {
    val wanted = outputBudget(turn, phone = true)
    val useful = if (wanted == PHONE_DRAW_MAX_TOKENS) PLANNER_MAX_TOKENS else 64
    val room = if (inputTokens < 0) 0 else limit - inputTokens
    if (room < useful) throw ProviderFailure(PlannerError.INPUT_LIMIT)
    return minOf(wanted, room)
}

private fun GenAiException.reason() = when (errorCode) {
    ErrorCode.CANCELLED -> PlannerError.CANCELLED
    ErrorCode.REQUEST_TOO_LARGE -> PlannerError.INPUT_LIMIT
    ErrorCode.STRUCTURED_OUTPUT_MAX_TOKENS_ERROR -> PlannerError.OUTPUT_LIMIT
    ErrorCode.BUSY, ErrorCode.BACKGROUND_USE_BLOCKED, ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> PlannerError.TEMPORARY
    else -> PlannerError.PHONE_UNAVAILABLE
}

private suspend fun GenerativeModel.write(
    prompt: String, limit: Int?, words: ((String) -> Unit)?
): GenerateContentResponse {
    val request = generateContentRequest(TextPart(prompt)) {
        enableThinking = false
        if (limit != null) maxOutputTokens = limit
    }
    if (words == null) return generateContent(request)
    return generateContent(request, object : StreamingCallback {
        override fun onNewText(additionalText: String) = words(additionalText)
    })
}

/** Runs [use] on the phone's model until [job] is cancelled. All failures come out as [ProviderFailure]. */
private fun <T> ModelTransport.onPhone(job: Job, use: suspend (GenerativeModel) -> T): T = try {
    runBlocking(job) {
        val model = phone()
        // It can disappear at any time, for example after an update.
        if (model.checkStatus() != FeatureStatus.AVAILABLE) throw ProviderFailure(PlannerError.PHONE_UNAVAILABLE)
        use(model)
    }
} catch (failure: ProviderFailure) {
    throw failure
} catch (_: CancellationException) {
    throw ProviderFailure(PlannerError.CANCELLED)
} catch (failure: GenAiException) {
    throw ProviderFailure(failure.reason())
} catch (_: Exception) {
    throw ProviderFailure(PlannerError.PHONE_UNAVAILABLE)
}

internal fun phoneTalk(transport: ModelTransport, job: Job, prompt: String, words: (String) -> Unit) {
    transport.onPhone(job) { it.write(prompt, null, words) }
}

internal fun phonePlan(
    transport: ModelTransport, job: Job, goal: String, labels: List<String>, turn: AgentTurn?, delta: ((String) -> Unit)?
): PlannerResult {
    // This model takes one text rather than a conversation.
    val prompt = (turn?.messages(ModelProvider.PHONE) ?: plannerMessages(goal, labels)).objects()
        .joinToString("\n") { it.getString("content") }
    val reply = transport.onPhone(job) { model ->
        val length = model.countTokens(generateContentRequest(TextPart(prompt)) {}).totalTokens
        model.write(prompt, phoneOutputBudget(model.getTokenLimit(), length, turn), delta)
    }
    val answer = reply.candidates.singleOrNull()?.takeIf { it.functionCalls.isEmpty() }
        ?: return PlannerResult(error = PlannerError.INVALID_REPLY)
    return phoneReply(answer.text, goal, labels, turn != null, answer.finishReason)
}

internal fun phoneReply(
    text: String, goal: String, labels: List<String>, agent: Boolean = false, finishReason: Int? = FinishReason.STOP
): PlannerResult = when (finishReason) {
    FinishReason.STOP -> try {
        if (agent) PlannerResult(parseAgentReply(text))
        else PlannerResult(parseSteps(text, goal, labels)).checkedFor(goal, labels)
    } catch (_: Exception) {
        PlannerResult(error = PlannerError.INVALID_REPLY)
    }
    FinishReason.MAX_TOKENS -> PlannerResult(error = PlannerError.OUTPUT_LIMIT)
    else -> PlannerResult(error = PlannerError.INVALID_REPLY)
}
