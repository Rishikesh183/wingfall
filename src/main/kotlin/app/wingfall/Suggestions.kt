package app.wingfall

internal fun suggestCommand(text: String, hasLabel: (String) -> Boolean = { true }): String? =
    ParsedRequest(text).suggestCommand(hasLabel)

/**
 * The exact command for a request in everyday words, such as "take me to the Wi-Fi page".
 * [hasLabel] says whether something on the screen has that name. If so, the user means that instead.
 */
internal fun ParsedRequest.suggestCommand(hasLabel: (String) -> Boolean = { true }): String? {
    val understood = command != null && (command !is Command.Open || hasLabel(command.name))
    if (understood || text.length !in 2..80) return null
    val request = text.trim(' ')
    val page = englishDestination(request.lowercase()) ?: localSuggestion(request)
    return page?.let { "Open ${it.title}" }
}
