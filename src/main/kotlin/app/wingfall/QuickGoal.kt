package app.wingfall

private val quickOpen = Regex("""(?:open|launch)(?: app)? +(.+)""", RegexOption.IGNORE_CASE)
private val appQuery = Regex("""(?:open +(.+?) +and +search(?: +for)?|search +(.+?) +for) +(.+)""", RegexOption.IGNORE_CASE)
private val appSuffix = Regex("""(?:search(?: +for)?|find) +(.+?) +(?:on|in) +(.+)""", RegexOption.IGNORE_CASE)
private val quickTab = Regex(
    """(?:open|launch) +(.+?) +(?:and|then|and then) +(go to|show me|select|point to|tap) +(?:the +)?(.+?)(?: +tab)?""",
    RegexOption.IGNORE_CASE
)
private val screenQuestion = Regex(
    """(?:(?:what(?:['’]s| is) (?:on (?:my|this|the) screen|visible here)|what (?:am i looking at|do you see))|""" +
        """(?:read|summarize|describe|explain) (?:this (?:page|screen|image|photo)|(?:my|the) screen))(?:[?!])?""",
    RegexOption.IGNORE_CASE
)

private fun directStep(goal: String) = controlSteps(goal)?.singleOrNull()?.takeIf {
    it is ControlStep.Scroll || it is ControlStep.Point || it is ControlStep.Tap && !it.hold && it.label.safeActionLabel()
}

// Use the complete target set to rule out duplicates hidden by the model's row limit.
internal fun AgentScreen.quickControl(goal: String): AgentAction? {
    if (source.requiresPerson()) return null
    val step = directStep(goal) ?: return null
    val target = source.targets.singleOrNull {
        it.available && when (step) {
            is ControlStep.Scroll -> step.direction in it.scrollActions
            is ControlStep.Tap -> it.clickable && !it.editor && it.label.equals(step.label, true)
            is ControlStep.Point -> !it.editor && it.label.equals(step.label, true)
            else -> false
        }
    } ?: return null
    val row = items.singleOrNull { it.target == target } ?: return null
    return when (step) {
        is ControlStep.Point -> AgentAction.Point(row.id)
        is ControlStep.Scroll -> AgentAction.Scroll(step.direction, row.id)
        is ControlStep.Tap -> AgentAction.Tap(row.id).takeIf { row.tapDecision(goal, screen = source) == Decision.DIRECT }
        else -> null
    }
}

// Resolve only complete, literal commands. The same preview and dispatch checks apply to local actions.
internal fun quickGoal(goal: String): AgentAction? {
    // Shortcuts would take "don't install it" for a part of the name or topic.
    if (goal.withoutFinalLimit() != goal) return null
    val stages = taskStages(goal)
    val phrase = goal.replaceFirst(Regex("^please +", RegexOption.IGNORE_CASE), "").removeSuffix(".")
    if (stages.size > 2 || stages.size == 2 && !quickTab.matches(phrase) &&
        !(phrase.startsWith("open ", true) && appQuery.matches(phrase))) return null
    val navigation = when (phrase.lowercase()) {
        "go home", "show home screen" -> SystemNavigation.HOME
        "go back" -> SystemNavigation.BACK
        "hide keyboard", "hide the keyboard" -> SystemNavigation.HIDE_KEYBOARD
        "show recent apps", "open recents" -> SystemNavigation.RECENTS
        "show notifications", "open notifications" -> SystemNavigation.NOTIFICATIONS
        "open quick settings" -> SystemNavigation.QUICK_SETTINGS
        else -> null
    }
    if (navigation != null) return AgentAction.Navigate(navigation)
    if (screenQuestion.matches(phrase) || directStep(phrase) != null) return AgentAction.Inspect
    quickTab.matchEntire(phrase)?.destructured?.let { (app, verb, target) ->
        if (requestedApp("launch app $app") == app && requestedLabel(target) == target && target.safeActionLabel())
            return AgentAction.Open(app, target, pointOnly = verb.equals("point to", true))
    }
    webSearch(phrase, requireSite = true)?.let { search ->
        return AgentAction.Search(search, resultsOnly = true).takeIf { search.agentDecision(goal) == Decision.DIRECT }
    }
    fun inApp(app: String, topic: String): AgentAction.AppSearch? {
        if (requestedApp("launch app $app") != app || !validWebQuery(topic) || privateControl(topic) ||
            app.lowercase() in setOf("the web", "here", "this app", "my phone", "google", "youtube")) return null
        return AgentAction.AppSearch(app, topic, resultsOnly = true)
    }
    appQuery.matchEntire(phrase)?.destructured?.let { (opened, named, topic) ->
        return inApp(opened.ifEmpty { named }, topic)
    }
    appSuffix.matchEntire(phrase)?.destructured?.let { (topic, app) -> return inApp(app, topic) }
    val name = quickOpen.matchEntire(phrase)?.groupValues?.get(1)
    if (name != null && name.lowercase() !in setOf("it", "this", "that") &&
        !name.startsWith("the ", true) && requestedApp("launch app $name") == name) {
        return AgentAction.Open(name, launchOnly = true)
    }
    return null
}
