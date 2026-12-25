package app.wingfall

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView

/** Live talk and the "hey rishi" phrase: what they share, and how to turn them on. */
class TalkSettings : Activity() {
    private enum class Want { TALK, WAKE }

    private val ui by lazy { ControlViews(this) }
    private lateinit var talk: Button
    private lateinit var wake: Button
    private lateinit var shares: TextView
    private lateinit var problem: TextView
    private var want: Want? = null
    private val changed = { refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareDriftWindow()
        with(ui) {
            problem = label(size = 15, color = rose).apply {
                id = R.id.talk_problem
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                visibility = View.GONE
            }
            shares = label(size = 14)
            talk = button(R.string.talk_start, R.id.talk_action, mint).apply { setOnClickListener { ask(Want.TALK) } }
            wake = button(R.string.wake_turn_on, R.id.wake_action).apply { setOnClickListener { ask(Want.WAKE) } }
            setContentView(page {
                header(R.string.talk_settings) { finish() }
                line(problem, 14)
                line(panel {
                    line(title(R.string.talk_title, 20), 0)
                    line(label(R.string.talk_about, 15))
                    line(shares, 10)
                    line(talk, 16)
                }, 18)
                line(panel {
                    line(title(R.string.wake_title, 20), 0)
                    line(label(R.string.wake_about, 15))
                    line(label(R.string.wake_battery, 14), 10)
                    line(wake, 16)
                }, 12)
            })
        }
    }

    override fun onResume() {
        super.onResume()
        VoiceService.onStateChanged = changed
        VoiceService.resumeWake(this)
        refresh()
    }

    override fun onPause() {
        if (VoiceService.onStateChanged === changed) VoiceService.onStateChanged = null
        super.onPause()
    }

    private fun refresh() {
        talk.setText(if (VoiceService.talking) R.string.talk_end else R.string.talk_start)
        wake.setText(if (wakePhraseEnabled) R.string.wake_turn_off else R.string.wake_turn_on)
        val model = ModelSession.current?.config
        shares.text = when {
            model == null -> getString(R.string.talk_needs_model)
            agentVision -> getString(R.string.talk_shares_images, model.model)
            agentScreenAccess -> getString(R.string.talk_shares_screen, model.model)
            else -> getString(R.string.talk_shares_words, model.model)
        }
    }

    private fun ask(wanted: Want) {
        problem.visibility = View.GONE
        when {
            wanted == Want.TALK && VoiceService.talking -> VoiceService.endTalk()
            wanted == Want.WAKE && wakePhraseEnabled -> VoiceService.stopWake(this)
            !microphoneAllowed -> {
                want = wanted
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
            }
            wanted == Want.TALK -> begin()
            !Ears.available(this) -> report(R.string.talk_needs_speech)
            ControlService.connected == null -> accessSettings()
            else -> {
                wakePhraseEnabled = true
                VoiceService.resumeWake(this)
            }
        }
        refresh()
    }

    private fun begin() {
        when (val missing = VoiceService.startTalk(this)) {
            null -> moveTaskToBack(true)
            R.string.talk_needs_access -> accessSettings()
            R.string.talk_needs_model, R.string.talk_needs_chat_model ->
                startActivity(Intent(this, ModelSettings::class.java))
            else -> report(missing)
        }
    }

    private fun report(message: Int) {
        problem.setText(message)
        problem.visibility = View.VISIBLE
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        val wanted = want ?: return
        want = null
        if (requestCode != MIC || results.isEmpty()) return
        if (results.single() == PackageManager.PERMISSION_GRANTED) ask(wanted)
        else {
            report(R.string.talk_needs_mic)
            if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) microphoneSettings()
        }
    }

    private companion object { const val MIC = 1 }
}
