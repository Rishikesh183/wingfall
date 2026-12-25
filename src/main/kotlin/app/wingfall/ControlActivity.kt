package app.wingfall

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible
import java.time.LocalTime

/** Home: the tide, one place to ask, and the two ways to take Wingfall with you. */
class ControlActivity : Activity() {
    private val ui by lazy { ControlViews(this) }
    private lateinit var goal: EditText
    private lateinit var ask: ImageButton
    private lateinit var stop: ImageButton
    private lateinit var model: Button
    private lateinit var status: TextView
    private lateinit var review: Button
    private lateinit var talk: Button
    private lateinit var float: Button
    private lateinit var sharing: Button
    private lateinit var offline: OfflineAsk
    private var speakWhenFocused = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareDriftWindow()
        with(ui) {
            status = label(size = 15, color = primaryText).apply {
                id = R.id.model_status
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                isVisible = false
            }
            review = button(R.string.confirm, R.id.model_review, mint).apply { isVisible = false }
            val composer = composer()
            talk = tile(R.id.home_talk, R.drawable.drift_talk, coral) { startTalk() }
            float = tile(R.id.control_toggle, R.drawable.drift_float, mint) { toggleFloating() }
            sharing = button(R.string.drift_setup_hint, R.id.control_model_status, Color.TRANSPARENT).apply {
                typeface = font
                textSize = 14f
                setTextColor(muted)
                setOnClickListener { openSettings() }
            }
            setContentView(home(composer))
        }
        offline = OfflineAsk(this, goal, status, review) { busy ->
            ask.isVisible = !busy
            stop.isVisible = busy
        }
    }

    // --- layout

    private fun ControlViews.home(composer: View): View {
        val greeting = title(greeting(), if (compact) 32 else 42)
        val intro = label(R.string.drift_intro, 17)
        val ideas = ideas()
        val settings = iconButton(R.drawable.drift_settings, R.string.drift_settings, 0x66081C24).apply {
            id = R.id.drift_settings
            setOnClickListener { openSettings() }
        }
        val top = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label(R.string.control_name, 18, primaryText).apply {
                typeface = strong
                letterSpacing = 0.02f
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(settings, dp(48), dp(48))
        }
        val content = column().apply {
            val side = pageMargin(560)
            setPadding(side, dp(10), side, dp(10))
            line(top, 0)
            // Leaves the scene in view and settles everything else near the thumb.
            addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
            line(greeting, 0)
            line(intro, 2)
            line(ideas, 16)
            line(composer, 12)
            line(status, 12)
            line(review, 10)
            row(talk, float, gap = 12, stack = config.fontScale > 1.45f)
            line(sharing, 6)
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isFocusableInTouchMode = true
            isVerticalScrollBarEnabled = false
            addView(content, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { view, insets ->
                val edge = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime())
                view.setPadding(edge.left, edge.top, edge.right, edge.bottom)
                // With the keyboard open there is room for the question and little else.
                val typing = insets.isVisible(WindowInsets.Type.ime())
                val tight = typing && config.screenHeightDp < 900
                greeting.isVisible = !tight
                ideas.isVisible = !tight
                intro.isVisible = !tight
                for (extra in listOf(talk, float, sharing)) extra.isVisible = !typing
                insets
            }
        }
        val scene = TideScene(context)
        greeting.viewTreeObserver.addOnGlobalLayoutListener {
            if (!greeting.isShown) return@addOnGlobalLayoutListener
            val spot = IntArray(2).also(greeting::getLocationInWindow)
            scene.floatAbove(spot[1])
        }
        // Touches on the empty middle reach the water behind it.
        content.setOnClickListener { scene.performClick() }
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        return FrameLayout(context).apply {
            addView(scene, MATCH_PARENT, MATCH_PARENT)
            addView(scroll, MATCH_PARENT, MATCH_PARENT)
        }
    }

    /** Things to try. A tap only writes the request, so it can be read or changed before it starts. */
    private fun ControlViews.ideas() = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(28))
        addView(LinearLayout(context).apply {
            for (idea in resources.getStringArray(R.array.home_ideas)) {
                val chip = button(R.string.drift_submit, color = card).apply {
                    text = idea
                    typeface = font
                    textSize = 14.5f
                    minHeight = dp(48)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = ripple(0xCC0E2832.toInt(), 24)
                    setOnClickListener {
                        goal.setText(idea)
                        goal.setSelection(goal.length())
                        goal.requestFocus()
                    }
                }
                addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (childCount > 0) marginStart = dp(8)
                })
            }
        })
    }

    private fun greeting() = when (LocalTime.now().hour) {
        in 5..11 -> R.string.home_morning
        in 12..16 -> R.string.home_afternoon
        in 17..21 -> R.string.home_evening
        else -> R.string.home_late
    }

    private fun ControlViews.composer(): View {
        goal = field(if (compact) R.string.drift_short_prompt else R.string.drift_prompt, R.id.model_prompt).apply {
            background = null
            textSize = 19f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            imeOptions = (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_SEND).also { if (it && ask.isVisible) submit() }
            }
            onEdit { if (::offline.isInitialized) offline.cancel(null) }
        }
        model = button(R.string.control_model_setup, R.id.control_model).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            textSize = 14f
            compoundDrawablePadding = dp(6)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon(R.drawable.drift_model, mint), null,
                icon(R.drawable.model_expand, muted), null)
            setOnClickListener { startActivity(Intent(context, ModelSettings::class.java)) }
        }
        val mic = iconButton(R.drawable.drift_mic, R.string.drift_mic, surface).apply {
            id = R.id.drift_mic
            setOnClickListener { listen() }
        }
        ask = iconButton(R.drawable.drift_send, R.string.drift_submit, mint).apply {
            id = R.id.model_ask
            setOnClickListener { submit() }
        }
        stop = iconButton(R.drawable.drift_stop, R.string.stop, rose).apply {
            id = R.id.model_stop
            isVisible = false
            setOnClickListener { offline.cancel(R.string.model_cancelled) }
        }
        val tools = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(model, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            for (control in listOf(mic, ask, stop)) {
                addView(control, LinearLayout.LayoutParams(dp(50), dp(50)).apply { if (control != mic) marginStart = dp(8) })
            }
        }
        return column().apply {
            background = shape(0xF20B222B.toInt(), 30).apply { setStroke(dp(1), 0x804FE3CF.toInt()) }
            setPadding(dp(14), dp(10), dp(12), dp(12))
            line(goal, 0)
            line(tools, 6)
        }
    }

    private fun ControlViews.tile(viewId: Int, glyph: Int, tint: Int, action: () -> Unit) =
        button(R.string.talk_title, viewId, card).apply {
            minHeight = dp(66)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(10))
            compoundDrawablePadding = dp(11)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon(glyph, tint), null, null, null)
            background = ripple(card, 24)
            setOnClickListener { action() }
        }

    // --- state

    override fun onResume() {
        super.onResume()
        // Android only lets an open app start the microphone, so this is where waiting resumes.
        VoiceService.resumeWake(this)
        window.applyCapturePolicy()
        refresh()
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!::offline.isInitialized) return
        if (!focused) return offline.leave()
        refresh()
        if (speakWhenFocused) listen()
    }

    override fun onPause() {
        speakWhenFocused = false
        offline.cancel(null)
        super.onPause()
    }

    override fun onDestroy() {
        offline.close()
        super.onDestroy()
    }

    private fun refresh() {
        val service = ControlService.connected
        val config = ModelSession.current?.config
        talk.setText(if (VoiceService.talking) R.string.home_talk_end else R.string.talk_title)
        float.setText(when {
            service == null -> R.string.drift_setup
            service.showing -> R.string.control_hide
            else -> R.string.control_show
        })
        model.text = when {
            config == null -> getText(R.string.control_model_setup)
            config.phone -> getText(R.string.provider_phone)
            else -> config.model.substringAfterLast('/')
        }
        val access = when {
            service == null && controlStalled() -> R.string.drift_stalled
            service == null && config == null -> R.string.drift_setup_hint
            service == null -> R.string.drift_no_access
            config == null -> R.string.drift_manual
            earlyPlanning -> if (agentVision) R.string.drift_early_vision_mode else R.string.drift_early_text_mode
            agentLive -> if (agentVision) R.string.drift_live_vision_mode else R.string.drift_live_text_mode
            agentVision -> R.string.drift_vision_mode
            agentScreenAccess -> R.string.drift_text_mode
            else -> R.string.drift_agent_off
        }
        sharing.setText(access)
        ask.stateDescription = if (config == null) null else getText(access)
        findViewById<View>(R.id.drift_mic).stateDescription =
            if (service != null && (earlyPlanning || agentLive)) getText(access) else null
    }

    // --- actions

    private fun openSettings() = startActivity(Intent(this, DriftSettings::class.java))

    private fun say(message: Int) {
        status.setText(message)
        status.isVisible = true
    }

    /** Gives the screen back to whatever the user was doing, or explains why it can't. */
    private fun leaveIf(started: Boolean) {
        if (started) moveTaskToBack(true) else say(R.string.control_unavailable)
    }

    private fun toggleFloating() {
        val service = ControlService.connected ?: return accessSettings()
        offline.cancel(null)
        if (!service.showing) return leaveIf(service.showHandle())
        service.hide()
        refresh()
    }

    private fun startTalk() {
        if (!hasWindowFocus()) return
        if (VoiceService.talking) {
            VoiceService.endTalk()
            return refresh()
        }
        // Explain once, on its own screen, what a talk shares before the first one.
        if (ControlService.connected == null || ModelSession.current == null || !microphoneAllowed) {
            startActivity(Intent(this, TalkSettings::class.java))
            return
        }
        VoiceService.startTalk(this)?.let(::say) ?: moveTaskToBack(true)
    }

    private fun listen() {
        if (!hasWindowFocus()) return
        speakWhenFocused = false
        goal.putKeyboardAway()
        val service = ControlService.connected ?: return accessSettings()
        offline.cancel(null)
        if (microphoneAllowed) leaveIf(service.startListening())
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
    }

    private fun submit() {
        if (!hasWindowFocus()) return
        val request = goal.text.toString()
        if (request.isBlank() || request.length > MAX_REQUEST || goal.text.hasAmbiguousFormatting()) {
            return offline.cancel(R.string.model_invalid)
        }
        goal.putKeyboardAway()
        val person = isContactGoal(request)
        val service = ControlService.connected
        if (service == null) {
            // Without Accessibility a model can still answer, but not act.
            if (person || ModelSession.current == null) accessSettings() else offline.ask()
            return
        }
        offline.cancel(null)
        // "Message them" can only be worked out over the app it refers to. A name needs contacts.
        if (person && contactCommand(request)?.named != false && !contactAccess) {
            say(R.string.chat_need_contacts)
            return requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), CONTACTS)
        }
        val started = service.startGoal(request)
        if (started) goal.text.clear()
        leaveIf(started)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        when (requestCode) {
            CONTACTS -> say(if (contactAccess) R.string.chat_retry else R.string.chat_need_contacts)
            MICROPHONE -> when {
                microphoneAllowed -> {
                    speakWhenFocused = true
                    if (hasWindowFocus()) listen()
                }
                shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) -> say(R.string.microphone_denied)
                else -> say(R.string.drift_mic_off)
            }
        }
    }

    private companion object {
        const val MICROPHONE = 1
        const val CONTACTS = 2
        const val MAX_REQUEST = 512
    }
}
