package app.wingfall

enum class SearchSite(val label: String) { GOOGLE("Google"), YOUTUBE("YouTube") }

data class WebSearch(val site: SearchSite, val query: String) : PhoneTask {
    override val title get() = "${site.label} search for ‘$query’"
    internal val command get() = "Search ${site.label} for $query"
}

// ---- What can be searched for

/** The rest of a request that was about this phone or an app, and not about the web. */
private val aboutThePhone = Regex(
    """^(?:in|on|for|my|this|here|the web|maps|google|youtube|contacts|settings|files|photos|messages|emails?)\b|""" +
        """\b(?:on|here|in (?:my|this app))\b""", RegexOption.IGNORE_CASE
)
private val doesMore = wordsAnywhere(
    "tap, click, scroll, type, press, instead, actually, forget, scratch, never mind, " +
        "क्लिक करो, दबाओ, नहीं, నొక్కు, వద్దు"
)
private val asksForSecret = wordsAnywhere("password, passcode, otp, pin, token, secret, api key, पासवर्ड, ओटीपी, పాస్‌వర్డ్, ఓటీపీ")
private val longNumber = Regex("""\b\d(?:[ -]*\d){5}""")

/** Words that can go to a search site: a topic, and nothing private or a second request. */
internal fun validWebQuery(query: String): Boolean = requestedLabel(query) != null && query.any(Char::isLetter) &&
    listOf(aboutThePhone, doesMore, asksForSecret, longNumber).none { it.containsMatchIn(query) }

// ---- Ways to ask for it

private const val SITE = """(?<site>google|youtube)"""
private const val TOPIC = """(?<topic>.+?)"""

private fun way(form: String) = Regex(form.replace(" ", " +"), RegexOption.IGNORE_CASE)

private val onNamedSite = listOf(
    way("search $SITE for $TOPIC"),
    way("(?:open|go to) $SITE and search(?: for)? $TOPIC"),
    way("(?:search(?: for)?|look (?:up|for)|find|show me) $TOPIC on $SITE")
)
private val justGoogle = way("google $TOPIC")
private val anywhere = way("(?:search(?: the web)?(?: for)?|look up) $TOPIC")

/** With [requireSite], only a request that says where to search. */
internal fun webSearch(phrase: String, requireSite: Boolean = false): WebSearch? {
    val named = onNamedSite.firstNotNullOfOrNull { it.matchEntire(phrase) }
    val found = named ?: justGoogle.matchEntire(phrase) ?: (if (requireSite) null else anywhere.matchEntire(phrase)) ?: return null
    val site = if (named?.groups?.get("site")?.value.equals("youtube", ignoreCase = true)) SearchSite.YOUTUBE else SearchSite.GOOGLE
    val topic = found.groups["topic"]?.value.orEmpty().trim().removeSurrounding("\"").removeSurrounding("“", "”")
    return if (validWebQuery(topic)) WebSearch(site, topic) else null
}
