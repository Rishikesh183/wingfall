package app.wingfall

/** An app's launcher entry. All of it must still match before the app is opened. */
internal data class LaunchableApp(
    val label: String,
    val packageName: String,
    val className: String,
    val versionCode: Long,
    val lastUpdateTime: Long,
    val uid: Int
) {
    fun isCurrent(entries: List<LaunchableApp>): Boolean = this == resolveApp(label, entries)
}

// ---- "Launch app …"

/** Also true for unfinished requests, so "launch app" alone never opens the App settings page. */
private val startsAppRequest = Regex(
    """^(?:(?:please|can you|could you) +)?launch[\s\p{Z}]+app(?![a-z0-9])""", RegexOption.IGNORE_CASE
)
private val wholeAppRequest = Regex(
    """(?:please )?launch app +(.+?)[.!?]?""", RegexOption.IGNORE_CASE
)

internal fun isAppRequest(text: String): Boolean = startsAppRequest.containsMatchIn(text.trimStart())

internal fun requestedApp(text: String): String? {
    if (text.length > 128 || text.any(Char::isISOControl)) return null
    return wholeAppRequest.matchEntire(text.trim(' '))?.groupValues?.get(1)?.takeIf(::validAppName)
}

// ---- Names that can be an app

/** This app under every name it has had, so it never offers to open or control itself. */
private val ownNames = setOf(
    "wingfall", "wingfall control", "wingfall assistant", "workmate", "drift", "tidepool"
)
private val ownPackages = setOf(BuildConfig.APPLICATION_ID, "android")

/** Only scripts that can't be mistaken for each other. With a Cyrillic "а", another app could pass for Pay. */
private const val LETTERS = "A-Za-z0-9\\u0900-\\u097f\\u0c00-\\u0c7f\\u3400-\\u9fff"
private val nameShape = Regex("[$LETTERS]+(?:[ '’-][$LETTERS]+)*")
private const val LATIN = "[a-z0-9]"
private val secondRequest = wordsAnywhere(
    "and, or, also, then, next, before, after, except, without, no, not, never, don't, don’t, " +
        "as well as, along with, together with, followed by, ignore, launch, open, send, delete, install, uninstall, " +
        "allow, grant, approve, confirm, execute, tap, click, cancel, stop",
    letter = LATIN
)
/** Requests that could follow a name. The words alone can be names: "Pay" is an app, "Pay Ana" is not. */
private val taskInName = listOf(
    """(?<!$LATIN)(?:start|set|buy|pay|call|share|search|navigate|press)[^a-z0-9]""",
    """[^a-z0-9]plus[^a-z0-9]""",
    """ in (?:an? )?(?:new )?(?:(?:incognito|private) )?(?:window|tab)\b""",
    """ in (?:incognito|private)\b""",
    """\b(?:window|tab) (?:with|using|in) """,
    """ (?:shoot|capture|record|take) (?:[a-z0-9-]+ )*(?:screenshot|video|selfie|picture|photo)s?\b""",
    """(?<!$LATIN)timer (?:for )?(?:[0-9]|[a-z]+(?:[- ][a-z]+)?[- ](?:hrs?|hours?|mins?|minutes?|secs?|seconds?)(?!$LATIN))"""
).map { Regex(it) }

private fun validAppName(label: String): Boolean {
    if (label.length !in 1..80 || !nameShape.matches(label)) return false
    val name = label.lowercase()
    return name !in ownNames && !secondRequest.containsMatchIn(name) &&
        taskInName.none { it.containsMatchIn(name) }
}

internal fun eligibleApp(label: String, packageName: String): Boolean = packageName !in ownPackages && validAppName(label)

/** The one app called [name]. Two apps with the same name are never guessed between. */
internal fun resolveApp(name: String, entries: List<LaunchableApp>): LaunchableApp? {
    if (!validAppName(name)) return null
    return entries.filter { name.equals(it.label, ignoreCase = true) && eligibleApp(it.label, it.packageName) }
        .toSet().singleOrNull()
}

/** What to look for among installed apps when "open …" found nothing on the screen. */
internal fun lookupSuggestion(command: Command.Open): String? = command.name.takeIf { name ->
    name.length > 1 && name.any(Char::isLetter) && validAppName(name) &&
        !name.startsWith("app ", ignoreCase = true) &&
        ownNames.none { it.startsWith(name, ignoreCase = true) }
}
