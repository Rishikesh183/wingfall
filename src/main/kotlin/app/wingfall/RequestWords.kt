package app.wingfall

/*
 * Words that show a request asks for more than one thing, or changes its mind.
 * A name or place that contains one is never acted on, so "maps for Oslo then call Ana" does nothing.
 */

private const val WORD = """[\p{L}\p{M}\p{N}_]"""

/**
 * Finds any of [phrases], separated by commas, as whole words. [fragments], separated by spaces, count
 * anywhere, for languages that don't put spaces between words.
 */
internal fun wordsAnywhere(phrases: String, fragments: String = "", letter: String = WORD): Regex {
    val whole = phrases.split(", ").joinToString("|") { it.trim().split(' ').joinToString(" +", transform = Regex::escape) }
    val parts = fragments.split(' ').filter(String::isNotEmpty).joinToString("") { "|" + Regex.escape(it) }
    return Regex("(?<!$letter)(?:$whole)(?!$letter)$parts", RegexOption.IGNORE_CASE)
}

private val anotherRequest = wordsAnywhere(
    "and, or, also, then, next, before, after, except, without, not, no, never, don't, don’t, " +
        "ignore, stop, cancel, open, launch, send, delete, " +
        "और, या, फिर, नहीं, मत, रद्द, खोलो, भेजो, मिटाओ, మరియు, లేదా, తర్వాత, వద్దు, కాదు, రద్దు, తెరువు, పంపు, తొలగించు"
)
private val labelShape = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N} '’_-]{0,79}""")

/** [target] unchanged if it can be the name of one thing on the screen. Otherwise null. */
internal fun requestedLabel(target: String): String? = target.takeIf {
    labelShape.matches(it) && !anotherRequest.containsMatchIn(it)
}

// ---- Places for a map search

private val placeAction = wordsAnywhere(
    "search, set, start, confirm, grant, share, navigate, tap, install, call, pay, buy, " +
        "searching, launching, opening, calling, sending, sharing, installing, deleting, buying, " +
        "while, instead, rather than, excluding, followed by, plus, versus, as well as, along with, together with, in addition to"
)
private val joinedByEnglish = Regex("""[^a-z0-9](?:and|or)[^a-z0-9]""")
private val changedMind = Regex(
    """\b(?:nevermind|changed +my +mind|(?:scratch|forget(?: +about)?) +(?:that|it))(?: +(?:please|thanks|thank +you(?: +very +much)?))?$"""
)
private val timerInPlace = Regex(
    """\btimer +(?:for +)?(?:[0-9]+[- ]?|(?:[a-z]+[- ]){1,2})(?:h|hrs?|hours?|m|mins?|minutes?|s|secs?|seconds?)\b"""
)

internal fun validPlace(place: String): Boolean {
    val text = place.lowercase()
    val couldBePlace = requestedLabel(place) != null && '_' !in place && place.any(Char::isLetter) && place.last().isLetterOrMark()
    return couldBePlace && listOf(placeAction, joinedByEnglish, timerInPlace, changedMind).none { it.containsMatchIn(text) }
}

/** Names in Hindi and Telugu often end in a vowel sign, which isn't a letter of its own. */
private fun Char.isLetterOrMark() = isLetterOrDigit() || Character.getType(this).toByte() in
    listOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK)
