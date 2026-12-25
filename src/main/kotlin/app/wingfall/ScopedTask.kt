package app.wingfall

// A bounded observation or writing task needs a narrower tool set than general navigation.
internal sealed interface ScopedTask {
    data class Previews(val limit: Int) : ScopedTask
    data object PostDraft : ScopedTask
}

private val summarize = Regex("""\b(?:summari[sz]e|summary|recap)\b""", RegexOption.IGNORE_CASE)
private val snippets = Regex("""\b(?:messages?|chats?|previews?|conversations?)\b""", RegexOption.IGNORE_CASE)
private val amount = Regex("""\b(?:\d+|one|two|three|four)\b""")
private val writing = Regex("""\b(?:write|compose|draft|prepare|create)\b""", RegexOption.IGNORE_CASE)
private val post = Regex("""\b(?:post|tweet)\b""", RegexOption.IGNORE_CASE)
private val photo = Regex("""\b(?:gallery|photos?|images?|pics?|pictures?)\b""", RegexOption.IGNORE_CASE)
internal fun String.requestsPhoto() = photo.containsMatchIn(this)
internal fun String.namesX() = mentions("Twitter") || mentions("X")
private val unpublished = Regex("""\b(?:don['’]?t|do not) (?:post|publish)\b""", RegexOption.IGNORE_CASE)

private val lookup = Regex("""\b(?:search|google|find|look up|research|check|latest|news)\b""", RegexOption.IGNORE_CASE)

/**
 * A post on X about something that has to be found first, such as "Search the latest cricket news and
 * post it on X". Drift looks it up like any other task and shows the post. The user still sends it.
 */
internal fun researchedPost(goal: String) = goal.namesX() && post.containsMatchIn(goal) && lookup.containsMatchIn(goal)

internal fun scopedTask(goal: String): ScopedTask? {
    if (goal.mentions("WhatsApp") && summarize.containsMatchIn(goal) && snippets.containsMatchIn(goal)) {
        val count = amount.findAll(goal.lowercase()).map { match ->
            match.value.toIntOrNull() ?: listOf("", "one", "two", "three", "four").indexOf(match.value)
        }.maxOrNull() ?: 4
        return ScopedTask.Previews(count.coerceIn(1, 4))
    }
    if ((!researchedPost(goal) || unpublished.containsMatchIn(goal)) && writing.containsMatchIn(goal) && post.containsMatchIn(goal) &&
        (unpublished.containsMatchIn(goal) || goal.mentions("unpublished") || goal.mentions("draft") || goal.namesX())) {
        return ScopedTask.PostDraft
    }
    return null
}

// Keep the original instruction, including its negation, in the prompt. The exception
// applies only to the non-executing draft path, never to the generic action validator.
internal fun validTaskGoal(goal: String) = validAgentGoal(goal) ||
    (goal.length <= MAX_GOAL && scopedTask(goal) == ScopedTask.PostDraft &&
        validAgentGoal(unpublished.replace(goal, "draft only")))

internal const val WHATSAPP_PACKAGE = "com.whatsapp"

// This adapter identifies preview fields, not a sequence of clicks. Unknown layouts
// are never sent as a fallback. Do not include sender labels, headers or controls.
internal fun ControlScreen.previewRows(task: ScopedTask.Previews): AgentScreen? {
    if (packageName != WHATSAPP_PACKAGE || requiresPerson() || editorSizes.isNotEmpty()) return null
    val rows = targets.asSequence().filter {
        it.node.viewId == "$WHATSAPP_PACKAGE:id/single_msg_tv" && it.available && !it.editor &&
            it.right > it.left && it.bottom > it.top
    }.sortedBy { it.top }.take(task.limit).filter {
        controlLabel(it.label) == it.label && !privateAnswer.containsMatchIn(it.label)
    }.map { ControlTarget(it.label, it.node, it.left, it.top, it.right, it.bottom) }.toList()
    if (rows.isEmpty()) return null
    return ControlScreen(packageName, windowId, rows).forAgent("WhatsApp")
}

internal fun ScopedTask.permits(action: AgentAction, observed: Boolean): Boolean = when (this) {
    ScopedTask.PostDraft -> action is AgentAction.Answer && action.anchor == null && action.text.length <= 280
    is ScopedTask.Previews -> if (observed) action is AgentAction.Answer && action.anchor == null
        else action is AgentAction.Open && action.app.equals("WhatsApp", true) && action.target == null &&
            !action.launchOnly && !action.pointOnly
}
