package app.wingfall

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import java.time.LocalDate
import java.util.Locale
import kotlin.concurrent.thread

/** The speech language chosen for this run of the app. */
internal object VoicePreference {
    var language = SpeechLanguage.DEVICE
}

/** What the user would type to open this place. */
internal val Destination.example get() = "Open $title"

internal fun PhoneTask.displayName(context: Context): String = when (this) {
    is Destination -> title
    is WebSearch -> site.label
    is MapSearch -> context.getString(R.string.map)
    is CalendarDay -> context.getString(R.string.day)
}

/** What to ask before opening it. */
internal fun PhoneTask.question(context: Context): String {
    val (words, about: List<Any>) = when (this) {
        is Destination -> R.string.handoff_question to listOf(displayName(context))
        is MapSearch -> R.string.map_question to listOf(place)
        is CalendarDay -> R.string.calendar_question to listOf(date)
        is WebSearch -> R.string.web_search to listOf(displayName(context), query)
    }
    return context.getString(words, *about.toTypedArray())
}

/** A command to try. [words] are other things people might search for to find it. */
private class Example(val request: String, val words: String = "", val place: Destination? = null) {
    fun has(term: String) = listOf(request, words).any { it.contains(term, ignoreCase = true) }
}

private fun examples(): List<Example> {
    val tomorrow = LocalDate.now().plusDays(1)
    return listOf(
        Example("Set a timer for 5 minutes", "countdown timer"),
        // Sums and units
        Example("What is 15% of 80?", "percentage percent math"),
        Example("What is 18 times 4?", "calculate math arithmetic"),
        Example("Convert 5 miles to km", "distance units convert length"),
        Example("72 F to C", "temperature fahrenheit celsius"),
        Example("1000 sq ft to m²", "area square feet acres hectares"),
        Example("1.5 hours to minutes", "duration seconds weeks"),
        // Places and days
        Example("Search maps for Central Park", "place"),
        Example("Open calendar on $tomorrow", "date"),
        // This phone
        Example("How much battery is left?", "battery level"),
        Example("Is my phone charging?", "charging status"),
        Example("How much storage is free?", "free space"),
        Example("How long since boot?", "uptime"),
        Example("What Android version am I running?"),
        // Clocks
        Example("What time is it?", "local time"),
        Example("What time is it in Tokyo?", "world clock time zone UTC"),
        Example("9 am in Vancouver to Tokyo", "meeting time zone convert"),
        Example("What day is it today?", "today date")
    ) + Destination.entries.map {
        Example("Open ${it.title}", it.aliases.joinToString(" "), it)
    }
}

/** Tidepool's sheets. They rise from the bottom, one at a time, and keep Stop in reach while a timer runs. */
internal class CommandDialogs(
    private val activity: Activity,
    private val submit: (String) -> Unit,
    private val hasTimer: () -> Boolean,
    private val stopTimer: () -> Unit
) {
    private val ui = ControlViews(activity)
    private var current: AlertDialog? = null

    /** A click can still arrive from a sheet that has just been replaced. It must do nothing. */
    private val AlertDialog.live get() = this === current && isShowing

    fun dismiss() {
        val open = current
        current = null
        open?.dismiss()
    }

    // --- the sheet

    private fun body(fill: LinearLayout.() -> Unit) = ui.column().apply {
        setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        fill()
    }

    private fun scrolling(content: View) = ScrollView(activity).apply { addView(content) }

    private fun builder(title: Int, content: View? = null): AlertDialog.Builder =
        AlertDialog.Builder(activity).setView(content).setCustomTitle(ui.title(title, 22).apply {
            setPadding(ui.dp(22), ui.dp(20), ui.dp(22), ui.dp(4))
        })

    private fun open(sheet: AlertDialog, closed: () -> Unit = {}) {
        dismiss()
        current = sheet
        if (hasTimer()) sheet.setButton(AlertDialog.BUTTON_NEUTRAL, activity.getString(R.string.stop)) { _, _ ->
            if (sheet.live && hasTimer()) stopTimer()
        }
        sheet.setOnDismissListener {
            if (sheet === current) current = null
            closed()
        }
        sheet.window?.run {
            applyCapturePolicy()
            setGravity(Gravity.BOTTOM)
            setWindowAnimations(R.style.DriftSheet)
            // Lifts the button row above the keyboard. Insets do not reach a floating window.
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        sheet.show()
        sheet.window?.run {
            attributes = attributes.apply { y = ui.dp(10) }
            setLayout(ui.dp(minOf(540, ui.config.screenWidthDp - 20)), WRAP_CONTENT)
            setBackgroundDrawable(ui.shape(activity.getColor(R.color.drift_night), 28).apply {
                setStroke(ui.dp(1), ui.stroke)
            })
            decorView.clipToOutline = true
            // Covers every control inside, Android's own included.
            decorView.filterTouchesWhenObscured = true
        }
        sheet.paint(AlertDialog.BUTTON_POSITIVE, ui.mint)
        sheet.paint(AlertDialog.BUTTON_NEGATIVE, ui.surface)
        sheet.paint(AlertDialog.BUTTON_NEUTRAL, ui.rose)
        sheet.keepRoomForButtons()
    }

    private fun AlertDialog.paint(which: Int, color: Int) = getButton(which)?.run {
        isAllCaps = false
        typeface = ui.strong
        textSize = 15f
        minHeight = ui.dp(48)
        stateListAnimator = null
        setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8))
        setTextColor(ui.textOn(color))
        background = ui.ripple(color, 20)
        (layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.setMargins(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
            layoutParams = it
        }
    }

    /** Android reserves one row for the buttons, even when large text stacks them. */
    private fun AlertDialog.keepRoomForButtons() {
        val bar = getButton(AlertDialog.BUTTON_NEGATIVE)?.parent as? View ?: return
        // Lining the words up would push buttons with margins out of the row.
        (bar as? LinearLayout)?.isBaselineAligned = false
        val holder = bar.parent as? ScrollView ?: return
        bar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val needed = bottom - top + holder.paddingTop + holder.paddingBottom
            if (holder.minimumHeight != needed) holder.minimumHeight = needed
        }
    }

    /** Turns this sheet's Stop into the news that time is up. Whatever the user was typing stays. */
    fun timerFinished(): TextView? {
        val news = current?.getButton(AlertDialog.BUTTON_NEUTRAL) ?: return null
        news.setText(R.string.timer_done)
        news.setTextColor(ui.mint)
        news.background = null
        news.setOnClickListener(null)
        news.isClickable = false
        news.isFocusable = false
        news.describe { it.className = TextView::class.java.name }
        return news
    }

    private fun View.describe(change: (AccessibilityNodeInfo) -> Unit) {
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                change(info)
            }
        }
    }

    private fun note(text: Int) = ui.label(text, 14).apply {
        setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
    }

    private fun spokenNote(text: Int) = note(text).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    // --- installed apps

    fun apps(entries: List<LaunchableApp>, selected: (LaunchableApp) -> Unit) =
        open(appPicker(activity, entries, selected))

    // --- everything that can be asked

    fun catalog() {
        val query = ui.field(R.string.catalog_hint, R.id.catalog_query)
        val help = note(R.string.catalog_help)
        val empty = note(R.string.catalog_empty).apply { isVisible = false }
        val rows = ui.column().apply { addView(help) }
        val list = scrolling(rows)
        val sheet = builder(R.string.catalog_title, body {
            addView(query, MATCH_PARENT, WRAP_CONTENT)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        }).setPositiveButton(R.string.phrases, null).setNegativeButton(R.string.close, null).create()

        val shown = examples().map { example ->
            val usual = example.request
            val row = ui.button(R.string.catalog, color = activity.getColor(R.color.drift_night)).apply {
                text = usual
                typeface = ui.font
                textSize = 17f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
                // The row runs the words it shows, so the two cannot differ.
                setOnClickListener {
                    if (!sheet.live) return@setOnClickListener
                    dismiss()
                    submit(text.toString())
                }
            }
            rows.addView(row, MATCH_PARENT, WRAP_CONTENT)
            Triple(example, usual, row)
        }
        rows.addView(empty)
        query.onEdit {
            val term = query.text.toString().trim()
            for ((example, usual, row) in shown) {
                // A place can also be found, and then opened, in another language.
                val words = if (example.has(term)) usual else example.place?.let { localExample(it, term) }
                row.isVisible = words != null
                if (words != null && row.text.toString() != words) row.text = words
            }
            help.isVisible = term.isEmpty()
            empty.isVisible = shown.none { it.third.isVisible }
            list.scrollTo(0, 0)
        }
        open(sheet)
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (sheet.live) phrases() }
    }

    // --- the user's own phrases

    private fun phrases() {
        val saved = PersonalPhrases(activity)
        val places = Destination.entries
        val input = ui.field(R.string.phrase_hint, R.id.phrase_text)
        val place = Spinner(activity).apply {
            id = R.id.phrase_destination
            minimumHeight = ui.dp(52)
            isSaveEnabled = false
            backgroundTintList = ColorStateList.valueOf(ui.mint)
            setPopupBackgroundDrawable(ui.shape(ui.surface, 18))
            val names = listOf(activity.getString(R.string.phrase_destination)) + places.map { it.displayName(activity) }
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, names).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        val message = spokenNote(R.string.phrase_help)
        val rows = ui.column()
        val page = scrolling(body {
            for (part in listOf(input, place, message, rows)) addView(part, MATCH_PARENT, WRAP_CONTENT)
        })
        val sheet = builder(R.string.phrases, page)
            .setPositiveButton(R.string.phrase_save, null).setNegativeButton(R.string.close, null).create()

        fun list() {
            rows.removeAllViews()
            for ((phrase, target) in saved.entries) {
                val opens = target?.displayName(activity) ?: activity.getString(R.string.phrase_inactive)
                val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                row.addView(ui.label(0, 16, ui.primaryText).apply {
                    text = activity.getString(R.string.phrase_detail, phrase, opens)
                    setPadding(ui.dp(4), ui.dp(8), ui.dp(8), ui.dp(8))
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                row.addView(ui.button(R.string.phrase_remove, R.id.phrase_remove, ui.surface).apply {
                    contentDescription = activity.getString(R.string.phrase_forget, phrase)
                    setTextColor(ui.rose)
                    setOnClickListener {
                        if (!sheet.live || row.parent !== rows) return@setOnClickListener
                        saved.forget(phrase)
                        rows.removeView(row)
                        message.setText(R.string.phrase_help)
                    }
                })
                with(ui) { rows.line(row, 4) }
            }
        }

        fun save() {
            if (!sheet.live) return
            val target = places.getOrNull(place.selectedItemPosition - 1)
            val added = target != null && !input.text.hasAmbiguousFormatting() && saved.add(input.text.toString(), target)
            message.setText(when {
                target == null -> R.string.phrase_destination
                added -> R.string.phrase_saved
                else -> R.string.phrase_invalid
            })
            if (added) {
                input.text.clear()
                place.setSelection(0)
                list()
            }
            page.scrollTo(0, 0)
        }
        list()
        open(sheet)
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
    }

    // --- one day, one place, one timer. Each builds a command and hands it over for review.

    @SuppressLint("DiscouragedApi") // The header has no public id.
    fun date() {
        val today = LocalDate.now()
        val sheet = DatePickerDialog(activity, null, today.year, today.monthValue - 1, today.dayOfMonth)
        sheet.setOnDateSetListener { _, year, month, day ->
            if (!sheet.live) return@setOnDateSetListener
            val date = LocalDate.of(year, month + 1, day)
            dismiss()
            submit("Open calendar on $date")
        }
        open(sheet)
        // Android's grey header is narrower than the sheet, so let the sheet's own colour through.
        val header = activity.resources.getIdentifier("date_picker_header", "id", "android")
        sheet.datePicker.findViewById<View>(header)?.background = null
    }

    fun place() {
        val input = ui.field(R.string.place, R.id.argument)
        ask(R.string.map, input, R.string.place_error, emptyList()) { value ->
            val command = "Search maps for $value"
            val target = (parseCommand(command) as? Command.Launch)?.destination
            command.takeIf { (target as? MapSearch)?.place == value }
        }
    }

    fun timer() {
        // Asks for number keys only. Filtering would turn a pasted "1.5" into 15.
        val input = ui.field(R.string.duration, R.id.argument).apply { setRawInputType(InputType.TYPE_CLASS_NUMBER) }
        val units = TimeUnits()
        ask(R.string.timer, input, R.string.duration_error, listOf(units.view, note(R.string.timer_disclosure))) { value ->
            val command = "Set a timer for $value ${units.english}"
            command.takeIf { value.all { it in '0'..'9' } && parseCommand(command) is Command.Timer }
        }
    }

    /** [command] returns the finished request, or null when the value cannot be used. */
    private fun ask(title: Int, input: EditText, problem: Int, more: List<View>, command: (String) -> String?) {
        // Shown in the sheet. Android's own error bubble can cover the buttons.
        val error = spokenNote(problem).apply {
            id = R.id.argument_error
            setTextColor(ui.rose)
            isVisible = false
        }
        input.describe {
            if (error.isVisible) {
                it.isContentInvalid = true
                it.error = error.text
            }
        }
        input.onEdit { error.isVisible = false }
        val sheet = builder(title, scrolling(body {
            for (part in listOf(input, error) + more) addView(part, MATCH_PARENT, WRAP_CONTENT)
        })).setPositiveButton(R.string.preview, null).setNegativeButton(android.R.string.cancel, null).create()
        fun accept() {
            if (!sheet.live) return
            val ready = if (input.text.hasAmbiguousFormatting()) null else command(input.text.toString().trim())
            error.isVisible = ready == null
            if (ready == null) return
            dismiss()
            submit(ready)
        }
        input.onEditorSubmit(EditorInfo.IME_ACTION_DONE) { accept() }
        open(sheet)
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { accept() }
    }

    /** Seconds, minutes or hours, all in view so that one tap is enough. */
    private inner class TimeUnits {
        private val names = listOf(R.string.seconds, R.string.minutes, R.string.hours)
        private val stack = ui.config.screenWidthDp - 60 < 270 * ui.config.fontScale
        private val group = RadioGroup(activity).apply {
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            for ((index, name) in names.withIndex()) {
                val space = if (index == 0) 0 else ui.dp(8)
                addView(choice(name), if (stack) RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = space }
                    else RadioGroup.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = space })
            }
            check(getChildAt(1).id)
        }
        val view: View = LinearLayout(activity).apply {
            setPadding(0, ui.dp(10), 0, ui.dp(4))
            addView(group, MATCH_PARENT, WRAP_CONTENT)
        }
        private val chosen get() = group.indexOfChild(group.findViewById(group.checkedRadioButtonId))
        val english get() = listOf("seconds", "minutes", "hours")[chosen]

        private fun choice(name: Int) = RadioButton(activity).apply {
            id = View.generateViewId()
            setText(name)
            typeface = ui.strong
            textSize = 15f
            gravity = Gravity.CENTER
            minHeight = ui.dp(48)
            isSaveEnabled = false
            buttonDrawable = null
            val on = intArrayOf(android.R.attr.state_checked)
            background = StateListDrawable().apply {
                addState(on, ui.shape(ui.mint, 18))
                addState(intArrayOf(), ui.shape(ui.surface, 18))
            }
            setTextColor(ColorStateList(arrayOf(on, intArrayOf()), intArrayOf(ui.textOn(ui.mint), ui.primaryText)))
        }
    }

    // --- speech language

    fun languageName(language: SpeechLanguage = VoicePreference.language): String = when (language) {
        SpeechLanguage.DEVICE -> activity.getString(R.string.voice_default)
        SpeechLanguage.ENGLISH -> "English (US)"
        SpeechLanguage.TELUGU -> "తెలుగు"
        SpeechLanguage.HINDI -> "हिन्दी"
        else -> checkNotNull(language.tag)
    }

    fun language(available: Boolean, changed: () -> Unit) {
        val now = VoicePreference.language
        val common = listOf(SpeechLanguage.DEVICE, SpeechLanguage.ENGLISH, SpeechLanguage.TELUGU, SpeechLanguage.HINDI)
        val choices = if (now in common) common else common + now
        lateinit var sheet: AlertDialog
        sheet = builder(if (available) R.string.voice_available else R.string.voice_absent)
            .setSingleChoiceItems(choices.map(::languageName).toTypedArray(), choices.indexOf(now)) { _, index ->
                if (sheet.live) use(choices[index], changed)
            }
            .setPositiveButton(R.string.voice_more) { _, _ -> if (sheet.live) moreLanguages(available, changed) }
            .setNegativeButton(android.R.string.cancel, null).create()
        open(sheet)
    }

    private fun use(language: SpeechLanguage, changed: () -> Unit) {
        VoicePreference.language = language
        dismiss()
        changed()
    }

    private fun moreLanguages(available: Boolean, changed: () -> Unit) {
        val query = ui.field(R.string.voice_code_hint, R.id.speech_code).apply {
            filters = arrayOf(InputFilter.LengthFilter(128))
        }
        val message = spokenNote(R.string.voice_loading)
        val rows = LanguageRows()
        val list = ListView(activity).apply {
            adapter = rows
            divider = null
            isSaveEnabled = false
        }
        val sheet = builder(R.string.voice_language, body {
            addView(query, MATCH_PARENT, WRAP_CONTENT)
            addView(message, MATCH_PARENT, WRAP_CONTENT)
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(320), 1f))
        }).setPositiveButton(R.string.voice_use_code, null).setNegativeButton(android.R.string.cancel, null).create()

        var all = emptyList<SpeechChoice>()
        var source = R.string.voice_loading
        fun filter() {
            val term = query.text.toString().trim()
            rows.show(all.filter { it.matches(term) })
            list.setSelection(0)
            message.setTextColor(ui.muted)
            message.setText(if (rows.isEmpty && all.isNotEmpty()) R.string.voice_no_match else source)
        }
        // Any valid code may be typed, even one the phone did not list.
        fun useCode() {
            if (!sheet.live) return
            val language = SpeechLanguage.parse(query.text.toString())
            if (language != null) return use(language, changed)
            message.setTextColor(ui.rose)
            message.setText(R.string.voice_code_error)
        }
        query.onEdit(::filter)
        query.onEditorSubmit(EditorInfo.IME_ACTION_DONE) { useCode() }
        list.setOnItemClickListener { _, row, position, _ ->
            // The list may have changed under the finger. Take only what the row really showed.
            val choice = rows.at(position)
            if (sheet.live && choice != null && row.tag === choice) use(choice.language, changed)
        }
        var stopCheck = {}
        filter()
        open(sheet) { stopCheck() }
        sheet.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { useCode() }

        val locale = ui.config.locales[0]
        /** [tags] are the installed packs, or null when the phone cannot say. */
        fun found(tags: List<String>?) {
            if (!sheet.live) return
            // Naming every locale takes a while.
            thread(name = "Speech languages") {
                val installed = speechChoices(tags.orEmpty(), locale)
                val listed = installed.ifEmpty { speechChoices(Locale.getAvailableLocales().map { it.toLanguageTag() }, locale) }
                activity.runOnUiThread {
                    if (!sheet.live) return@runOnUiThread
                    all = listed
                    source = if (!available) R.string.voice_absent
                        else if (installed.isNotEmpty()) R.string.voice_installed
                        else if (tags == null) R.string.voice_unverified else R.string.voice_no_packs
                    filter()
                }
            }
        }
        if (available) stopCheck = checkSpeechPacks(activity, ::found) else found(null)
    }

    /** A language in the user's words, with its own name and code below. */
    private inner class LanguageRows : BaseAdapter() {
        private var shown = emptyList<SpeechChoice>()

        fun show(choices: List<SpeechChoice>) {
            shown = choices
            notifyDataSetChanged()
        }

        fun at(position: Int) = shown.getOrNull(position)
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = recycled as? TextView ?: ui.label(0, 17, ui.primaryText).apply {
                id = R.id.speech_row
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = ui.dp(60)
                setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(8))
            }
            val choice = shown[position]
            val code = choice.language.tag
            val below = if (choice.nativeName == choice.localName) "$code" else "${choice.nativeName} · $code"
            row.tag = choice
            row.text = SpannableString("${choice.localName}\n$below").apply {
                for (span in listOf(RelativeSizeSpan(0.82f), ForegroundColorSpan(ui.muted))) {
                    setSpan(span, length - below.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            return row
        }
    }
}
