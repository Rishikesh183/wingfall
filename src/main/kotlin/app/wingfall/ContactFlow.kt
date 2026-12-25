package app.wingfall

// The request and the Android destination are fixed before opening the composer.
internal class DraftWait(private val target: MessageDestination, private val text: String, started: Long) {
    enum class Result { WAIT, PREVIEW, HANDOFF }
    private val deadline = started + 12_000L
    private var terminal = false
    private var observedWindow: SelectionSource? = null
    private var sawDraft = false

    fun check(now: Long, chat: ChatState?): Result {
        if (terminal) return Result.HANDOFF
        val next = when {
            now >= deadline -> Result.HANDOFF
            // After finding our conversation, never resume on a stale reappearance.
            observedWindow != null && (chat == null || observedWindow != chat.source ||
                !target.matches(chat.title) || sawDraft && chat.body != text) -> Result.HANDOFF
            chat == null -> Result.WAIT
            chat.source.packageName != target.pkg -> Result.HANDOFF
            chat.readyFor(target, text) -> Result.PREVIEW
            // An unrelated editor can be an old chat during the intent transition. Never alter it.
            chat.body.isNotEmpty() && target.matches(chat.title) && chat.body != text -> Result.HANDOFF
            else -> Result.WAIT
        }
        if (chat != null && target.matches(chat.title)) {
            observedWindow = chat.source
            if (chat.body == text) sawDraft = true
        }
        terminal = next != Result.WAIT
        return next
    }
}

internal enum class ContactRoute { CALL, DIALER, VIEW_CHAT }

// Permission is checked again at dispatch. Never upgrade a dialer preview to a call.
internal class ContactPreview(
    command: ContactCommand, private val target: MessageDestination, private val source: SelectionSource,
    phonePermission: Boolean, quick: Boolean, started: Long
) {
    val route = when (command) {
        is PhoneCall -> if (phonePermission) ContactRoute.CALL else ContactRoute.DIALER
        is ChatLookup -> ContactRoute.VIEW_CHAT
        else -> error("Messages have a separate draft review")
    }
    val review = route == ContactRoute.CALL || !quick
    private val expires = started + 25_000L
    private var used = false

    fun consume(now: Long, current: SelectionSource?, destination: MessageDestination?,
                allowed: Boolean, approved: Boolean): ContactRoute? {
        if (used) return null
        used = true
        if (now >= expires || current != source || target != destination ||
            review && !approved || route == ContactRoute.CALL && !allowed) return null
        return route
    }
}
