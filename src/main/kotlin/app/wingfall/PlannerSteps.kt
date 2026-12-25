package app.wingfall

import org.json.JSONArray

internal const val PLANNER_MAX_LABELS = 40

/** Why a request may not go to a model, or null if it may. Runs before anything leaves the phone. */
internal fun plannerInputError(goal: String, labels: List<String>): PlannerError? {
    val distinct = labels.toSortedSet(String.CASE_INSENSITIVE_ORDER).size == labels.size
    val readable = goal.isVisibleValue(MAX_GOAL) && labels.all { it == it.trim() && it.isVisibleValue(MAX_LABEL) }
    if (!readable || !distinct || labels.size > PLANNER_MAX_LABELS) return PlannerError.INVALID_INPUT
    val request = ParsedRequest(goal)
    return when {
        request.command == Command.Stop -> PlannerError.INVALID_INPUT
        labels.any { controlLabel(it) == null } || !request.canShare(labels) -> PlannerError.REFUSED
        else -> null
    }
}

/**
 * One step from the fields a model filled in, or null if any of them is not what was asked for.
 * [later] is the user's own step in this place. Its target may be on a screen not seen yet.
 */
internal fun plannerStep(
    fields: Map<String, String>, goal: String, labels: List<String>, later: ControlStep? = null
): ControlStep? {
    fun target(field: String): String? {
        val label = fields[field] ?: return null
        val named = when (later) {
            is ControlStep.Tap -> field == "tap" && !later.hold && later.label == label
            is ControlStep.Type -> field == "type" && later.label == label
            else -> false
        }
        return label.takeIf { named || it in labels }
    }
    return when (fields.keys) {
        setOf("tap") -> target("tap")?.let { ControlStep.Tap(it) }
        setOf("point") -> target("point")?.let { ControlStep.Point(it) }
        setOf("scroll") -> ScrollDirection.entries.find { it.name.lowercase() == fields["scroll"] }?.let { ControlStep.Scroll(it) }
        setOf("open") -> Destination.entries.find { it.name == fields["open"] }?.let { ControlStep.Open(it) }
        setOf("search", "query") -> {
            val site = SearchSite.entries.find { it.name == fields["search"] }
            // With a screen in view, the request is about that screen.
            if (site == null || labels.isNotEmpty()) null else ControlStep.Open(WebSearch(site, fields.getValue("query")))
        }
        setOf("type", "text") -> {
            val text = fields.getValue("text")
            // A model may place the user's words, never write its own.
            target("type")?.takeIf { text.isVisibleValue(MAX_ENTRY) && containsPlannerLiteral(goal, text) }
                ?.let { ControlStep.Type(it, text) }
        }
        else -> null
    }
}

/** The whole plan, or an exception. One bad step makes the others untrustworthy too. */
internal fun parseSteps(content: String, goal: String, labels: List<String>): List<ControlStep> {
    val plan = (StrictJson.parse(content) as JSONArray).objects()
    require(plan.size <= MAX_STEPS)
    val asked = if (labels.isEmpty()) null else controlSteps(goal)
    val steps = plan.mapIndexed { place, step ->
        val fields = step.keys().asSequence().associateWith { step.get(it) as String }
        requireNotNull(plannerStep(fields, goal, labels, if (place == 0) null else asked?.getOrNull(place)))
    }
    require(steps.size <= 1 || steps.none { it is ControlStep.Open })
    return steps
}
