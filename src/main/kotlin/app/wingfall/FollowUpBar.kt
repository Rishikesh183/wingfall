package app.wingfall

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.doOnPreDraw

/** The line under an answer where the user can type or say what comes next. */
@SuppressLint("ViewConstructor")
internal class FollowUpBar(
    private val service: ControlService,
    private val ui: ControlViews,
    private val host: Host,
    private val newVoice: () -> LocalVoice
) : LinearLayout(service) {
    interface Host {
        val open: Boolean
        /** Something happened, so the card should stay a while longer. */
        fun touched()
        /** Lets the card take the keyboard. False when the window is gone. */
        fun takeKeyboard(): Boolean
        fun send(goal: String, handsFree: Boolean, spoken: Boolean)
        fun dismiss()
    }

    var typing = false
        private set
    private var hearing: LocalVoice? = null
    private var attempt = 0

    private val field = ui.field(R.string.drift_follow_up, R.id.drift_follow_up).apply {
        background = null
        minHeight = ui.dp(48)
        setPaddingRelative(ui.dp(16), 0, 0, 0)
        imeOptions = (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or EditorInfo.IME_ACTION_SEND or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        setOnFocusChangeListener { _, focused -> if (focused) startTyping() }
        setOnClickListener { startTyping() }
        onEditorSubmit(EditorInfo.IME_ACTION_SEND) { sendTyped() }
    }
    private val mic = ui.iconButton(R.drawable.drift_mic, R.string.drift_follow_up_speak, 0, ui.mint).apply {
        id = R.id.drift_follow_up_mic
        setOnClickListener {
            service.endVoiceFollowUp()
            if (hearing == null) listen(newVoice(), handsFree = false) else stopListening()
        }
    }
    private val send = ui.iconButton(R.drawable.drift_send, R.string.drift_follow_up_send, ui.mint).apply {
        id = R.id.drift_follow_up_send
        background = android.graphics.drawable.InsetDrawable(background, ui.dp(5))
        setOnClickListener { sendTyped() }
    }
    val empty get() = field.text.isNullOrEmpty()

    init {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        background = ui.shape(ui.surface, 24)
        addView(field, LayoutParams(0, MATCH_PARENT, 1f))
        addView(mic, ui.dp(48), MATCH_PARENT)
        addView(send, ui.dp(48), MATCH_PARENT)
        field.onEdit {
            // Typing takes over from talking.
            if (hearing != null) {
                service.endVoiceFollowUp()
                stopListening()
            }
            showSend()
            host.touched()
        }
        showSend()
    }

    private fun showSend() {
        send.isEnabled = !field.text.isNullOrBlank()
        send.alpha = if (send.isEnabled) 1f else 0.4f
    }

    private val keyboard get() = service.getSystemService(InputMethodManager::class.java)

    fun showKeyboard() = field.windowInsetsController?.show(WindowInsets.Type.ime())

    private fun startTyping() {
        if (!host.open) return
        service.replies.stop()
        service.endVoiceFollowUp()
        stopListening()
        if (!typing) {
            typing = true
            if (!host.takeKeyboard()) return
            field.requestFocus()
            host.touched()
        }
        if (field.hasWindowFocus()) showKeyboard()
    }

    private fun sendTyped() {
        val words = field.text.toString().trim()
        if (!host.open || words.isEmpty()) return
        when {
            parseCommand(words) == Command.Stop -> host.dismiss()
            acceptable(words) -> host.send(words, handsFree = false, spoken = false)
        }
    }

    private fun acceptable(words: String): Boolean {
        if (!field.text.hasAmbiguousFormatting() && (isContactGoal(words) || validTaskGoal(words))) return true
        service.endVoiceFollowUp()
        Toast.makeText(service, R.string.model_refused, Toast.LENGTH_SHORT).show()
        return false
    }

    /** [handsFree] listening starts by itself, so it never interrupts something being typed. */
    fun listen(voice: LocalVoice, handsFree: Boolean): Boolean {
        if (!host.open || hearing != null || handsFree && (typing || field.text.isNotBlank())) return false
        if (!service.microphoneAllowed) {
            Toast.makeText(service, R.string.drift_mic_off, Toast.LENGTH_LONG).show()
            return false
        }
        if (typing) keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        service.replies.stop()
        if (service.speakReplies) service.replies.prepare()
        voice.language = VoicePreference.language
        hearing = voice
        val mine = ++attempt
        showMic(listening = true, hint = if (handsFree) R.string.drift_follow_up_listening else R.string.pill_listening)
        host.touched()

        fun mine() = host.open && mine == attempt && hearing === voice
        fun giveUp() {
            stopListening()
            service.endVoiceFollowUp()
        }
        // The microphone opens only once its stop control has really been drawn.
        mic.doOnPreDraw {
            mic.post {
                if (!mine()) return@post
                if (!mic.isShown || mic.width == 0) return@post giveUp()
                voice.start({ words -> if (mine()) field.hint = words }, { words -> if (mine()) heard(words, handsFree) },
                    { reason ->
                        if (mine()) {
                            giveUp()
                            Toast.makeText(service, reason, Toast.LENGTH_SHORT).show()
                        }
                    })
            }
        }
        return true
    }

    private fun heard(words: String, handsFree: Boolean) {
        stopListening()
        when {
            isVoiceFollowUpStop(words) -> host.dismiss()
            // Half a typed question is kept, and the user checks the two together.
            field.text.isNotBlank() -> field.append(" $words")
            words.isBlank() -> Unit
            parseCommand(words) == Command.Stop -> host.dismiss()
            acceptable(words) -> host.send(words, handsFree, spoken = true)
        }
    }

    private fun showMic(listening: Boolean, hint: Int) {
        mic.setImageDrawable(if (listening) ui.icon(R.drawable.drift_stop, ui.rose) else ui.icon(R.drawable.drift_mic, ui.mint))
        mic.contentDescription = service.getString(if (listening) R.string.pill_stop else R.string.drift_follow_up_speak)
        field.setHint(hint)
    }

    fun stopListening() {
        val voice = hearing ?: return
        hearing = null
        attempt++
        voice.cancel()
        showMic(listening = false, hint = R.string.drift_follow_up)
    }

    fun close() {
        stopListening()
        if (typing) keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        typing = false
    }
}
