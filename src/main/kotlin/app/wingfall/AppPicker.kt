package app.wingfall

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.scale
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged

/** A searchable list of installed apps. */
internal fun appPicker(activity: Activity, entries: List<LaunchableApp>, selected: (LaunchableApp) -> Unit): AlertDialog =
    AppPicker(activity, entries, selected).dialog

private class AppPicker(
    private val activity: Activity, entries: List<LaunchableApp>, private val selected: (LaunchableApp) -> Unit
) {
    private val apps = entries.distinct().filter { eligibleApp(it.label, it.packageName) }
    /** Counted once over all apps. Searching must not make one of two apps with the same name look like the only one. */
    private val sharedNames = apps.groupBy { it.label.lowercase() }.filterValues { it.size > 1 }.keys
    private val faint = activity.getColor(R.color.drift_night_muted)
    private val rows = Rows()

    private val help = note(R.string.app_help)
    private val list = ListView(activity).apply {
        isSaveEnabled = false
        // In a frame, because a list still leaves room for a header that is gone.
        addHeaderView(FrameLayout(activity).apply { addView(help) }, null, false)
        adapter = rows
    }
    val dialog: AlertDialog = AlertDialog.Builder(activity).setTitle(R.string.apps).setView(page())
        .setNegativeButton(R.string.close, null).create()

    init {
        list.setOnItemClickListener { _, row, _, _ -> choose(row.tag as? LaunchableApp) }
    }

    private fun dp(size: Int) = (size * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun page() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        // Which apps someone has and looks for is private.
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        addView(searchBox(), MATCH_PARENT, WRAP_CONTENT)
        val nothing = note(R.string.app_empty)
        nothing.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val results = FrameLayout(activity)
        results.addView(list, MATCH_PARENT, MATCH_PARENT)
        results.addView(nothing, MATCH_PARENT, WRAP_CONTENT)
        list.emptyView = nothing
        addView(results, LinearLayout.LayoutParams(MATCH_PARENT, dp(360), 1f))
    }

    private fun searchBox() = EditText(activity).apply {
        id = R.id.app_query
        setHint(R.string.app_search)
        textSize = 16f
        setTextColor(Color.WHITE)
        setHintTextColor(faint)
        minHeight = dp(52)
        isSaveEnabled = false
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        filters = arrayOf(InputFilter.LengthFilter(128))
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        doAfterTextChanged { search(it.toString().trim()) }
    }

    private fun note(words: Int) = TextView(activity).apply {
        setText(words)
        setTextColor(faint)
        setPadding(dp(4), dp(8), dp(4), dp(12))
    }

    private fun search(words: String) {
        help.isVisible = words.isEmpty()
        rows.shown = apps.filter { app -> listOf(app.label, app.packageName).any { it.contains(words, ignoreCase = true) } }
        list.setSelection(0)
    }

    private fun choose(app: LaunchableApp?) {
        if (app == null || !dialog.isShowing || resolveApp(app.label, apps) != app) return
        dialog.dismiss()
        selected(app)
    }

    private inner class Rows : BaseAdapter() {
        var shown = apps
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = shown[position].label.lowercase() !in sharedNames

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? TextView ?: newRow()
            val app = shown[position]
            val usable = isEnabled(position)
            val below = if (usable) app.packageName else activity.getString(R.string.app_duplicate, app.packageName)
            row.tag = app
            row.isEnabled = usable
            row.setTextColor(if (usable) Color.WHITE else faint)
            row.text = buildSpannedString {
                append(app.label).append('\n')
                scale(0.82f) { color(faint) { append(below) } }
            }
            return row
        }

        private fun newRow() = TextView(activity).apply {
            id = R.id.app_row
            textSize = 17f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(64)
            setPadding(dp(4), dp(9), dp(4), dp(9))
        }
    }
}
