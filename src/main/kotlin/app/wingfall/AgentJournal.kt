package app.wingfall

import kotlin.random.Random

private const val WAITS_IN_A_ROW = 3
private const val MISTAKES_IN_A_ROW = 2
private const val ADVICE_LENGTH = 640

// How much of the older steps the model still gets to read
private const val OLDER_STEPS = 14
private const val OLDER_STEP_LENGTH = 80
private const val OLDER_LENGTH = 1_200

/**
 * What has happened in a task so far. The model reads it as [history], and it keeps the task from going
 * round in circles. Something counts as progress only once its result has been seen on the screen.
 */
internal class AgentJournal {
    private class Entry(val text: String, val proven: Boolean = true)

    /** Something that was tried and shouldn't be tried again. */
    private sealed interface Try {
        data class Step(val page: Int, val step: AgentAction) : Try
        /** Opening the search of an app. The page around the button may look different every time. */
        data class SearchButton(val app: String, val button: String) : Try
    }

    /** A control that did nothing. It is known by its name, since numbers change from screen to screen. */
    private data class Dead(val app: String, val window: Int, val view: String?, val name: String)

    private val entries = ArrayList<Entry>()
    private val tried = HashSet<Try>()
    private var latest = emptyList<Try>()
    private val dead = HashSet<Dead>()
    private val network = NetworkRetries()
    private var chosenTab: String? = null
    private var waits = 0
    private var mistakes = 0

    var turns = 0
        private set
    var progressed = false
        private set
    /** What went wrong since the last progress, for the model. */
    var feedback: String? = null
        private set

    /** False once a task has used up its turns. */
    fun nextTurn(): Boolean = (turns < AGENT_TURN_LIMIT).also { if (it) turns++ }

    // ---- What the model gets to read

    /** The latest steps in full. All others share the first line, so that a long task isn't forgotten. */
    val history: List<String> get() {
        val texts = entries.map(Entry::text)
        if (texts.size <= AGENT_HISTORY_LIMIT) return texts
        val older = entries.size - (AGENT_HISTORY_LIMIT - 1)
        val done = entries.take(older).filter(Entry::proven).takeLast(OLDER_STEPS)
        val summary = if (done.isEmpty()) "no verified changes" else done.joinToString("; ") { it.text.take(OLDER_STEP_LENGTH) }
        return listOf("Earlier, $older steps (past, not current screen): $summary".take(OLDER_LENGTH)) + texts.drop(older)
    }

    fun observed(summary: String, result: String) {
        entries += Entry("$summary → $result")
        progressed = true
        // From here on, everything starts afresh.
        feedback = null
        waits = 0
        mistakes = 0
    }

    /** Android carried it out, but nothing seems to have come of it. */
    fun accepted(summary: String) {
        entries += Entry("$summary → accepted, no visible label changed", proven = false)
    }

    fun noEffect(screen: AgentScreen, target: ControlTarget, summary: String) {
        dead += screen.identify(target)
        accepted(summary)
    }

    /** An app may already open on the tab that the user asked for. The model should know that nothing is left to tap. */
    fun rememberSelection(screen: AgentScreen, goal: String, applications: List<String> = emptyList()) {
        val expected = progressed || applications.isEmpty() || applications.any { it.equals(screen.app, ignoreCase = true) }
        if (!expected) return
        val chosen = screen.items.mapNotNullTo(HashSet()) { item ->
            val tab = item.target
            item.label.takeIf { tab.selected && !tab.editor && tab.label == it && goal.mentions(it) }
        }.singleOrNull()
        val note = chosen?.let { "Observed ${screen.app} with $it selected" }
        if (note != null && note != chosenTab) entries += Entry(note)
        chosenTab = note
    }

    // ---- What was tried

    private fun AgentScreen.identify(target: ControlTarget) =
        Dead(source.packageName, source.windowId, target.node.viewId, target.label.lowercase())

    /** The numbers on [screen] of the controls that did nothing before. */
    fun unavailable(screen: AgentScreen?): List<Int> {
        if (screen == null || dead.isEmpty()) return emptyList()
        return screen.items.filter { it.target.clickable && screen.identify(it.target) in dead }.map { it.id }
    }

    /** The step without what makes no difference to what happens on the screen. */
    private fun AgentAction.bare(): AgentAction = when (this) {
        is AgentAction.Tap -> copy(finishOnSelection = false)
        is AgentAction.Open -> AgentAction.Open(app)
        is AgentAction.DefaultApp -> copy(launchOnly = false)
        is AgentAction.AppSearch -> copy(resultsOnly = false)
        is AgentAction.Navigate -> copy(follow = false)
        else -> this
    }

    private fun tries(screen: AgentScreen?, step: AgentAction): List<Try> =
        listOfNotNull(Try.Step(screen?.fingerprint() ?: 0, step.bare()), screen?.searchButton(step))

    private fun AgentScreen.searchButton(step: AgentAction): Try? {
        val button = (step as? AgentAction.Tap)?.let { item(it.id) }?.target ?: return null
        val name = button.label.lowercase()
        val searching = source.targets.any { it.editor && it.isSearchControl() }
        return if (searching || button.editor || name !in searchLabels) null
            else Try.SearchButton(source.packageName, button.node.viewId ?: name)
    }

    fun repeated(screen: AgentScreen?, action: AgentAction): Boolean =
        tries(screen, action).any(tried::contains) || action is AgentAction.Tap && action.id in unavailable(screen)

    /** Notes that [action] is about to be tried. False if there is no point in that. */
    fun begin(screen: AgentScreen?, action: AgentAction): Boolean {
        if (action == AgentAction.Wait) return ++waits <= WAITS_IN_A_ROW
        if (repeated(screen, action)) return false
        latest = tries(screen, action)
        tried += latest
        return true
    }

    /** Takes [begin] back. Only for a step that was never sent, since a tap must not happen twice. */
    fun unattempted(screen: AgentScreen, action: AgentAction) {
        tried -= tries(screen, action).toSet()
    }

    /** The step that [begin] was last called for was cut short before anything was sent. */
    fun interrupted() {
        tried -= latest.toSet()
        latest = emptyList()
    }

    /** Words were typed into the search of [app], so opening it again would start a new search. */
    fun searched(app: String) {
        tried.removeAll { it is Try.SearchButton && it.app == app }
    }

    // ---- What went wrong

    /** Tells the model about a mistake. False once it has made too many of them in a row. */
    fun retry(issue: String): Boolean {
        val earlier = feedback
        feedback = if (earlier == null) issue else "$earlier | $issue".takeLast(ADVICE_LENGTH)
        return ++mistakes <= MISTAKES_IN_A_ROW
    }

    /** Tells the model about something that isn't its mistake. */
    fun advise(advice: String) {
        feedback = advice
    }

    fun transportDelay(error: PlannerError?, retryAfterMs: Long?, nowMs: Long, random: Random = Random.Default): Long? =
        network.next(error, retryAfterMs, nowMs, random)
}
