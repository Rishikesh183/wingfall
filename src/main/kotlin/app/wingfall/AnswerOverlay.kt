package app.wingfall

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import kotlin.math.hypot
import kotlin.math.roundToInt

/** (words, hands-free, spoken) -> whether the question could still be asked. */
private typealias AskNext = (String, Boolean, Boolean) -> Boolean

private class CardContent(
    val text: String,
    val placement: AnswerPlacement = AnswerPlacement(null, null),
    val draft: AgentAction.Draft? = null,
    val askNext: AskNext? = null,
    /** A caption ready to post: true with a photo, false without, null when this is no post. */
    val post: Boolean? = null,
    /** Words the user asked for, to be pasted elsewhere. */
    val copy: String? = null,
    val focused: () -> Boolean = { true }
)

/** Shows one answer or draft at a time in a card floating over the app it is about. */
internal class AnswerOverlay(
    private val service: ControlService,
    private val manager: WindowManager,
    private val newVoice: () -> LocalVoice = { service.localVoice }
) : AutoCloseable {
    private var card: FloatingCard? = null

    fun show(answer: AgentAction.Answer, screen: AgentScreen?, copy: Boolean = false, onFollowUp: AskNext) =
        isValidAnswer(answer, screen) && open(CardContent(answer.text, AnswerPlacement(screen, answer.anchor),
            askNext = onFollowUp, copy = if (copy) answer.text.draftedWords() else null))

    fun show(draft: AgentAction.Draft) = open(CardContent(draft.body, draft = draft))

    fun showPost(text: String, photo: Boolean, focused: () -> Boolean, followUp: AskNext) =
        open(CardContent(text, askNext = followUp, post = photo, focused = focused))

    fun showStatus(text: String, onFollowUp: AskNext) = open(CardContent(text, askNext = onFollowUp))

    fun resumeVoice(voice: LocalVoice) = card?.bar?.listen(voice, handsFree = true) == true

    fun repeatQuestion(question: String, spoken: Boolean) {
        val asking = card ?: return
        service.speakResponse(spoken, question) {
            if (card === asking && service.voiceApprovals) asking.bar?.listen(service.localVoice, handsFree = false)
        }
    }

    private fun open(content: CardContent): Boolean {
        if (card != null) return false
        return try {
            val next = FloatingCard(content)
            if (next.fit()) {
                card = next
                next.attach()
            }
            card === next
        } catch (_: RuntimeException) {
            close()
            false
        }
    }

    override fun close() {
        val old = card ?: return
        card = null
        old.detach()
    }

    private inner class FloatingCard(private val content: CardContent) : FollowUpBar.Host {
        private val ui = ControlViews(service)
        private val draft = content.draft
        private val name = if (draft == null) R.string.drift_answer_title else R.string.drift_draft_title
        private val window = service.layout().apply {
            flags = flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = service.getString(name)
        }
        val bar = if (content.askNext == null) null else FollowUpBar(service, ui, this, newVoice)
        private var space: InkBox? = null
        private var placedByUser = false

        override val open get() = card === this

        // --- how long it stays

        private val lifetime = service.getSystemService(AccessibilityManager::class.java).getRecommendedTimeoutMillis(
            if (draft == null) 45_000 else 120_000,
            AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
        private val expire = Runnable(::dismiss)

        override fun dismiss() {
            if (!open) return
            close()
            service.showHandle()
        }

        override fun touched() {
            root.removeCallbacks(expire)
            if (open) root.postDelayed(expire, if (bar?.typing == true) maxOf(lifetime, 120_000L) else lifetime)
        }

        // --- what is on it

        private val answer = ui.label(size = 17, color = ui.primaryText).apply {
            id = R.id.drift_answer_text
            text = content.text
            // A one-line answer deserves to be read at a glance.
            val short = draft == null && '\n' !in content.text && content.text.length < 60
            if (short) {
                textSize = 21f
                typeface = ui.strong
            } else if (draft != null) textSize = 16f
            breakStrategy = if (draft == null) LineBreaker.BREAK_STRATEGY_BALANCED else LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        private val root = object : FrameLayout(service) {
            override fun onWindowFocusChanged(focused: Boolean) {
                super.onWindowFocusChanged(focused)
                if (focused && bar?.typing == true) bar.showKeyboard()
            }

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        // Touching the keyboard is not touching the app behind the card.
                        if (bar?.typing != true || !service.keyboardVisible()) dismiss()
                        return true
                    }
                    MotionEvent.ACTION_DOWN -> removeCallbacks(expire)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touched()
                }
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            id = R.id.drift_answer
            isFocusableInTouchMode = true
            accessibilityPaneTitle = service.getString(name)
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveFromParentEnabled = false
            isForceDarkAllowed = false
            val edge = ui.dp(8)
            setPadding(edge, edge, edge, edge)
            addView(sheet(), MATCH_PARENT, WRAP_CONTENT)
        }

        private fun sheet() = ui.column().apply {
            minimumWidth = ui.dp(if (bar == null) 210 else 270)
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(service.getColor(R.color.drift_deep), ui.ink)).apply {
                cornerRadius = ui.dp(26).toFloat()
                setStroke(ui.dp(1), 0x734FE3CF)
            }
            elevation = ui.dp(6).toFloat()
            setPadding(0, 0, 0, ui.dp(12))
            addView(top(), MATCH_PARENT, ui.dp(50))
            val scroll = ScrollView(service).apply {
                verticalScrollbarThumbDrawable = ui.shape(0x804FE3CF.toInt(), 2).apply { setSize(ui.dp(3), ui.dp(20)) }
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(ui.dp(10))
                addView(if (draft == null) answer else letter(draft), MATCH_PARENT, WRAP_CONTENT)
            }
            fun inset(height: Int, weight: Float = 0f, top: Int = 0) =
                LinearLayout.LayoutParams(MATCH_PARENT, height, weight).apply {
                    setMargins(ui.dp(if (weight > 0f) 18 else 12), ui.dp(top), ui.dp(if (weight > 0f) 18 else 12), 0)
                }
            addView(scroll, inset(WRAP_CONTENT, 1f))
            content.copy?.let { addView(copyButton(it), inset(WRAP_CONTENT, top = 10)) }
            content.post?.let { addView(postButton(it), inset(WRAP_CONTENT, top = 10)) }
            bar?.let { addView(it, inset(ui.dp(48), top = 12)) }
        }

        private fun top() = LinearLayout(service).apply {
            val grip = LinearLayout(service).apply {
                id = R.id.drift_answer_drag
                contentDescription = service.getString(if (draft == null) R.string.drift_answer_move else R.string.drift_draft_move)
                filterTouchesWhenObscured = true
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ui.dp(14), 0, 0, 0)
                addView(ImageView(service).apply { setImageResource(R.drawable.drift_badge) }, ui.dp(28), ui.dp(28))
                addView(ui.title(if (draft == null) R.string.drift_answer_name else R.string.drift_draft_title, 14).apply {
                    setTextColor(ui.mint)
                    maxLines = 1
                    setPadding(ui.dp(9), 0, 0, 0)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                // Without a drag, a tap moves the card out of the way.
                setOnClickListener { jump() }
                setOnTouchListener(Drag())
            }
            addView(grip, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(ui.iconButton(R.drawable.answer_close,
                if (draft == null) R.string.drift_answer_close else R.string.drift_draft_close, 0, ui.muted).apply {
                id = R.id.drift_answer_close
                setOnClickListener { dismiss() }
            }, ui.dp(50), MATCH_PARENT)
        }

        private fun letter(note: AgentAction.Draft) = with(ui) {
            column().apply {
                line(label(size = 19, color = primaryText).apply {
                    id = R.id.drift_draft_subject
                    typeface = strong
                    text = note.subject
                    isAccessibilityHeading = true
                }, 0)
                line(answer, 8)
                val copy = button(R.string.drift_draft_copy, R.id.drift_draft_copy)
                copy.setOnClickListener {
                    attempt(R.string.drift_draft_copy_failed) {
                        service.getSystemService(ClipboardManager::class.java).setPrimaryClip(note.clip())
                        copy.setText(R.string.drift_draft_copied)
                    }
                }
                val send = button(R.string.drift_draft_open, R.id.drift_draft_open, mint)
                send.setOnClickListener {
                    attempt(R.string.drift_draft_open_failed) {
                        service.startActivity(note.mailIntent())
                        dismiss()
                    }
                }
                row(copy, send, gap = 16, stack = compact)
            }
        }

        private fun copyButton(words: String) = ui.button(R.string.drift_draft_copy, R.id.drift_draft_copy, ui.mint).apply {
            setOnClickListener {
                attempt(R.string.drift_draft_copy_failed) {
                    service.getSystemService(ClipboardManager::class.java).setPrimaryClip(sensitiveClip(words))
                    setText(R.string.drift_draft_copied)
                }
            }
        }

        private fun postButton(photo: Boolean) =
            ui.button(if (photo) R.string.post_photo else R.string.post_open, R.id.post_review, ui.mint).apply {
                setOnClickListener {
                    // An unsent change to the caption must not be skipped.
                    if (!content.focused() || bar?.empty == false) return@setOnClickListener
                    attempt(R.string.post_open_failed) {
                        service.reviewPost(content.text, photo)
                        dismiss()
                    }
                }
            }

        private fun attempt(failure: Int, action: () -> Unit) {
            if (!open) return
            try {
                action()
            } catch (_: RuntimeException) {
                Toast.makeText(service, failure, Toast.LENGTH_LONG).show()
            }
        }

        // --- asking again

        override fun takeKeyboard(): Boolean {
            window.flags = window.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            return update()
        }

        override fun send(goal: String, handsFree: Boolean, spoken: Boolean) {
            if (content.askNext?.invoke(goal, handsFree, spoken) != false) return
            dismiss()
            Toast.makeText(service, R.string.drift_follow_up_expired, Toast.LENGTH_SHORT).show()
        }

        // --- where it goes

        /** The part of the display free of bars, cutouts and the keyboard, or null if too little is left. */
        private fun freeSpace(minWidth: Int, minHeight: Int): InkBox? {
            val metrics = manager.currentWindowMetrics
            val insets = metrics.windowInsets
            val fixed = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.systemGestures())
            val keyboardTop = metrics.bounds.bottom - insets.getInsets(WindowInsets.Type.ime()).bottom
            val free = with(metrics.bounds) {
                InkBox(left + fixed.left, top + fixed.top, right - fixed.right, minOf(bottom - fixed.bottom, keyboardTop))
            }
            if (free.width < minWidth || free.height < minHeight) return null
            // A keyboard that is sliding away can report less than it still covers.
            var left: InkBox? = free
            service.withWindows { windows ->
                windows.filter { it.displayId == Display.DEFAULT_DISPLAY && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    .forEach { keyboard ->
                        val covers = Rect().also(keyboard::getBoundsInScreen)
                        left = left?.clearOfKeyboard(InkBox(covers.left, covers.top, covers.right, covers.bottom), minWidth, minHeight)
                    }
            }
            return left
        }

        /** Sizes and places the card. False when there is no room for even one line. */
        fun fit(): Boolean {
            val least = Point(ui.dp(160), ui.dp(if (bar == null) 84 else 136) + answer.lineHeight)
            val area = freeSpace(least.x, least.y) ?: return false
            if (area == space) return true
            val gap = ui.dp(4)
            val width = minOf(content.placement.maxWidth(area, least.x, least.y, gap), ui.dp(356))
            val wanted = if (draft == null) minOf(ui.dp(340), area.height / 2) else minOf(ui.dp(540), area.height * 4 / 5)
            fun measure(height: Int) = root.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            measure(maxOf(least.y, wanted))
            val allowed = content.placement.maxHeight(area, root.measuredWidth, least.y, gap)
            if (root.measuredHeight > allowed) measure(allowed)
            val w = root.measuredWidth
            val h = root.measuredHeight
            val spot = if (placedByUser) area.fit(window.x, window.y, w, h) else content.placement.place(area, w, h, gap)
            window.x = spot.left
            window.y = spot.top
            window.width = spot.width
            window.height = spot.height
            space = area
            return true
        }

        private val refit = Runnable {
            if (!open) return@Runnable
            val before = space
            val fits = try { fit() } catch (_: RuntimeException) { false }
            if (!fits) dismiss() else if (space != before) update()
        }

        private fun update(): Boolean = try {
            manager.updateViewLayout(root, window)
            true
        } catch (_: RuntimeException) {
            dismiss()
            false
        }

        private fun moveTo(x: Int, y: Int) {
            if (!open) return
            val spot = space?.fit(x, y, window.width, window.height) ?: return
            if (spot.left == window.x && spot.top == window.y) return
            placedByUser = true
            window.x = spot.left
            window.y = spot.top
            update()
        }

        private fun jump() {
            val area = space ?: return
            val upperHalf = window.y + window.height / 2 < area.centerY
            moveTo(window.x, if (upperHalf) area.bottom - window.height else area.top)
        }

        private inner class Drag : View.OnTouchListener {
            private val slop = ViewConfiguration.get(service).scaledTouchSlop
            private var grabX = 0f
            private var grabY = 0f
            private var moved = false
            private var held = false

            @SuppressLint("ClickableViewAccessibility")
            override fun onTouch(view: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        grabX = event.rawX - window.x
                        grabY = event.rawY - window.y
                        moved = false
                        held = true
                    }
                    MotionEvent.ACTION_MOVE -> if (held) {
                        val x = event.rawX - grabX
                        val y = event.rawY - grabY
                        if (hypot(x - window.x, y - window.y) > slop) moved = true
                        if (moved) moveTo(x.roundToInt(), y.roundToInt())
                    }
                    MotionEvent.ACTION_UP -> if (held && !moved) view.performClick()
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> held = false
                }
                return true
            }
        }

        // --- coming and going

        private val arrive = OverlayMotion(190) { done ->
            val left = (1f - done) * (1f - done) * (1f - done)
            root.alpha = 1f - left * 0.6f
            root.translationY = ui.dp(12) * left
        }

        fun attach() {
            if (bar != null) service.prepareVoice()
            root.setOnApplyWindowInsetsListener { view, insets ->
                view.removeCallbacks(refit)
                view.post(refit)
                insets
            }
            manager.addView(root, window)
            if (ValueAnimator.areAnimatorsEnabled()) arrive.start()
            touched()
        }

        fun detach() {
            arrive.cancel()
            root.removeCallbacks(expire)
            root.removeCallbacks(refit)
            service.replies.stop()
            service.localVoice.cancel()
            bar?.close()
            if (root.parent != null) manager.removeViewImmediate(root)
        }
    }
}
