package app.wingfall

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

// Workmate: Wingfall as the phone's assistant app. The gesture opens Drift over whatever is on screen.

class WorkmateService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Drift reads the screen its own way, and only while it works. Android need not hand anything over.
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
    }
}

class WorkmateSessions : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = Doorway(this)
}

/** Has no window of its own: it opens Drift and leaves. */
private class Doorway(context: Context) : VoiceInteractionSession(context) {
    override fun onPrepareShow(args: Bundle?, flags: Int) {
        super.onPrepareShow(args, flags)
        setUiEnabled(false)
    }

    override fun onShow(args: Bundle?, flags: Int) {
        super.onShow(args, flags)
        try {
            if (context.awake()) startAssistantActivity(quickTileIntent(context))
        } finally {
            hide()
        }
    }
}
