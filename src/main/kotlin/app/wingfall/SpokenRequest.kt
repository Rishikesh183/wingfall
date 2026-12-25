package app.wingfall

// Speech adds words that are not part of the request: "okay open WhatsApp", "do one thing, call Alex",
// "open Chrome, actually open Gmail". Reduce a request to what the speaker settled on before any rule
// or model reads it, so a short command still takes the fast local path.

private val filler = Regex(
    """^(?:(?:okay|ok|okk|um+|uh+|hmm+|so|hey rishi|hi rishi|rishi|hey|hi|hello|yo|drift|hey drift|hi drift|alright|all right|right|well|now|just|""" +
        """do one thing|one thing|please|kindly|can you|could you|would you|will you|can u|pls|plz)(?:[\s,.!:;-]+|$))+""",
    RegexOption.IGNORE_CASE
)

// Only a correction that starts a new command replaces what came before it. Message text keeps its words.
private val correction = Regex(
    """(?:[,.;]\s*|\s+)(?:actually|no wait|wait no|sorry|i mean|no no|instead)[,.]?\s+""" +
        """(?=(?:please\s+)?(?:open|launch|start|call|dial|send|message|text|search|find|go|play|show|turn|set)\b)""",
    RegexOption.IGNORE_CASE
)

internal fun settledRequest(raw: String): String {
    var text = raw.trim()
    // A message body after "saying", "that" or a colon is the user's literal text. Never edit it.
    val literal = Regex("""\b(?:saying|that says|say|tell (?:him|her|them))\b|:""", RegexOption.IGNORE_CASE).find(text)
    val head = if (literal == null) text else text.substring(0, literal.range.first)
    correction.findAll(head).lastOrNull()?.let { text = text.substring(it.range.last + 1) }
    val stripped = text.replaceFirst(filler, "").trim()
    return stripped.ifEmpty { raw.trim() }
}
