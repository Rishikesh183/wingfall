package app.wingfall

// "How long is Blue in Green?" is answered from the row on screen, without asking a model.

private val lengthQuestions: List<Regex> = run {
    val please = "(?:(?:can|could|would) you +)?(?:please +)?"
    val tell = "(?:tell me|give me|show me|what(?:['’]s| is))"
    val length = "(?:duration|runtime|run time|running time|playback time|track length)"
    val title = "(.+?)"
    listOf(
        "${please}how long (?:does|will) +$title +(?:run|play|last)",
        "$please$tell +(?:the +)?$length +(?:of|for) +$title",
        "$please$tell +$title['’]s +$length",
        "$title +(?:कितना लंबा है|कितने मिनट का है|ఎంత సేపు ఉంది|ఎన్ని నిమిషాలు)"
    ).map { Regex(it, RegexOption.IGNORE_CASE) }
}

/** What the user wants to know the length of. */
internal fun contextualDurationTitle(goal: String): String? {
    if (goal.isEmpty() || goal.length > MAX_GOAL) return null
    val question = goal.trim().trimEnd(*"?.!।".toCharArray()).trimEnd()
    for (form in lengthQuestions) form.matchEntire(question)?.let { return it.groupValues[1] }
    return null
}
