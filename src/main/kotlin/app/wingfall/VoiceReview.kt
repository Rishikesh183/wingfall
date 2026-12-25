package app.wingfall

import android.content.Context
import android.os.SystemClock.elapsedRealtime
import androidx.core.content.edit

private val Context.controlOptions get() = getSharedPreferences("control_options", Context.MODE_PRIVATE)

/** Whether Drift reads its question aloud and listens for the answer. */
internal var Context.voiceApprovals: Boolean
    get() = controlOptions.getBoolean("voice_reviews", true)
    set(on) = controlOptions.edit { putBoolean("voice_reviews", on) }

internal enum class ReviewReply { APPROVE, CANCEL, UNKNOWN }

private val approving = setOf("approve", "approve once", "confirm", "ఆమోదించు", "मंज़ूर", "मंजूर")
private val cancelling = setOf("cancel", "stop", "no", "reject", "వద్దు", "ఆపు", "రద్దు చేయి", "नहीं", "रुको", "रद्द करो")

/** Only these exact words count. Anything else leaves the choice to the buttons. */
internal fun reviewReply(words: String): ReviewReply {
    val said = words.trim().lowercase().trimEnd('.', '!', '।')
    return when (said) {
        in approving -> ReviewReply.APPROVE
        in cancelling -> ReviewReply.CANCEL
        else -> ReviewReply.UNKNOWN
    }
}

private const val ANSWER_WITHIN = 25_000L

/** Asks for an approval out loud. A spoken yes is worth as much as the button, and only while the button is there. */
internal class VoiceReview(private val service: ControlService) {
    private class Question(val stillOpen: () -> Boolean) {
        val until = elapsedRealtime() + ANSWER_WITHIN
    }

    private var asking: Question? = null
    val active get() = asking != null

    fun cancel() {
        asking ?: return
        asking = null
        service.replies.stop()
        service.localVoice.cancel()
    }

    private fun wanted() = service.voiceApprovals && service.speakReplies

    private fun Question.isOpen() = asking === this && elapsedRealtime() < until && wanted() && stillOpen()

    fun start(strip: AgentStrip, prompt: String, current: () -> Boolean,
        reject: () -> Unit = { service.showHandle() }, approve: () -> Unit) {
        cancel()
        val mayListen = service.microphoneAllowed
        if (!mayListen || !wanted()) return
        val question = Question { strip.readableApproval && current() }
        asking = question

        fun heard(words: String) {
            if (!question.isOpen()) return
            cancel()
            when (reviewReply(words)) {
                ReviewReply.APPROVE -> approve()
                ReviewReply.CANCEL -> reject()
                ReviewReply.UNKNOWN -> strip.manualReview()
            }
        }

        fun heardNothing() {
            if (question.isOpen()) strip.manualReview()
            if (asking === question) cancel()
        }

        fun listen() {
            if (!question.isOpen()) return
            strip.listeningForReview()
            service.localVoice.start({}, ::heard) { heardNothing() }
        }

        strip.afterPreview {
            if (question.isOpen()) {
                service.prepareVoice()
                service.replies.speak(service.getString(R.string.voice_review_prompt, prompt)) { listen() }
            }
        }
    }
}
