package app.wingfall

/** What a request on Tidepool can lead to. */
sealed interface Action {
    data class Handoff(val destination: PhoneTask) : Action
    data class Timer(val seconds: Int) : Action
}

internal data class LaunchApp(val target: LaunchableApp) : Action

/** Whether the request itself was clear enough to skip the preview. */
internal fun Action.canRunDirectly(command: Command?, timerRunning: Boolean): Boolean = when (command) {
    is Command.Timer -> this is Action.Timer && !timerRunning
    is Command.Launch -> this is Action.Handoff && destination is Destination
    else -> false
}

/**
 * Holds what the user was shown until they confirm it.
 * A confirmation works once, for exactly the same request, within [LIFETIME_MS].
 */
class Session(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    companion object {
        const val LIFETIME_MS = 45_000L
    }

    private class Shown(val request: String, val action: Action, val at: Long)

    private var shown: Shown? = null

    val hasPendingWork: Boolean get() = shown != null
    val isTimerPreview: Boolean get() = shown?.action is Action.Timer

    /** Anything new, even an edit that is undone again, takes the approval away. */
    fun cancel() {
        shown = null
    }

    private fun <T : Action> show(request: String, action: T): T {
        shown = Shown(request, action, now())
        return action
    }

    fun preview(command: String): Action? = preview(ParsedRequest(command))

    internal fun preview(request: ParsedRequest, phrase: Destination? = null): Action? {
        cancel()
        if (isAppRequest(request.text)) return null
        val action = when (val command = request.command) {
            is Command.Launch -> Action.Handoff(command.destination)
            is Command.Timer -> Action.Timer(command.seconds)
            null -> phrase?.let { Action.Handoff(it) }
            else -> null
        }
        return action?.let { show(request.text, it) }
    }

    internal fun previewApp(command: String, target: LaunchableApp): LaunchApp? {
        cancel()
        val name = requestedApp(command) ?: return null
        return if (resolveApp(name, listOf(target)) == target) show(command, LaunchApp(target)) else null
    }

    fun confirm(command: String): Action? {
        val approved = shown
        cancel()
        return approved?.takeIf { it.request == command && now() - it.at in 0 until LIFETIME_MS }?.action
    }
}
