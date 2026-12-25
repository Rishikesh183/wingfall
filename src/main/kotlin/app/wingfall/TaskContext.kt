package app.wingfall

// Goals and noted facts survive across cards. Never replay a tool proposal or approval.
internal data class PreviousExchange(
    val goal: String, val answer: String, val earlier: List<String> = emptyList(),
    val visited: List<String> = emptyList(), val facts: List<String> = emptyList()
)

/** All that the user asked for in this conversation, for finding out whether they named something. */
internal fun PreviousExchange?.userWords(goal: String) =
    (this?.earlier.orEmpty() + listOfNotNull(this?.goal) + goal).joinToString("\n")

internal fun PreviousExchange?.followedBy(
    goal: String, answer: String, notes: List<String> = emptyList()
): PreviousExchange {
    val chain = if (this == null) emptyList() else (earlier + this.goal).takeLast(5)
    return PreviousExchange(goal, answer, chain.filter { !privateControl(it) && !isContactGoal(it) && !wantsEmailDraft(it) },
        facts = (this?.facts.orEmpty() + notes).distinct().takeLast(NOTES_KEPT))
}

internal class TaskMemory {
    private var scope: SelectionSource? = null
    private var owner: Any? = null
    private var access: ScreenAccess? = null
    private var until = 0L
    private var exchange: PreviousExchange? = null

    fun clear() {
        exchange = null
        scope = null
        owner = null
        access = null
    }

    fun remember(source: SelectionSource, session: Any, permission: ScreenAccess, turn: PreviousExchange, now: Long) {
        clear()
        if (permission == ScreenAccess.GOAL || privateControl(turn.goal) ||
            wantsEmailDraft(turn.goal) || isContactGoal(turn.goal)) return
        scope = source
        owner = session
        access = permission
        until = now + 300_000
        exchange = turn
    }

    fun recall(source: SelectionSource, session: Any, permission: ScreenAccess, now: Long): PreviousExchange? {
        if (scope != source || session !== owner || permission != access || now >= until) clear()
        return exchange
    }
}

private fun String.compactName() = filter(Char::isLetterOrDigit).lowercase()
private fun String.initials() = replace(Regex("([a-z])([A-Z])"), "$1 $2")
    .split(Regex("[^A-Za-z0-9]+")).mapNotNull { it.firstOrNull() }.joinToString("").lowercase()

private fun nearName(a: String, b: String): Boolean {
    if (minOf(a.length, b.length) < 4 || kotlin.math.abs(a.length - b.length) > 1) return false
    val start = a.commonPrefixWith(b).length
    if (a.length == b.length) return a.drop(start + 1) == b.drop(start + 1) ||
        start + 1 < a.length && a[start] == b[start + 1] && b[start] == a[start + 1] &&
            a.drop(start + 2) == b.drop(start + 2)
    return if (a.length > b.length) a.drop(start + 1) == b.drop(start) else b.drop(start + 1) == a.drop(start)
}

// Hints stay local. A candidate can never execute without a response to this question.
internal fun appSuggestions(name: String, labels: List<String>): List<String> {
    val key = name.compactName()
    if (key.length < 2) return emptyList()
    return labels.groupBy { it.lowercase() }.values.mapNotNull { it.singleOrNull() }
        .filter { requestedApp("launch app $it") == it && !privateControl(it) }
        .mapNotNull { label ->
            val full = label.compactName()
            val score = when {
                key == full -> 0
                key == label.initials() -> 1
                key.length >= 3 && full.endsWith(key) -> 2
                key.length >= 3 && full.startsWith(key) -> 3
                nearName(key, full) -> 4
                else -> return@mapNotNull null
            }
            score to label
        }.sortedBy { it.first }.take(4).map { it.second }
}

internal fun confirmedAppGoal(action: AgentAction, options: List<String>, response: String): String? {
    val reply = response.trim().trimEnd('.', '!', '?')
    val name = if (reply.lowercase() in setOf("yes", "yes please", "approve", "confirm", "అవును", "సరే", "हाँ", "हां")) options.singleOrNull()
        else options.singleOrNull { it.equals(reply, true) }
    if (name == null || requestedApp("launch app $name") != name) return null
    val goal = when (action) {
        is AgentAction.AppSearch -> "Open $name and search for ${action.query}"
        is AgentAction.Open -> if (action.target == null) "Open $name"
            else "Open $name and ${if (action.pointOnly) "point to" else "go to"} ${action.target}"
        else -> return null
    }
    return goal.takeIf { validAgentGoal(it) && !isContactGoal(it) }
}

internal fun currentAppQuery(goal: String): String? {
    val query = Regex("""(?i)search(?: for)? (.+) in this app[.]?""").matchEntire(goal)?.groupValues?.get(1)
        ?: return null
    return query.takeIf { validWebQuery(it) && !privateControl(it) && validAgentGoal(goal) }
}

internal fun isCaptureRequest(goal: String) = Regex(
    """(?i)\b(?:take|capture|snap|shoot)\b.{0,32}\b(?:photo|picture|selfie|pic)\b"""
).containsMatchIn(goal)

internal fun inAppFollowUp(text: String) = Regex(
    """(?i)\b(?:this (?:app|screen|page)|here|first|second|third|next|previous|that one|those|results?|continue|try again|showtimes?)\b"""
).containsMatchIn(text)
