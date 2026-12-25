package app.wingfall

/** Everything a model may ask for. Each reply holds exactly one of these, for the screen it was shown. */
internal sealed interface AgentAction {
    /** Opens something else. [launchOnly] if that is all the user wanted, so the page need not be read. */
    sealed interface Launch : AgentAction {
        val launchOnly get() = false
    }

    // ---- Opening

    /** [target] is a tab or control in the app to go to next, and only to be shown if [pointOnly]. */
    data class Open(
        val app: String, val target: String? = null, val pointOnly: Boolean = false,
        override val launchOnly: Boolean = false
    ) : Launch
    data class AppSearch(val app: String, val query: String, val resultsOnly: Boolean = false) : Launch
    /** [browser] tries a search again outside of the app that failed at it. */
    data class Search(val request: WebSearch, val browser: Boolean = false, val resultsOnly: Boolean = false) : Launch
    data class DefaultApp(val handler: AndroidHandler, override val launchOnly: Boolean = false) : Launch
    data class Settings(val page: SettingsPage) : Launch {
        override val launchOnly get() = true
    }

    // ---- Looking

    data object Inspect : AgentAction
    data object Apps : AgentAction
    data class LocateApp(val app: String) : AgentAction
    data object Wait : AgentAction

    // ---- Using what is on screen. An id is the number of a row.

    data class Tap(val id: Int, val finishOnSelection: Boolean = false) : AgentAction
    data class Hold(val id: Int) : AgentAction
    data class Point(val id: Int) : AgentAction
    data class Type(val id: Int, val text: String, val submit: Boolean = false) : AgentAction
    data object Submit : AgentAction
    data class Scroll(val direction: ScrollDirection, val id: Int?) : AgentAction
    /** [direction] is where the finger goes, so the page moves the other way than with [Scroll]. */
    data class Swipe(val direction: ScrollDirection, val id: Int? = null) : AgentAction
    data class Drag(val from: Int, val to: Int) : AgentAction
    data class Navigate(val key: SystemNavigation, val follow: Boolean = false) : AgentAction

    // ---- Ending

    data class Answer(val text: String, val anchor: Int? = null) : AgentAction
    data class Draft(val subject: String, val body: String) : AgentAction
    data class Draw(val drawing: InkDrawing, val canvas: Int?) : AgentAction
    /** [evidence] is a label on screen which shows that the goal was reached. */
    data class Done(val evidence: String) : AgentAction
    data object Blocked : AgentAction
}

/** The longest reply that is still read, in characters. A detailed drawing needs the most. */
internal const val AGENT_REPLY_LIMIT = 16_384
/** How often a model may be asked within one task. */
internal const val AGENT_TURN_LIMIT = 60
internal const val AGENT_HISTORY_LIMIT = 10

/** What the model gets to know for its next step. */
internal data class AgentTurn(
    val goal: String,
    /** Null as long as the model has not been allowed to see the screen. */
    val screen: AgentScreen?,
    val history: List<String>,
    /** Installed apps that the goal mentions. */
    val applications: List<String>,
    /** Why the last step was not carried out. */
    val feedback: String? = null,
    val image: String? = null,
    val checkNumber: Boolean = false,
    val progressed: Boolean = false,
    val standalone: Boolean = false,
    val previous: PreviousExchange? = null,
    val availableApps: List<String> = emptyList(),
    val keyboard: Boolean = false,
    /** Passed on by the voice conversation. */
    val delegated: Boolean = false,
    val scope: ScopedTask? = null,
    val progress: TaskProgress? = null,
    /** Facts from earlier screens, in the model's own words. */
    val notes: List<String> = emptyList()
)

/** One reply: what to do next, and a fact to keep if the model gave one that may be kept. */
internal data class AgentReply(val action: AgentAction, val note: String?)
