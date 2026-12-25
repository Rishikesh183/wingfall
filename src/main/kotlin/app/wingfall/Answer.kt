package app.wingfall

/* What a model may say to the user in its own words. */

internal const val ANSWER_LIMIT = 480
private const val ANSWER_LINES = 4

/** Addresses, links and anything as long as a phone number or a code. */
internal val privateAnswer = Regex("""[@]|://|\bwww\.|\p{N}(?:[- .()]*\p{N}){5}""", RegexOption.IGNORE_CASE)

internal fun validAnswerText(text: String): Boolean {
    val tidy = text.isNotEmpty() && text.length <= ANSWER_LIMIT && text == text.trim()
    val lines = text.split('\n')
    val flat = lines.joinToString(" ")
    return tidy && lines.size <= ANSWER_LINES && flat.isVisibleValue(ANSWER_LIMIT) && safeReplyText(flat)
}

/** An answer may stand beside something on the screen, but only if that is really there. */
internal fun isValidAnswer(action: AgentAction.Answer, screen: AgentScreen?): Boolean = when {
    screen != null && screen.source.requiresPerson() -> false
    !validAnswerText(action.text) -> false
    action.anchor == null -> true
    else -> screen?.item(action.anchor)?.canHoldAnswer() == true
}

private fun AgentItem.canHoldAnswer() = with(target) {
    val visible = available && left < right && top < bottom
    // Some rows go by a name that Drift gave them. An answer about those could be about something else.
    visible && !editor && label == this@canHoldAnswer.label
}
