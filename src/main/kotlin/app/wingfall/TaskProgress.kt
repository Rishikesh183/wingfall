package app.wingfall

// The goal stays authoritative. Splitting is a planning hint, never permission to act.
private val boundary = Regex(
    """(?i)\s*(?:[,;.]\s*)?\b(?:(?:and\s+)?then|after that|and)\s+""" +
        """(?=(?:open|launch|go|use|find|check|select|choose|pick|search|read|compare|look|show|""" +
        """summari[sz]e|report|tell|give|return|calculate|list|explain|filter|sort|tap|view|verify)\b)"""
)
private val report = Regex("""(?i)^(?:report|tell|give|compare|summari[sz]e|explain|list|calculate)\b""")
private val word = Regex("""[\p{L}\p{N}]{3,}""")
private val filler = setOf("and", "the", "then", "for", "from", "this", "that", "with", "into", "app", "use")

internal fun taskStages(goal: String) = boundary.split(goal, limit = 8)
    .map { it.trim() }.filter { it.isNotBlank() }.takeIf { it.size > 1 }.orEmpty()

internal const val NOTE_LIMIT = 200
internal const val NOTES_KEPT = 24

/** The note on one line, or null if it is too long or holds something that must not be kept. */
internal fun String.noteOrNull(): String? =
    trim().replace('\n', ' ').takeIf { it.isVisibleValue(NOTE_LIMIT) && safeReplyText(it) }

/**
 * What a run has found out so far, across apps. Notes only inform the model: what may be typed,
 * searched or tapped is still decided by the user's own words.
 */
internal class TaskNotes {
    private val kept = linkedMapOf<String, String>()
    val all get() = kept.values.toList()

    fun add(note: String) {
        val key = note.lowercase()
        // Saying it again makes it recent, so it outlasts older notes.
        kept.remove(key)
        kept[key] = note
        while (kept.size > NOTES_KEPT) kept.remove(kept.keys.first())
    }

    /** The answer the user got. Later questions may refer to it. */
    fun answered(goal: String, answer: String) {
        "Answer to \"${goal.clipped(60)}\": ${answer.replace('\n', ' ')}".clipped(NOTE_LIMIT).noteOrNull()?.let(::add)
    }
}

private fun String.clipped(limit: Int) =
    if (length <= limit) this else take(limit - 1).substringBeforeLast(' ').trimEnd() + "…"

internal data class TaskProgress(
    val stages: List<String>, val visited: List<String>, val observations: List<String>,
    val unavailable: List<Int>
)

// Retain selected evidence across the rolling history limit, only for the same run
// and package. Keep row numbers, all model outputs and approvals out of memory.
internal class TaskPlan(private val goal: String) {
    val stages = taskStages(goal)
    val needsReport = stages.lastOrNull()?.let(report::containsMatchIn) == true
    private val terms = word.findAll(goal.lowercase()).map { it.value }.toSet() - filler
    private val notes = linkedMapOf<Pair<String, String>, Int>()
    private val visited = linkedSetOf<String>()

    fun reached(label: String) {
        if (label.length in 2..64 && goal.mentions(label) && label.safeActionLabel() && controlLabel(label) == label) {
            visited.add(label)
        }
    }

    fun checkpoint() = visited.toList().takeLast(8)

    fun leaving(screen: AgentScreen) {
        if (stages.isEmpty() || screen.source.requiresPerson()) return
        for (item in screen.items) {
            val text = item.label
            if (item.target.editor || item.target.actionable || item.target.label != text ||
                !screen.evidence(text) || !validAgentGoal(text) || !validAnswerText(text)) continue
            val matches = word.findAll(text.lowercase()).map { it.value }.toSet().intersect(terms).size
            val numeric = text.any(Char::isDigit)
            if (matches == 0 && !numeric) continue
            val key = screen.source.packageName to text
            notes[key] = matches * 2 + if (numeric) 3 else 0
            if (notes.size > 12) notes.remove(notes.minBy { it.value }.key)
        }
    }

    fun snapshot(screen: AgentScreen?, unavailable: List<Int>): TaskProgress? {
        val facts = notes.keys.filter { it.first == screen?.source?.packageName }.map { it.second }
        if (stages.isEmpty() && unavailable.isEmpty()) return null
        return TaskProgress(stages, checkpoint(), facts, unavailable)
    }

    // A launch, tab selection or result list can only be an intermediate step for a report.
    fun continuing(action: AgentAction): AgentAction {
        if (!needsReport) return action
        return when (action) {
            is AgentAction.Open -> action.copy(launchOnly = false)
            is AgentAction.DefaultApp -> action.copy(launchOnly = false)
            is AgentAction.AppSearch -> action.copy(resultsOnly = false)
            is AgentAction.Search -> action.copy(resultsOnly = false)
            is AgentAction.Tap -> action.copy(finishOnSelection = false)
            else -> action
        }
    }
}

// Only labels explicitly named by the user may survive a change of overlay.
internal fun PreviousExchange.withProgress(visited: List<String>) =
    copy(visited = visited.filter { goal.mentions(it) && it.safeActionLabel() }.takeLast(8))

// Regions are hints for interpreting a verified row, never pixel tap destinations.
internal data class WindowGeometry(val left: Int, val top: Int, val width: Int, val height: Int) {
    fun region(row: AgentItem): List<Int>? {
        if (width <= 0 || height <= 0) return null
        val target = row.target
        fun norm(offset: Int, extent: Int) = (offset.toLong() * 1000 / extent).toInt().coerceIn(0, 1000)
        val x1 = norm(target.left - left, width)
        val x2 = norm(target.right - left, width)
        val y1 = norm(target.top - top, height)
        val y2 = norm(target.bottom - top, height)
        return if (x1 < x2 && y1 < y2) listOf(row.id, x1, y1, x2, y2) else null
    }
}
