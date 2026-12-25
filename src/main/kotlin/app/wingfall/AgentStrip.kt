package app.wingfall

import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible

/** The bar at the top while a task runs: what is happening, a stop, and any question for the user. */
internal class AgentStrip(private val service: ControlService, private val manager: WindowManager) : AutoCloseable {
    var outside: ((MotionEvent) -> Unit)? = null
    var onBoundsChange: ((Rect) -> Unit)? = null

    private val ui = ControlViews(service)
    private val home = service.area.top + ui.dp(9)
    private val window = service.layout(minOf(service.area.width() - ui.dp(16), ui.dp(384))).apply {
        flags = flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        x += (service.area.width() - width) / 2
        y = home
    }

    private val orb = DriftButton(service).apply {
        id = R.id.screen_cancel
        stopping = true
        contentDescription = service.getString(R.string.stop)
        setOnClickListener { service.showHandle() }
    }
    private val state = text(12.5f).apply {
        id = R.id.agent_state
        maxLines = 1
    }
    private val message = text(15.5f).apply {
        id = R.id.screen_progress
        setTextColor(ui.primaryText)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val follow = choice(window.width / 4).apply {
        id = R.id.agent_follow
        minWidth = ui.dp(48)
        isVisible = false
        paint(ui.surface)
    }
    private val action = choice(window.width / 3).apply {
        minWidth = ui.dp(54)
        maxLines = 2
    }

    private val glass = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(service.getColor(R.color.drift_deep), ui.ink)).apply { cornerRadius = ui.dp(30).toFloat() }
    private val root = object : LinearLayout(service) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return super.dispatchTouchEvent(event)
            outside?.invoke(event)
            return true
        }
    }.apply {
        id = R.id.agent_panel
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        clipChildren = false
        elevation = ui.dp(6).toFloat()
        background = glass
        setPadding(ui.dp(6), ui.dp(6), ui.dp(8), ui.dp(6))
        addView(orb, service.size, service.size)
        addView(ui.column().apply {
            minimumHeight = service.size
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(9), ui.dp(3), ui.dp(6), ui.dp(3))
            addView(state)
            with(ui) { line(message, 2) }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        for (choice in listOf(follow, action)) {
            addView(choice, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = ui.dp(4)
            })
        }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> onBoundsChange?.invoke(bounds) }
    }

    init { tint(DriftMood.IDLE) }

    private fun text(size: Float) = TextView(service).apply {
        textSize = size
        typeface = ui.strong
        includeFontPadding = false
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun choice(widest: Int) = text(14f).apply {
        gravity = Gravity.CENTER
        minHeight = ui.dp(48)
        maxWidth = widest
        setPadding(ui.dp(10), 0, ui.dp(10), 0)
        filterTouchesWhenObscured = true
    }

    private fun TextView.paint(color: Int) {
        background = ui.ripple(color, 24)
        setTextColor(ui.textOn(color))
    }

    private fun tint(mood: DriftMood) {
        orb.mood = mood
        state.setTextColor(mood.accent)
        glass.setStroke(ui.dp(1), (mood.accent and 0xFFFFFF) or 0x80000000.toInt())
    }

    // --- what the caller may rely on

    /** Nothing may be done to another app unless the user can see and reach the stop control. */
    val visible get() = root.isAttachedToWindow && orb.isShown && orb.width > 0 && !root.hasWindowFocus()

    /** The whole question and its button are on screen, with nothing cut off. */
    val readableApproval get() = visible && action.id == R.id.screen_approve && action.isEnabled &&
        message.whole() && action.whole()

    val bounds: Rect get() {
        val seen = Rect()
        root.getGlobalVisibleRect(seen)
        val at = IntArray(2).also(root::getLocationOnScreen)
        return Rect(at[0], at[1], at[0] + seen.width(), at[1] + seen.height())
    }

    private fun TextView.whole(): Boolean {
        val lines = layout?.takeIf { it.lineCount > 0 } ?: return false
        val shown = Rect()
        return lines.getEllipsisCount(lines.lineCount - 1) == 0 && getLocalVisibleRect(shown) &&
            shown.height() >= lines.height && height - compoundPaddingTop - compoundPaddingBottom >= lines.height
    }

    fun show() = manager.addView(root, window)

    override fun close() {
        if (root.parent != null) manager.removeViewImmediate(root)
    }

    fun listeningForReview() = state.setText(R.string.voice_review_listening)
    fun manualReview() = state.setText(R.string.agent_review)

    /** Runs once the latest message has been drawn. */
    fun afterPreview(run: () -> Unit) {
        root.doOnPreDraw { root.post(run) }
        root.invalidate()
    }

    /** Steps out of the way when the bar would cover [target]. Without one it goes back to the top. */
    fun reveal(target: ControlTarget? = null) {
        val now = bounds
        val gap = ui.dp(10)
        var y = home
        if (target != null) {
            val beside = target.right <= now.left || target.left >= now.right
            val apart = target.top >= now.bottom + gap || target.bottom + gap <= now.top
            if (beside || apart) return
            val under = target.bottom + gap
            val coversHome = target.top < home + now.height() + gap
            if (coversHome && under + now.height() <= service.area.centerY()) y = under
        }
        if (y == window.y || !root.isAttachedToWindow) return
        window.y = y
        manager.updateViewLayout(root, window)
    }

    fun offerFollowUp(label: Int, clicked: () -> Unit) {
        follow.setText(label)
        follow.isVisible = true
        follow.setOnClickListener { if (follow.isShown) clicked() }
    }

    fun update(
        mood: DriftMood, heading: String, text: String, button: Int = 0, approve: Boolean = false,
        finished: Boolean = false, keepStop: Boolean = false, truncated: (() -> Unit)? = null, clicked: (() -> Unit)? = null
    ) {
        tint(mood)
        orb.stopping = keepStop || !finished
        orb.contentDescription = service.getString(if (orb.stopping) R.string.stop else R.string.close)
        state.text = heading
        message.text = text
        message.maxLines = when {
            approve -> 12
            finished -> 4
            else -> 2
        }
        follow.isVisible = false
        follow.setOnClickListener(null)

        action.id = if (approve) R.id.screen_approve else R.id.agent_action
        action.isVisible = button != 0
        if (button != 0) action.setText(button)
        action.paint(if (approve) ui.mint else ui.surface)
        action.isEnabled = clicked != null && !approve
        action.setOnClickListener {
            if (!action.isEnabled || approve && !message.whole()) return@setOnClickListener
            // One press, one answer.
            action.isEnabled = false
            clicked?.invoke()
        }
        // "Allow" wakes up only after the full question has been laid out where it can be read.
        if (approve) root.doOnPreDraw {
            fun same() = action.id == R.id.screen_approve && message.text.toString() == text
            if (!same()) return@doOnPreDraw
            if (message.whole() && action.whole()) action.isEnabled = clicked != null
            else root.post { if (same() && visible) truncated?.invoke() }
        }
    }
}
