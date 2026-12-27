package app.wingfall

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod.AccessibilityInputConnection
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import java.security.MessageDigest

/** Remembers which words were in a search field by their hash, to notice any change without keeping them. */
internal class SearchField(val node: ControlNode, value: String) {
    private val hash = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())

    override fun hashCode() = node.hashCode()
    override fun equals(other: Any?) = other is SearchField && other.node == node && other.hash.contentEquals(hash)
}

private fun AccessibilityService.isTyping(node: Node): Boolean {
    val focus = findFocus(Node.FOCUS_INPUT)
    val here = focus == node
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT < 33 && focus !== node) focus?.recycle()
    return here
}

private fun Node.isBlankField() = emptyEditor(text, hintText, isShowingHintText)
private fun Node.offers(action: Int) = actionList.any { it.id == action }

/** The keyboard's connection to one field. */
@RequiresApi(33)
private class Typing(private val service: AccessibilityService, private val info: EditorInfo, val line: AccessibilityInputConnection) {
    /** What the big key of the keyboard does here. */
    val key get() = info.imeOptions and EditorInfo.IME_MASK_ACTION
    /** Android starts a new session whenever the field changes in some way. */
    fun current() = service.inputMethod?.currentInputEditorInfo === info
    fun sameAs(other: Typing?) = other != null && other.info === info
}

/**
 * While suggestions load below a search box, Android may name them as what has the focus. The keyboard knows better:
 * it is connected to [node] if it has the same text in a field with the same hint.
 */
@RequiresApi(33)
private fun AccessibilityInputConnection.holdsTextOf(node: Node, info: EditorInfo): Boolean {
    val words = node.text?.toString().orEmpty()
    val hint = node.hintText?.toString().orEmpty()
    if (words.isBlank() || words.length > MAX_ENTRY || hint.isBlank() || info.hintText?.toString() != hint) return false
    val held = getSurroundingText(MAX_ENTRY + 1, MAX_ENTRY + 1, 0) ?: return false
    return held.offset <= 0 && held.text.toString() == words
}

/** Some shops and browsers put "Go" on the key of their search box. Elsewhere that could submit anything. */
private fun Node.isSearchBox() = listOf(hintText, contentDescription, viewIdResourceName?.substringAfterLast('/'))
    .any { it?.contains("search", ignoreCase = true) == true }

@RequiresApi(33)
private fun AccessibilityService.typingIn(node: Node, toSearch: Boolean): Typing? {
    val usable = node.run { isFocused && isEditable && isEnabled && isVisibleToUser && !isPassword && !privateInput(inputType) }
    val keyboard = inputMethod?.takeIf { usable && it.currentInputStarted } ?: return null
    val info = keyboard.currentInputEditorInfo ?: return null
    if (info.packageName != node.packageName?.toString()) return null
    if (privateInput(info.inputType) || privateControl(info.hintText?.toString())) return null
    val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
    val searches = action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO && node.isSearchBox()
    val searchKey = searches && info.actionLabel.isNullOrEmpty() && info.actionId == 0
    if (toSearch && !searchKey) return null
    val line = keyboard.currentInputConnection ?: return null
    if (!isTyping(node) && !(toSearch && line.holdsTextOf(node, info))) return null
    return Typing(this, info, line).takeIf { it.current() }
}

@RequiresApi(33)
internal fun AccessibilityService.searchField(node: Node, id: ControlNode): SearchField? {
    val words = node.text?.toString()
    if (words == null || node.isShowingHintText || typingIn(node, toSearch = true) == null) return null
    return if (words.isVisibleValue(MAX_ENTRY) && !privateControl(words)) SearchField(id, words) else null
}

/** Presses the keyboard's search key, if [node] still holds the words in [field]. [refresh] throws if it became private. */
@RequiresApi(33)
internal fun AccessibilityService.submitSearch(
    node: Node, field: SearchField, running: () -> Boolean, refresh: () -> Unit
): Boolean {
    val typing = typingIn(node, toSearch = true)
    if (typing == null || !running()) return false
    refresh()
    val unchanged = searchField(node, field.node) == field
    if (!unchanged || !running() || !typing.current()) return false
    typing.line.performEditorAction(typing.key)
    return true
}

private const val PATIENCE_MS = 650L

/**
 * Puts [value] into an empty field, directly or, if the app doesn't support that, through the
 * keyboard. [refresh] updates the node and says if it is still the right one. This may wait a
 * moment for the focus to arrive, so it belongs on the thread that reads the screen.
 */
internal fun AccessibilityService.enterText(
    node: Node, value: String, allowIme: Boolean, running: () -> Boolean, refresh: () -> Boolean
): Boolean {
    if (!running()) return false
    val focusing = node.isFocused || node.offers(Node.ACTION_FOCUS) && node.performAction(Node.ACTION_FOCUS)
    if (!focusing) return false
    val end = SystemClock.elapsedRealtime() + PATIENCE_MS
    var focused = node.isFocused
    var set = false
    while (true) {
        if (!running() || !refresh()) return false
        // The user moved on to something else.
        if (focused && !node.isFocused) return false
        focused = node.isFocused
        // Some apps take the text but claim that they didn't.
        if (!node.isBlankField()) return set && !node.isShowingHintText && node.text?.toString() == value
        if (focused) {
            if (!set && node.offers(Node.ACTION_SET_TEXT)) {
                if (!running()) return false
                if (!isTyping(node)) {
                    // The focus may still be on its way. Nothing is typed before it has arrived.
                    if (SystemClock.elapsedRealtime() >= end) return false
                    SystemClock.sleep(30)
                    continue
                }
                val text = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                if (node.performAction(Node.ACTION_SET_TEXT, text)) return true
                set = true
            } else {
                if (!allowIme || Build.VERSION.SDK_INT < 33) return false
                typingIn(node, toSearch = false)?.let { return typeWithKeyboard(node, value, it, running, refresh) }
            }
        }
        SystemClock.sleep(30)
        if (SystemClock.elapsedRealtime() >= end) return false
    }
}

@RequiresApi(33)
private fun AccessibilityService.typeWithKeyboard(
    node: Node, value: String, typing: Typing, running: () -> Boolean, refresh: () -> Boolean
): Boolean {
    val before = typing.line.getSurroundingText(1, 1, 0) ?: return false
    val empty = before.text.isEmpty() && before.selectionStart == 0 && before.selectionEnd == 0
    if (!empty || !running() || !refresh() || !node.isBlankField()) return false
    if (!typing.sameAs(typingIn(node, toSearch = false)) || !running() || !typing.current()) return false
    typing.line.commitText(value, 1, null)
    return true
}
