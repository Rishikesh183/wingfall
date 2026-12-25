package app.wingfall

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Spanned
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import java.time.Instant

// "Work it out" in another app's text menu: sums, measurements and meeting times, answered on the phone.

private const val LONGEST_SELECTION = 120

/** Another app starts this, so anything beyond a short piece of plain text is turned away. */
private fun Intent.selectedText(): String? {
    val extras = listOf(data, clipData, selector)
    val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
    val expected = action == Intent.ACTION_PROCESS_TEXT && type == "text/plain" && extras.all { it == null } &&
        flags and (grants or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
    if (!expected) return null
    // Reading the extra unpacks whatever the other app put there, which can throw.
    val chosen = runCatching { getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) }.getOrNull()
    return when {
        chosen == null || chosen.isEmpty() || chosen.length > LONGEST_SELECTION -> null
        chosen is Spanned && runCatching { chosen.hasAmbiguousFormatting() }.getOrDefault(true) -> null
        else -> runCatching { chosen.toString().trim(' ') }.getOrNull()
    }
}

internal fun selectionAnswer(request: Intent): String? {
    val text = request.selectedText() ?: return null
    return convertSelectedUnits(text) ?: calculate(text)
        ?: worldClockAnswer(text, Instant.now(), meetingsOnly = true)
}

class SelectionActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // The text in the other app is never replaced.
        setResult(RESULT_CANCELED)
        window.applyCapturePolicy()
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        val request = intent
        setIntent(Intent())
        // An answer is shown once. Turning the phone closes it.
        if (state != null) finish() else show(selectionAnswer(request))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        finish()
    }

    private fun show(answer: String?) = with(ControlViews(this)) {
        val severalLines = answer != null && '\n' in answer
        val result = label(R.string.selection_unsupported, if (severalLines) 17 else if (answer == null) 20 else 30, primaryText).apply {
            id = R.id.selection_answer
            if (!severalLines) typeface = strong
            if (answer != null) text = if (severalLines) answerText(answer, mint) else answer
        }
        val done = button(R.string.close, R.id.selection_close, mint).apply { setOnClickListener { finish() } }
        val note = if (answer == null) R.string.selection_examples else R.string.selection_note
        setContentView(panel {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            // A long answer scrolls, and the button stays within reach.
            addView(ScrollView(context).apply {
                addView(column().apply {
                    line(title(R.string.selection_action, 14).apply { setTextColor(mint) }, 0)
                    line(result, 8)
                    line(label(note, 14), 8)
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
            line(done, 18)
        })
        window.setLayout(dp((config.screenWidthDp - 32).coerceIn(1, 460)), WRAP_CONTENT)
    }
}
