package app.wingfall

import android.Manifest.permission.CALL_PHONE
import android.Manifest.permission.READ_CONTACTS
import android.Manifest.permission.RECORD_AUDIO
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.core.view.isVisible

/** Everything the user can allow or turn off, grouped by what it is about. */
class DriftSettings : Activity() {
    /** One switch. The stored choice is the truth, and the switch only ever shows it. */
    private inner class Choice(
        val view: Switch, val name: Int, val read: () -> Boolean,
        val detail: (PlannerConfig?) -> Int, val usable: (PlannerConfig?) -> Boolean, val shown: (PlannerConfig?) -> Boolean
    ) {
        fun refresh(config: PlannerConfig?) = with(view) {
            isEnabled = usable(config)
            isVisible = shown(config)
            isChecked = read()
            alpha = if (isEnabled) 1f else 0.6f
            text = ui.itemText(name, getString(detail(config)))
        }
    }

    /** One row that opens something, with a line saying how things stand. */
    private class Link(val view: Button, val name: Int, val state: () -> CharSequence)

    private data class Need(val view: Button, val icon: Int, val met: () -> Boolean)

    private val needs = mutableListOf<Need>()
    private lateinit var ready: TextView
    private val ui by lazy { ControlViews(this) }
    private val choices = mutableListOf<Choice>()
    private val links = mutableListOf<Link>()
    private var showingChoices = false
    private var shownFor: ModelSession? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareDriftWindow()
        setContentView(with(ui) {
            page {
                header(R.string.drift_settings) { finish() }
                checklist()
                brain()
                sight()
                voice()
                everywhere()
                people()
            }
        })
    }

    /** The three things Drift needs, and whether it has them. Each opens the place to put it right. */
    private fun LinearLayout.checklist() = with(ui) {
        fun need(name: Int, icon: Int, open: () -> Unit, met: () -> Boolean) = button(name, color = card).apply {
            textSize = 13.5f
            compoundDrawablePadding = dp(6)
            setPadding(dp(6), dp(13), dp(6), dp(11))
            setOnClickListener { open() }
            needs += Need(this, icon, met)
        }
        ready = title(R.string.drift_ready, 17)
        line(ready, 20)
        row(need(R.string.need_ai, R.drawable.drift_model, { startActivity(Intent(context, ModelSettings::class.java)) }) {
            ModelSession.current != null
        }, need(R.string.need_screen, R.drawable.model_device, ::accessSettings) { ControlService.connected != null },
            need(R.string.need_mic, R.drawable.drift_mic, { allow(RECORD_AUDIO, granted(RECORD_AUDIO)) }) { granted(RECORD_AUDIO) },
            gap = 10, stack = config.fontScale > 1.45f)
    }

    private fun LinearLayout.brain() = titled(R.string.settings_brain) {
        link(R.string.drift_model, R.drawable.drift_model, R.id.control_model, ModelSettings::class.java) {
            val config = ModelSession.current?.config
            when {
                config == null -> getString(R.string.control_model_setup)
                config.phone -> getString(R.string.provider_phone)
                else -> getString(config.provider.title) + " · " + config.model
            }
        }.apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        choice(R.id.screen_quick, R.string.screen_quick, { quickNavigation }, { quickNavigation = it },
            { R.string.drift_quick_detail })
        choice(R.id.agent_opens_freely, R.string.agent_opens_freely, { opensFreely }, { opensFreely = it },
            { if (agentScreenAccess) R.string.agent_opens_freely_detail else R.string.drift_enable_first },
            usable = { agentScreenAccess && quickNavigation })
        choice(R.id.agent_early_planning, R.string.drift_early, { earlyPlanning }, { earlyPlanning = it },
            { if (canPlanEarly(it)) R.string.drift_early_detail else R.string.drift_early_enable },
            usable = ::canPlanEarly, shown = { it?.supportsEarlyPlanning == true })
    }

    private fun canPlanEarly(config: PlannerConfig?) =
        config?.supportsEarlyPlanning == true && agentScreenAccess && quickNavigation

    private fun LinearLayout.sight() = titled(R.string.drift_privacy) {
        choice(R.id.agent_screen_access, R.string.drift_agent, { agentScreenAccess }, { agentScreenAccess = it },
            { if (it == null) R.string.drift_choose_first else R.string.drift_agent_detail }, usable = { it != null })
        choice(R.id.agent_vision, R.string.drift_vision, { agentVision }, { agentVision = it }, {
            when {
                it != null && !it.supportsVision -> R.string.drift_vision_off
                !agentScreenAccess -> R.string.drift_enable_first
                agentLive -> R.string.drift_vision_live
                else -> R.string.drift_vision_detail
            }
        }, usable = { agentScreenAccess && it?.supportsVision == true })
        choice(R.id.agent_live, R.string.drift_live, { agentLive }, { agentLive = it }, {
            when {
                !agentScreenAccess -> R.string.drift_live_enable
                agentVision -> R.string.drift_live_images
                else -> R.string.drift_live_detail
            }
        }, usable = { agentScreenAccess && it?.isRealtime == true }, shown = { it?.isRealtime == true })
        choice(R.id.local_capture, R.string.local_capture, { allowLocalCapture }, ::allowCapture,
            { R.string.local_capture_detail })
    }

    private fun allowCapture(allowed: Boolean) {
        allowLocalCapture = allowed
        window.applyCapturePolicy()
        // A window keeps the rule it was opened with, so the floating button is opened again.
        val service = ControlService.connected ?: return
        if (service.showing) {
            service.hide()
            service.showHandle()
        }
    }

    private fun LinearLayout.voice() = titled(R.string.settings_voice) {
        link(R.string.talk_settings, R.drawable.drift_talk, R.id.talk_settings, TalkSettings::class.java) {
            getText(R.string.talk_settings_detail)
        }
        link(R.string.drift_microphone, R.drawable.drift_mic, R.id.drift_mic, ::microphoneSettings) {
            getText(if (granted(RECORD_AUDIO)) R.string.drift_mic_on else R.string.drift_mic_hint)
        }
        choice(R.id.drift_speak_replies, R.string.drift_speak_replies, { speakReplies }, { on ->
            speakReplies = on
            if (!on) ControlService.connected?.run {
                voiceReview.cancel()
                replies.stop()
            }
        }, { R.string.drift_speak_detail })
        choice(R.id.drift_speak_typed, R.string.drift_speak_typed, { speakTypedReplies }, { on ->
            speakTypedReplies = on
            if (!on) ControlService.connected?.replies?.stop()
        }, { R.string.drift_speak_typed_detail })
        choice(R.id.voice_reviews, R.string.voice_reviews, { voiceApprovals }, { on ->
            voiceApprovals = on
            if (!on) ControlService.connected?.voiceReview?.cancel()
        }, { R.string.voice_reviews_detail })
        choice(R.id.drift_follow_up_voice, R.string.drift_follow_up_voice, { followUpVoiceEnabled }, { on ->
            followUpVoiceEnabled = on
            if (!on) ControlService.connected?.handsFree?.turnOff()
        }, { R.string.drift_follow_up_detail }, usable = { it != null && !it.isRealtime })
    }

    private fun LinearLayout.everywhere() = titled(R.string.drift_assistant) {
        link(R.string.drift_access, R.drawable.drift_access, R.id.control_access, ::accessSettings) {
            getText(when {
                ControlService.connected != null -> R.string.control_enabled
                controlStalled() -> R.string.control_stalled
                else -> R.string.control_not_enabled
            })
        }
        link(R.string.drift_entries, R.drawable.drift_entries, R.id.drift_entries, DriftEntrySettings::class.java) {
            getText(R.string.drift_entries_detail)
        }
        link(R.string.drift_tools, R.drawable.drift_tools, R.id.drift_tools, MainActivity::class.java) {
            getText(R.string.drift_tools_detail)
        }
    }

    private fun LinearLayout.people() = titled(R.string.chat_settings, R.string.chat_help) {
        link(R.string.chat_contacts, R.drawable.drift_person, View.NO_ID, { allow(READ_CONTACTS, contactAccess) }) {
            getText(if (contactAccess) R.string.chat_contacts_enabled else R.string.chat_contacts_hint)
        }
        link(R.string.phone_access, R.drawable.drift_phone, View.NO_ID, { allow(CALL_PHONE, canPlaceCalls) }) {
            getText(if (canPlaceCalls) R.string.phone_enabled else R.string.phone_hint)
        }
        choice(R.id.chat_greetings, R.string.chat_greetings,
            { quickNavigation && contactAccess && quickGreetings }, { quickGreetings = it },
            { R.string.chat_greetings_hint }, usable = { quickNavigation && contactAccess })
    }

    // --- rows

    private fun LinearLayout.titled(name: Int, help: Int = 0, rows: LinearLayout.() -> Unit) = with(ui) {
        section(name)
        if (help != 0) line(label(help, 14), 6)
        group(rows)
    }

    private fun LinearLayout.link(name: Int, icon: Int, id: Int, page: Class<out Activity>, state: () -> CharSequence) =
        link(name, icon, id, {
            startActivity(Intent(this@DriftSettings, page).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }, R.drawable.model_next, state)

    private fun LinearLayout.link(
        name: Int, icon: Int, id: Int, open: () -> Unit, arrow: Int = R.drawable.model_external, state: () -> CharSequence
    ): Button = with(ui) {
        option(name, name, icon, arrow, id).also { row ->
            row.background = ripple(Color.TRANSPARENT, 0)
            row.setOnClickListener { open() }
            links += Link(row, name, state)
            line(row, 0)
        }
    }

    private fun LinearLayout.choice(
        id: Int, name: Int, read: () -> Boolean, write: (Boolean) -> Unit, detail: (PlannerConfig?) -> Int,
        usable: (PlannerConfig?) -> Boolean = { true }, shown: (PlannerConfig?) -> Boolean = { true }
    ) = with(ui) {
        val view = Switch(context).apply {
            this.id = id
            isSaveEnabled = false
            filterTouchesWhenObscured = true
            typeface = font
            textSize = if (compact) 15f else 16.5f
            setTextColor(primaryText)
            setLineSpacing(0f, 1.14f)
            minHeight = dp(58)
            val inset = dp(if (compact) 13 else 17)
            setPadding(inset, dp(15), inset, dp(15))
            switchPadding = dp(14)
            background = ripple(Color.TRANSPARENT, 0)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(mint, muted))
            trackTintList = ColorStateList(states, intArrayOf(mint, muted))
            setOnCheckedChangeListener { _, on ->
                // Drawing a stored choice must never count as the user making it.
                if (showingChoices) return@setOnCheckedChangeListener
                if (isEnabled && ModelSession.current === shownFor) write(on)
                refresh()
            }
        }
        choices += Choice(view, name, read, detail, usable, shown)
        line(view, 0)
    }

    // --- state

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Android asks only for what is missing. Taking it back happens on the app's own page. */
    private fun allow(permission: String, already: Boolean) =
        if (already) microphoneSettings() else requestPermissions(arrayOf(permission), 1)

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        // Consent belongs to the model that was on screen when it was given.
        shownFor = null
        super.onPause()
    }

    private fun refresh() {
        shownFor = ModelSession.current
        for ((view, icon, met) in needs) {
            val has = met()
            val tint = if (has) ui.mint else ui.coral
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(null, ui.icon(icon, tint), null, null)
            view.setTextColor(tint)
            view.stateDescription = getString(if (has) R.string.need_met else R.string.need_missing)
        }
        ready.setText(if (needs.all { it.met() }) R.string.drift_ready else R.string.drift_not_ready)
        for (link in links) link.view.text = ui.itemText(link.name, link.state())
        showingChoices = true
        try {
            for (choice in choices) choice.refresh(shownFor?.config)
        } finally {
            showingChoices = false
        }
    }
}
