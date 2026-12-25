package app.wingfall

import android.text.Spanned
import android.text.style.CharacterStyle
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.view.KeyEvent
import android.widget.EditText

private val meaningfulStyles = listOf(
    SuperscriptSpan::class, SubscriptSpan::class, StrikethroughSpan::class, ReplacementSpan::class)

/** Whether losing the styling would change what this says. Pasted 10⁻² would otherwise turn into 10-2. */
internal fun Spanned.hasAmbiguousFormatting(): Boolean = getSpans(0, length, CharacterStyle::class.java)
    .map(CharacterStyle::getUnderlying).any { style -> meaningfulStyles.any { it.isInstance(style) } }

private val enterKeys = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)

/** Runs [submit] once, whether the keyboard sends its action button or a real Enter key is pressed and let go. */
internal fun EditText.onEditorSubmit(button: Int, submit: () -> Unit) = setOnEditorActionListener { _, action, key ->
    val meant = if (key == null) action == button else key.keyCode in enterKeys
    val finished = key == null || key.action == KeyEvent.ACTION_UP && !key.isCanceled
    if (meant && finished) submit()
    meant
}
