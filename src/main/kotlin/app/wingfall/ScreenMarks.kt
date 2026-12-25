package app.wingfall

/* Requests to draw on the screen: "circle Settings", "draw a star", "write "Later" near Library". */

internal enum class InkShape { CIRCLE, POINT, UNDERLINE, WAVE, STAR, HEART }

/** [label] is the control it belongs to, if there is one. */
internal sealed interface GuideAnnotation {
    val label: String?
}

internal data class GuideMark(val shape: InkShape, override val label: String? = null) : GuideAnnotation
internal data class GuideNote(val text: String, override val label: String? = null) : GuideAnnotation

private const val LONGEST_MARK = 120
private const val LONGEST_NOTE = 180

private val asking = Regex("""^(?:please|can you|could you)\s+""", RegexOption.IGNORE_CASE)
private val sketch = Regex("""draw an? (wave|star|heart)""", RegexOption.IGNORE_CASE)
private val onLabel = Regex("""(circle|point\s+to|underline)\s+(.+)""", RegexOption.IGNORE_CASE)

/** Words in quotation marks that belong together. */
private const val QUOTED = """(?:“([^”]{1,64})”|"([^"]{1,64})")"""
private val noteForms = listOf(
    """(?:write|show|put)\s+$QUOTED\s+(?:near|beside|next\s+to)\s+(?<label>.+)""",
    """label\s+(?<label>.+?)\s+$QUOTED""",
    """write\s+$QUOTED\s+on\s+(?:the\s+)?screen""",
    """overlay\s+$QUOTED"""
).map { Regex(it, RegexOption.IGNORE_CASE) }

private val vague = setOf("it", "this", "that", "them", "these", "those", "both", "all", "everything")
/** Any of these can be the start of another request, which must not be lost inside of a label. */
private val linking = Regex("""&|\btimer\s+(?:\d|[a-z]+[\s-])|\b(?:""" + listOf(
    "and", "or", "also", "plus", "then", "next", "after", "before", "while", "followed by", "along with", "together with", "as well as",
    "except", "without", "instead", "rather than", "not", "no", "never", "don['’]t",
    "circle", "point to", "underline", "draw", "click", "press", "start", "set", "install", "grant", "search maps for"
).joinToString("|") { it.replace(" ", "\\s+") } + """)\b""")

/** [name] if it can only be the name of something on screen, and nothing that is private or a request. */
private fun plainLabel(name: String): String? {
    val label = name.takeIf { guideLabel(it) == it } ?: return null
    if (isAppRequest(label) || isMapRequest(label) || guideCommand(label) != null) return null
    val words = label.lowercase()
    // "Date and time" is a real one.
    if (words in settingsLabels) return label
    return label.takeUnless { words in vague || linking.containsMatchIn(words) || suggestCommand(label) != null }
}

private fun String.isOneLine(limit: Int) = length in 1..limit && none(Char::isISOControl)

private fun String.withoutEnd() = trim(' ').let { if (it.lastOrNull() in setOf('.', '!', '?')) it.dropLast(1).trimEnd(' ') else it }

internal fun guideMark(text: String): GuideMark? {
    if (!text.isOneLine(LONGEST_MARK)) return null
    val request = text.withoutEnd().replaceFirst(asking, "")
    sketch.matchEntire(request)?.let { return GuideMark(InkShape.valueOf(it.groupValues[1].uppercase())) }
    val (verb, name) = onLabel.matchEntire(request)?.destructured ?: return null
    val shape = when (verb.lowercase().first()) {
        'c' -> InkShape.CIRCLE
        'p' -> InkShape.POINT
        else -> InkShape.UNDERLINE
    }
    return plainLabel(name)?.let { GuideMark(shape, it) }
}

internal fun screenAnnotation(text: String): GuideAnnotation? {
    guideMark(text)?.let { return it }
    if (!text.isOneLine(LONGEST_NOTE)) return null
    val request = text.withoutEnd()
    val form = noteForms.firstNotNullOfOrNull { it.matchEntire(request) } ?: return null
    val names = "(?<label>" in noteForms.first { it.matches(request) }.pattern
    val name = if (names) form.groups["label"]?.value else null
    val quotes = form.groups.drop(1).filterNotNull().map { it.value }.filter { it != name }
    // What is written has to be as harmless as any label that is shared.
    val words = quotes.singleOrNull() ?: return null
    val plain = words.withoutEnd()
    if (guideLabel(plain) != plain) return null
    return GuideNote(words, if (name == null) null else plainLabel(name) ?: return null)
}
