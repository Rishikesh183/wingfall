package app.wingfall

import android.graphics.Color
import android.graphics.Rect
import android.text.TextUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.isInvisible
import androidx.core.view.isVisible

/**
 * The look of the command panel and its place on screen. It is one of three things: a line to type
 * in, a voice pill, or just a stop button while something runs. A card with a message or the
 * options can be next to it. [ControlPanel] decides which, sets it here and calls [render].
 */
internal class PanelView(
    private val service: ControlService, private val manager: WindowManager, private val model: ModelSession?
) {
    private val ui = ControlViews(service)

    // ---- State

    /** The line to type in is there. Otherwise it is the stop button, unless the voice pill is shown. */
    var typing = true
    var message = ""
    /** The message is a question, with a button to say yes. */
    var asking = false
    var optionsOpen = false
    /** A model could be asked about this app. */
    var canAsk = false
    /** Drift is pressing something, which Android also reports as a touch outside of the panel. */
    var clicking = false

    var touchedOutside: () -> Unit = {}
    var keyboardOpening: () -> Unit = {}

    var open = false
        private set
    private var onlyStop = false
    private var editing = false
    private var keyboardShown = false
    /** Less than the whole height while there is a keyboard. */
    private var height = service.area.height()
    /** The card goes to the side of the line where there is more room. */
    private val cardAbove = service.anchorY + service.size / 2 > service.area.height() / 2

    // ---- Parts

    private val root = object : LinearLayout(service) {
        override fun onWindowFocusChanged(focused: Boolean) {
            super.onWindowFocusChanged(focused)
            if (focused && editing) windowInsetsController?.show(WindowInsets.Type.ime())
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val outside = event.actionMasked == MotionEvent.ACTION_OUTSIDE && !editing
            val stops = event.actionMasked == MotionEvent.ACTION_DOWN && onlyStop
            if (!open || !outside && !stops) return super.dispatchTouchEvent(event)
            val byDrift = outside && clicking && event.deviceId == 0 &&
                event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
            if (!byDrift) touchedOutside()
            return true
        }
    }
    val stop = DriftButton(service).apply {
        id = R.id.screen_cancel
        stopping = true
        contentDescription = service.getString(R.string.stop)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val entry = CommandPill(service).apply { submit.contentDescription = service.getString(R.string.screen_run) }
    val input = entry.input.apply {
        id = R.id.screen_text
        setHint(R.string.screen_hint)
        imeOptions = imeOptions and EditorInfo.IME_MASK_ACTION.inv() or EditorInfo.IME_ACTION_GO
    }
    val voice = VoicePill(service)

    private val status = ui.label(R.string.screen_checking, 15, Color.WHITE).apply {
        id = R.id.screen_progress
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
    }
    val allow = ui.button(R.string.screen_allow, R.id.screen_approve, ui.mint)
    val ask = ui.button(R.string.model_ask, R.id.screen_model)
    private val options = ui.column()
    val app = ui.label(R.string.screen_title, 14, ui.mint).apply { id = R.id.screen_info }
    val inspect = ui.button(R.string.screen_labels, R.id.screen_inspect)
    val hide = ui.button(R.string.screen_hide, R.id.screen_hide)
    val quick = ui.check(R.string.screen_quick, R.id.screen_quick)
    val useAgent = ui.check(R.string.agent_use_model, R.id.agent_enabled)
    /** Only of use for commands that are carried out word for word. */
    val guidance = ui.column()
    val share = ui.check(R.string.screen_include, R.id.screen_share)
    val labels = ui.label(size = 15).apply { id = R.id.screen_readout }

    private val sheet = object : ScrollView(service) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val most = minOf(MeasureSpec.getSize(heightMeasureSpec), ui.dp(ui.config.screenHeightDp * 2 / 5))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST))
        }
    }
    private val place = service.layout().apply {
        flags = flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
    }

    init {
        with(root) {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            clipChildren = false
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            setOnApplyWindowInsetsListener { _, insets -> insets.also(::keyboardMoved) }
        }
        with(ui) {
            if (cardAbove) root.line(sheet, 0)
            root.line(entry, 0)
            root.line(voice, 0)
            root.addView(stop, service.size, service.size)
            if (!cardAbove) root.line(sheet, 0)

            sheet.background = shape(0xF50A1F28.toInt(), 20).apply { setStroke(1, 0x42FFFFFF) }
            sheet.setPadding(dp(6), dp(5), dp(6), dp(5))
            sheet.addView(column().apply {
                line(status, 0)
                line(allow, 0)
                line(options, 0)
                line(ask, 0)
            }, MATCH_PARENT, WRAP_CONTENT)

            options.setPadding(dp(8), dp(6), dp(8), dp(8))
            options.line(app, 0)
            options.row(inspect, hide, stack = config.fontScale > 1.6f)
            options.line(quick, 0)
            guidance.line(label(R.string.screen_help, 14), 0)
            if (model != null) {
                options.line(useAgent, 0)
                useAgent.text = service.getString(R.string.agent_use_named, model.config.model)
                val terms = service.getString(R.string.screen_model_intro, model.description(service), model.quote(service))
                guidance.line(label(size = 14).apply { text = terms }, 4)
                guidance.line(share, 2)
                ask.text = service.getString(R.string.model_ask_named, model.config.model)
                ask.maxLines = 2
                ask.ellipsize = TextUtils.TruncateAt.END
            }
            options.line(guidance, 0)
            options.line(labels, 2)
        }
        labels.isVisible = false
        input.setOnFocusChangeListener { _, focused -> if (open && focused && entry.isShown) keyboard(true) }
        input.setOnClickListener { keyboard(true) }
        input.setOnKeyListener { _, key, event ->
            val back = key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP
            if (back) keyboard(false)
            back
        }
    }

    // ---- What is showing

    /** The stop button is where the user can reach it, and the panel takes no input from the app below. */
    val stopReady get() = onlyStop && stop.isShown && root.width == service.size && !root.hasWindowFocus()

    fun showing(text: String) = open && stop.isShown && !root.hasWindowFocus() && readable(text)

    fun readable(text: String) = status.isShown && status.width > 0 && status.text.toString() == text

    fun afterNextFrame(work: () -> Unit) = status.postOnAnimation(work)

    fun show() {
        render()
        manager.addView(root, place)
        open = true
    }

    fun close() {
        open = false
        if (root.parent == null) return
        keyboard(false)
        manager.removeViewImmediate(root)
    }

    fun scrollToTop() = sheet.scrollTo(0, 0)

    fun render() {
        val speaking = voice.isVisible
        val working = !typing && !speaking
        status.text = message
        status.isVisible = message.isNotEmpty()
        allow.isVisible = asking
        options.isVisible = optionsOpen
        ask.isVisible = model != null && canAsk && typing && optionsOpen && !useAgent.isChecked
        entry.isVisible = typing
        entry.more.isVisible = model != null || optionsOpen
        sheet.isVisible = !speaking && (message.isNotEmpty() || optionsOpen)
        stop.isVisible = working

        val before = onlyStop
        onlyStop = working && !sheet.isVisible
        root.id = if (onlyStop) View.NO_ID else R.id.screen_panel
        // The window must not move while its old picture is still there, or a tap meant for Stop goes through it.
        val shrinks = onlyStop && !before && root.isHardwareAccelerated && root.width > service.size
        root.minimumHeight = if (shrinks) root.height else 0
        if (!shrinks) return arrange(speaking, working)
        stop.visibility = View.INVISIBLE
        root.viewTreeObserver.registerFrameCommitCallback { if (open && stop.isInvisible) render() }
    }

    /** Puts the panel where the button was, within the screen and above the keyboard. */
    private fun arrange(speaking: Boolean, working: Boolean) {
        val area = service.area
        val edge = minOf(ui.dp(8), area.width() / 4)
        // The stop button stays exactly where it is, even at the very edge.
        val margin = if (working) 0 else edge
        val wanted = when {
            onlyStop -> service.size
            speaking -> voice.preferredWidth
            else -> ui.dp(if (working || model != null || optionsOpen) 284 else 240)
        }
        val width = wanted.coerceAtMost(area.width() - 2 * margin)
        val left = (service.anchorX + (service.size - width) / 2).coerceIn(margin, area.width() - width - margin)
        if (sheet.isVisible) with(sheet.layoutParams as LinearLayout.LayoutParams) {
            leftMargin = (edge - left).coerceAtLeast(0)
            rightMargin = (left + width + edge - area.width()).coerceAtLeast(0)
        }
        if (working) stop.layoutParams = LinearLayout.LayoutParams(service.size, service.size).apply {
            gravity = fromTheLeft
            leftMargin = service.anchorX - left
        }
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        val tall = root.measuredHeight
        val top = service.anchorY + if (cardAbove || speaking) service.size - tall else 0
        place.width = width
        place.x = area.left + left
        place.y = area.top + top.coerceIn(0, height - tall)
        if (open) manager.updateViewLayout(root, place)
    }

    /** Where the stop button is, within the usable area. Drawings keep clear of it. */
    fun stopBounds(): Rect {
        val at = IntArray(2)
        stop.getLocationOnScreen(at)
        val left = at[0] - service.area.left
        val top = at[1] - service.area.top
        return Rect(left, top, left + stop.width, top + stop.height)
    }

    // ---- The keyboard

    fun keyboard(show: Boolean) {
        if (show != editing) {
            editing = show
            if (show) takeFocus() else giveFocusBack()
        } else if (show) input.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    private fun takeFocus() {
        keyboardOpening()
        place.flags = place.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        manager.updateViewLayout(root, place)
        input.requestFocus()
        // Without the focus of the window it opens a little later, in onWindowFocusChanged.
        if (input.hasWindowFocus()) input.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    private fun giveFocusBack() {
        input.putKeyboardAway()
        root.requestFocus()
        keyboardShown = false
        height = service.area.height()
        place.flags = place.flags or LayoutParams.FLAG_NOT_FOCUSABLE
        if (open) render()
    }

    private fun keyboardMoved(insets: WindowInsets) {
        val ime = WindowInsets.Type.ime()
        val visible = editing && insets.isVisible(ime)
        val closed = open && editing && keyboardShown && !visible
        if (closed) keyboard(false)
        keyboardShown = visible
        if (!open || !visible || insets.getInsets(ime).bottom == 0) return
        val metrics = manager.currentWindowMetrics
        val keys = metrics.bounds.bottom - metrics.windowInsets.getInsets(ime).bottom
        val room = (keys - service.area.top - ui.dp(8)).coerceAtLeast(service.size).coerceAtMost(service.area.height())
        if (room == height) return
        height = room
        root.post { if (open && keyboardShown) render() }
    }
}
