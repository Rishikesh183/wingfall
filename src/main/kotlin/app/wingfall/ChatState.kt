package app.wingfall

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo as Node

internal data class ChatState(val source: SelectionSource, val title: String, val body: String, val canSend: Boolean) {
    fun readyFor(destination: MessageDestination, text: String) =
        destination.pkg == source.packageName && destination.matches(title) && body == text && canSend

    fun matchesApproval(preview: ChatState, text: String) =
        source == preview.source && title == preview.title && body == text && canSend &&
            (preview.body.isEmpty() || preview.body == text)
}

// WhatsApp can surround a title with layout direction marks. Never strip internal characters.
internal fun chatTitle(raw: String?): String? =
    raw?.trim(' ', '\u200e', '\u200f')?.takeIf { it.isVisibleValue(100) }

internal fun validComposer(whatsApp: Boolean, editable: Boolean, widget: String?, body: String) =
    editable || whatsApp && body.isNotEmpty() && widget == "android.widget.EditText"

private class ChatIds(val title: String, val editor: String, val button: String, vararg val extras: String)
private val whatsapp = ChatIds("conversation_contact_name", "entry", "send",
    "quoted_message_frame", "attachment_preview", "edit_message_container", "reply_layout")
private val googleMessages = ChatIds("conversation_name", "compose_message_text", "send_message_button_container",
    "attachment_preview", "attachment_preview_container", "reply_preview", "edit_message_banner")

// Unknown versions and other SMS clients retain the native compose handoff. Never look for a
// generic "Send" label in a conversation or dispatch a coordinate gesture.
private fun chatIds(pkg: String) = when (pkg) {
    ChatApp.WHATSAPP.pkg, ChatApp.BUSINESS.pkg -> whatsapp
    "com.google.android.apps.messaging" -> googleMessages
    else -> null
}

internal class ChatControls(val state: ChatState, private val editor: Node, private val send: Node?) {
    fun fill(text: String, running: () -> Boolean): Boolean {
        if (!editor.refresh() || !editor.isVisibleToUser || !editor.isEditable || editor.isPassword ||
            !editor.isEnabled || !editor.isShowingHintText && !editor.text.isNullOrEmpty()) return false
        return running() && editor.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
    }

    fun click(text: String, running: () -> Boolean): Boolean {
        val button = send ?: return false
        if (!editor.refresh() || editor.isShowingHintText || editor.text?.toString() != text ||
            !editor.isVisibleToUser || !editor.isEnabled || editor.isPassword) return false
        return button.refresh() && button.sendButton() && running() && button.performAction(Node.ACTION_CLICK)
    }
}

private fun Node.sendButton() = isVisibleToUser && isEnabled && isClickable &&
    contentDescription?.toString()?.lowercase() in setOf("send", "send message", "send sms", "send sms message",
        "send rcs message", "send text message", "发送")

// Record only the check in progress. Never carry UI text or nodes into diagnostics.
internal enum class ChatCheck { FOREGROUND, APP, WINDOW, TITLE, EDITOR, EXTRAS, COMPOSER, BUTTON, FOCUS, READY }

// A receipt only reads the title and an empty box after Send, so it skips the composer check meant for drafts.
internal fun <T> ControlService.withChat(
    source: SelectionSource, checking: (ChatCheck) -> Unit = {}, receipt: Boolean = false, read: (ChatControls) -> T
): T? {
    checking(ChatCheck.APP)
    val ids = chatIds(source.packageName) ?: return null
    val nodes = mutableListOf<Node>()
    return try {
        checking(ChatCheck.WINDOW)
        if (Build.VERSION.SDK_INT >= 33) clearCache()
        tree.active { window ->
            if (source.windowId != window.id) return@active null
            val root = window.root?.also(nodes::add) ?: return@active null
            val pkg = source.packageName
            if (root.packageName?.toString() != pkg) return@active null
            fun find(id: String): Node? {
                val full = "$pkg:id/$id"
                val found = root.findAccessibilityNodeInfosByViewId(full).also(nodes::addAll)
                    .filter { it.isVisibleToUser }
                require(found.size <= 1)
                return found.singleOrNull()?.also {
                    require(it.windowId == source.windowId && it.packageName?.toString() == pkg &&
                        it.viewIdResourceName == full && !it.isPassword)
                }
            }
            checking(ChatCheck.TITLE)
            val header = find(ids.title) ?: (if (ids == googleMessages) find("action_bar_title") else null)
                ?: return@active null
            val title = chatTitle(header.text?.toString()) ?: return@active null
            checking(ChatCheck.EDITOR)
            val editor = find(ids.editor) ?: return@active null
            if (!editor.isEnabled) return@active null
            checking(ChatCheck.EXTRAS)
            if (ids.extras.any { find(it) != null }) return@active null
            checking(ChatCheck.COMPOSER)
            val body = if (editor.isShowingHintText) "" else editor.text?.toString().orEmpty()
            // Some native composers omit the editable flag on an intent-prefilled draft.
            // Never fill such a field. Verify the exact app-owned EditText and its nonempty draft.
            if (!receipt && !validComposer(ids == whatsapp, editor.isEditable, editor.className?.toString(), body)) return@active null
            checking(ChatCheck.BUTTON)
            val button = find(ids.button)?.takeIf { it.sendButton() } ?: if (ids == googleMessages) {
                // Some versions render the button in Compose without a view ID. Only search
                // inside the editor's compose view, and require a unique, exact send role.
                val compose = find("compose_view")
                val fields = compose?.findAccessibilityNodeInfosByViewId("$pkg:id/compose_message_text")?.also(nodes::addAll)
                if (fields?.singleOrNull() != editor) null
                else compose.findAccessibilityNodeInfosByText("Send").also(nodes::addAll)
                    .singleOrNull { it.windowId == source.windowId && it.packageName?.toString() == pkg && it.sendButton() }
            } else null
            checking(ChatCheck.FOCUS)
            if (!header.refresh() || !header.isVisibleToUser || title != chatTitle(header.text?.toString()) ||
                tree.selectionSource() != source) return@active null
            checking(if (button == null) ChatCheck.BUTTON else ChatCheck.READY)
            read(ChatControls(ChatState(source, title, body, button != null), editor, button))
        }
    } catch (failure: RuntimeException) {
        traceStep("chat observation exception=${failure.javaClass.simpleName}")
        null
    } finally {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT < 33) nodes.forEach { it.recycle() }
    }
}
