package app.wingfall

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible

/**
 * Tidepool. The result sits above the waterline and the controls below it, followed by the tools,
 * shortcuts to Android, and how voice and the assistant gesture are set up.
 */
internal class HomeScreen(private val context: Context, private val submit: (String) -> Unit) {
    private val ui = ControlViews(context)
    private val config = ui.config
    private val twoColumns = config.screenWidthDp >= 720
    private val columnDp = if (twoColumns) minOf(500, (config.screenWidthDp - 68) / 2) else minOf(500, config.screenWidthDp - 32)
    /** Side by side needs room for words at the user's text size. */
    private val stack = columnDp < 230 * config.fontScale
    private val roomy = config.fontScale <= 1.2f

    // --- what happened

    val status = ui.label(R.string.initial_hint, 17, ui.primaryText).apply {
        id = R.id.status
        gravity = Gravity.CENTER_VERTICAL
        minHeight = ui.dp(46)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val waterline = Waterline(context)

    // --- what can be done

    val input = ui.field(R.string.input_hint, R.id.command).apply {
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        background = ui.shape(ui.surface, 20)
    }
    val speak = action(R.string.speak, R.id.speak).apply {
        if (roomy) {
            compoundDrawablePadding = ui.dp(6)
            setCompoundDrawablesRelativeWithIntrinsicBounds(ui.icon(R.drawable.drift_mic, ui.mint), null, null, null)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(14), ui.dp(10))
        }
    }
    val preview = action(R.string.preview, R.id.preview)
    val confirm = action(R.string.confirm, R.id.confirm)
    val stop = action(R.string.stop, R.id.stop, ui.rose)
    private val pinnedStop = action(R.string.stop, R.id.pinned_stop, ui.rose).apply {
        isVisible = false
        setOnClickListener { stop.performClick() }
    }
    val suggestion = action(R.string.suggestion_help, R.id.suggestion).apply { isVisible = false }

    val timerStatus = ui.title(R.string.timer, 20).apply {
        id = R.id.timer_status
        isAccessibilityHeading = false
        setTextColor(ui.mint)
    }
    val timerControl = action(R.string.pause, R.id.timer_control)
    val timerRow = LinearLayout(context).apply {
        orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ui.shape(ui.card, 24)
        setPadding(ui.dp(18), ui.dp(10), ui.dp(12), ui.dp(10))
        addView(timerStatus, if (stack) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(timerControl, if (stack) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT)
        isVisible = false
    }

    // --- tools

    val timer = tool(R.string.timer, R.id.timer, R.drawable.tool_countdown)
    val map = tool(R.string.map, R.id.map, R.drawable.tool_location)
    val day = tool(R.string.day, R.id.day, R.drawable.tool_calendar)
    val catalog = entry(R.string.catalog, R.id.catalog, R.drawable.drift_tools)
    val apps = entry(R.string.apps, R.id.apps, R.drawable.model_device)
    val language = entry(R.string.voice_language, R.id.language, R.drawable.drift_talk)
    val control = entry(R.string.control_setup, R.id.control_setup, R.drawable.drift_float)
    val quick = ui.check(R.string.quick_actions, R.id.quick_run)

    // --- setup

    val choose = action(R.string.choose_assistant, View.NO_ID)
    private val gestureState = state(R.id.setup_gesture)
    private val speechState = state(R.id.setup_speech)
    private val microphoneState = state(R.id.setup_mic)
    private val voiceTip = ui.label(R.string.setup_voice_try, 15, ui.primaryText).apply {
        id = R.id.setup_voice_tip
        isVisible = false
    }
    private val setup = ui.column().apply { fillSetup() }
    private val setupTitle = ui.button(R.string.setup_title, color = ui.card).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textSize = 17f
        setPadding(ui.dp(18), ui.dp(12), ui.dp(16), ui.dp(12))
        setOnClickListener { foldSetup(setup.isVisible) }
    }
    private var setupDone = false

    // --- the page

    val root = ScrollView(context)
    val surface = ui.column().apply {
        isFocusableInTouchMode = true
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(context.getColor(R.color.drift_deep), ui.ink, ui.ink))
        addView(root, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val side = ui.pageMargin(500)
        addView(pinnedStop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(side, ui.dp(6), side, ui.dp(10))
        })
        with(ui) { keepClearOfBars() }
    }

    init {
        val first = ui.column().apply {
            heading()
            answerCard()
            with(ui) { line(timerRow, 10) }
            tools()
        }
        val second = ui.column().apply {
            shortcuts()
            with(ui) {
                line(setupTitle, 18)
                line(setup, 4)
            }
        }
        val side = ui.pageMargin(if (twoColumns) 1020 else 500)
        root.addView(LinearLayout(context).apply {
            orientation = if (twoColumns) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setPadding(side, ui.dp(8), side, ui.dp(24))
            for (part in listOf(first, second)) {
                addView(part, if (twoColumns) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (part === second) marginStart = ui.dp(28)
                } else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        })
        foldSetup(false)
        ready(false)
    }

    private fun LinearLayout.heading() {
        val bar = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(48)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.drift_badge)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, ui.dp(44), ui.dp(44))
            addView(ui.title(R.string.title, if (ui.compact) 24 else 30), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = ui.dp(10)
            })
            if (columnDp >= 330 * config.fontScale) addView(ui.label(R.string.badge_tools, 12, ui.mint).apply {
                typeface = ui.strong
                letterSpacing = 0.08f
                background = ui.shape(ui.surface, 14)
                setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            })
        }
        with(ui) { line(bar, 0) }
    }

    private fun LinearLayout.answerCard() = with(ui) {
        line(column().apply {
            val inset = dp(if (compact) 12 else 16)
            setPadding(inset, dp(10), inset, inset)
            background = shape(card, 28)
            line(status, 0)
            addView(waterline, LinearLayout.LayoutParams(MATCH_PARENT, dp(16)).apply { topMargin = dp(2) })
            val ask = LinearLayout(context).apply {
                orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(input, if (stack) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(speak, LinearLayout.LayoutParams(if (stack) MATCH_PARENT else WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (stack) topMargin = dp(8) else marginStart = dp(8)
                })
            }
            line(ask, 6)
            line(suggestion, 8)
            row(preview, confirm, stop, gap = 8, stack = stack)
        }, 8)
    }

    private fun LinearLayout.tools() = with(ui) {
        row(timer, map, day, gap = 12, stack = stack)
        group {
            for (more in listOf(catalog, apps, language, control)) line(more, 0)
        }
        line(quick, 6)
    }

    private fun LinearLayout.shortcuts() = with(ui) {
        section(R.string.android_apps)
        line(label(R.string.shortcut_hint, 14), 4)
        fun open(name: Int, target: Destination) = action(name, View.NO_ID, card).apply {
            setOnClickListener { submit(target.example) }
        }
        row(open(R.string.camera, Destination.CAMERA), open(R.string.wifi, Destination.WIFI),
            open(R.string.settings, Destination.SETTINGS), gap = 10, stack = stack)
    }

    private fun LinearLayout.fillSetup() = with(ui) {
        background = shape(card, 24)
        setPadding(dp(18), dp(12), dp(18), dp(16))
        val narrow = columnDp - 36 < 290 * config.fontScale
        for ((name, value) in listOf(R.string.setup_gesture to gestureState, R.string.setup_speech to speechState,
            R.string.setup_mic to microphoneState)) {
            val row = LinearLayout(context).apply {
                orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                isScreenReaderFocusable = true
                addView(label(name, 15), if (narrow) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
                addView(value)
            }
            line(row, 8)
        }
        line(label(R.string.setup_type, 15, primaryText), 16)
        line(voiceTip, 6)
        line(label(R.string.assistant_disclosure, 14), 12)
        line(choose, 12)
    }

    // --- small parts

    private fun action(name: Int, viewId: Int, color: Int = ui.surface) = ui.button(name, viewId, color).apply {
        textSize = 15f
        setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(10))
        background = ui.ripple(color, 20)
    }

    private fun tool(name: Int, viewId: Int, icon: Int) = action(name, viewId, ui.card).apply {
        if (!roomy || config.screenHeightDp < 640) return@apply
        compoundDrawablePadding = ui.dp(4)
        setCompoundDrawablesRelativeWithIntrinsicBounds(null, ui.icon(icon, ui.mint), null, null)
    }

    private fun entry(name: Int, viewId: Int, icon: Int) = action(name, viewId, ui.card).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textSize = 16f
        minHeight = ui.dp(56)
        setPadding(ui.dp(18), ui.dp(10), ui.dp(16), ui.dp(10))
        compoundDrawablePadding = ui.dp(14)
        setCompoundDrawablesRelativeWithIntrinsicBounds(ui.icon(icon, ui.mint), null, ui.icon(R.drawable.model_next, ui.muted), null)
        background = ui.ripple(Color.TRANSPARENT, 0)
    }

    private fun state(viewId: Int) = ui.label(R.string.setup_unknown, 15, ui.primaryText).apply {
        id = viewId
        typeface = ui.strong
    }

    private fun Button.fill(color: Int) {
        background = ui.ripple(color, 20)
        setTextColor(ui.textOn(color))
    }

    // --- what the activity shows

    /** Go ahead is there only while something waits for approval. Otherwise Go or Check is the next step. */
    fun ready(value: Boolean) {
        confirm.isEnabled = value
        confirm.isVisible = value
        confirm.fill(if (value) ui.mint else ui.surface)
        preview.fill(if (value) ui.surface else ui.mint)
    }

    fun showAnswer(answer: String) {
        status.text = answerText(answer, ui.mint)
        waterline.ripple()
    }

    fun celebrate() = waterline.ripple()

    fun showSetup(assigned: Boolean?, speech: Boolean, microphone: Boolean, microphoneNeedsReview: Boolean = false) {
        fun TextView.report(good: Boolean?, yes: Int, no: Int) {
            setText(if (good == null) R.string.setup_unknown else if (good) yes else no)
            setTextColor(if (good == true) ui.mint else ui.primaryText)
        }
        gestureState.report(assigned, R.string.setup_assigned, R.string.setup_unassigned)
        speechState.report(speech, R.string.setup_detected, R.string.setup_missing)
        microphoneState.report(microphone, R.string.setup_granted, R.string.setup_denied)
        voiceTip.isVisible = speech
        voiceTip.setText(if (microphone) R.string.setup_voice_try
            else if (microphoneNeedsReview) R.string.setup_voice_review else R.string.setup_voice_permission)
        // Nothing left to do, so step aside. The user can still open it.
        val done = assigned == true && speech && microphone
        if (done != setupDone) foldSetup(done)
        setupDone = done
    }

    private fun foldSetup(away: Boolean) {
        setup.isVisible = !away
        setupTitle.stateDescription = context.getString(if (away) R.string.model_collapsed else R.string.model_expanded)
        setupTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
            ui.icon(if (away) R.drawable.model_expand else R.drawable.model_collapse, ui.muted), null)
    }

    // --- Stop

    /** While [needed], a second Stop appears under the page whenever the first is not fully on screen. */
    fun keepStopVisible(needed: () -> Boolean) {
        val buttons = stop.parent as View
        val seen = Rect()
        surface.viewTreeObserver.addOnPreDrawListener {
            val offScreen = !buttons.getLocalVisibleRect(seen) || seen.height() < buttons.height
            val pin = offScreen && needed()
            if (pin != pinnedStop.isVisible) {
                pinnedStop.isVisible = pin
                stop.visibility = if (pin) View.INVISIBLE else View.VISIBLE
                // Lay out again before anything is drawn.
                return@addOnPreDrawListener false
            }
            true
        }
    }
}
