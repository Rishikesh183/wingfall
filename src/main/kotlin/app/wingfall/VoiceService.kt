package app.wingfall

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock.elapsedRealtime
import android.widget.Toast

/**
 * Keeps the microphone open while the user has asked for it: during a live talk,
 * or while waiting for "hey rishi". Android shows its notification throughout.
 */
class VoiceService : Service() {
    internal companion object {
        private const val CHANNEL = "wingfall_voice"
        private const val NOTIFICATION = 61
        private const val TALK = "app.wingfall.TALK"
        private const val WAKE = "app.wingfall.WAKE"
        private const val STOP = "app.wingfall.STOP"
        private const val TICK_MS = 60L
        private const val REST_MS = 250L
        private const val BLANK_WAKE_MS = 1_100L

        private var running: VoiceService? = null
        private var talkingWith: ModelSession? = null
        val talking get() = talkingWith != null
        val waiting get() = running?.waking == true
        var onStateChanged: (() -> Unit)? = null

        private fun Context.canHear() =
            microphoneAllowed

        /** Null when the talk is starting, otherwise what is missing. */
        fun startTalk(context: Context): Int? {
            if (talking) return null
            val controls = ControlService.connected ?: return R.string.talk_needs_access
            val model = ModelSession.current ?: return R.string.talk_needs_model
            if (!model.config.supportsTalk) return R.string.talk_needs_chat_model
            if (!context.canHear()) return R.string.talk_needs_mic
            if (!Ears.available(context)) return R.string.talk_needs_speech
            if (!controls.showHandle()) return R.string.control_unavailable
            talkingWith = model
            if (!launch(context, TALK)) {
                talkingWith = null
                return R.string.talk_open_app
            }
            onStateChanged?.invoke()
            return null
        }

        /** Safe to call at any time; does nothing unless the user turned the phrase on. */
        fun resumeWake(context: Context) {
            if (context.wakePhraseEnabled && context.canHear() && Ears.available(context) && !waiting) launch(context, WAKE)
        }

        fun stopWake(context: Context) {
            context.wakePhraseEnabled = false
            running?.let { service ->
                service.sleep()
                service.settle()
            }
        }

        fun endTalk() {
            if (talking) running?.endTalk(R.string.talk_ended, false) ?: run { talkingWith = null }
        }

        /** The model or what it may see has changed, so permission to share has too. */
        fun revoke(model: ModelSession) {
            if (talkingWith !== model) return
            if (Looper.myLooper() == Looper.getMainLooper()) endTalk()
            else Handler(Looper.getMainLooper()).post { if (talkingWith === model) endTalk() }
        }

        fun displayChanged() { running?.session?.moved() }

        private fun launch(context: Context, action: String) = try {
            // A failed startForeground after startForegroundService would crash the app; this only returns false.
            context.startService(Intent(context, VoiceService::class.java).setAction(action)) != null
        } catch (_: RuntimeException) {
            false
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var session: TalkSession? = null
    private var ears: Ears? = null
    private var waking = false
    private var listening = false
    private var resumeAt = 0L
    private var wokenAt = 0L
    private var command = TurnDetector()

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        val stopping = intent?.action == STOP
        // Android requires the notification even when there turns out to be nothing to do.
        if (!foreground()) {
            if (talking) endTalk(R.string.talk_open_app, false) else settle()
            return START_NOT_STICKY
        }
        when {
            stopping && talking -> endTalk(R.string.talk_ended, false)
            stopping -> stopWake(this)
            intent?.action == TALK && session == null -> beginTalk()
            intent?.action == WAKE -> wake()
            else -> settle()
        }
        return START_NOT_STICKY
    }

    private fun foreground(): Boolean = try {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.talk_settings), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, VoiceService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 1, Intent(this, TalkSettings::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(NOTIFICATION, Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.quick_tile)
            .setContentTitle(getString(if (talking) R.string.talk_title else R.string.wake_title))
            .setContentText(getString(if (talking) R.string.talk_notice else R.string.wake_notice))
            .setContentIntent(open).setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        true
    } catch (_: RuntimeException) {
        false
    }

    // --- live talk

    private fun beginTalk() {
        val model = talkingWith
        val controls = ControlService.connected
        if (model == null || controls == null || !valid()) return endTalk(R.string.talk_ended, false)
        rest()
        session = TalkSession(controls, model, ::endTalk).also { it.start() }
        main.post(guard)
    }

    private fun valid(): Boolean {
        val controls = ControlService.connected ?: return false
        return talkingWith === ModelSession.current && controls.showing && canHear() &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    }

    private val guard = object : Runnable {
        override fun run() {
            if (session == null) return
            if (!valid()) endTalk(R.string.talk_ended, false) else main.postDelayed(this, 500)
        }
    }

    private fun endTalk(reason: Int, keepResult: Boolean) {
        if (!talking) return
        talkingWith = null
        main.removeCallbacks(guard)
        val ended = session
        session = null
        ended?.close(keepResult)
        onStateChanged?.invoke()
        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        if (wakePhraseEnabled) wake()
        settle()
    }

    // --- wake phrase

    private fun wake() {
        if (!wakePhraseEnabled || !canHear()) return settle()
        if (!waking) {
            waking = true
            main.post(waiter)
        }
        if (!talking) foreground()
        onStateChanged?.invoke()
    }

    private fun sleep() {
        waking = false
        main.removeCallbacks(waiter)
        ears?.close()
        ears = null
        listening = false
        command = TurnDetector()
        wokenAt = 0L
        onStateChanged?.invoke()
    }

    private fun rest() {
        if (listening) ears?.rest()
        listening = false
        command = TurnDetector()
        wokenAt = 0L
    }

    /** Never compete with a call, a running task or a locked phone for the microphone. */
    private fun mayListen(): Boolean {
        val controls = ControlService.connected ?: return false
        return !talking && controls.idle && !controls.localVoice.isListening &&
            getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            getSystemService(AudioManager::class.java).mode == AudioManager.MODE_NORMAL
    }

    private val waiter = object : Runnable {
        override fun run() {
            if (!waking) return
            val now = elapsedRealtime()
            if (!mayListen()) {
                rest()
                main.postDelayed(this, 600)
                return
            }
            if (!listening && now >= resumeAt) listenForPhrase()
            if (wokenAt > 0) {
                val ready = command.poll(now) as? TurnDetector.Event.Finish
                if (ready != null) act(ready.text)
                else if (command.text.isEmpty() && now - wokenAt > BLANK_WAKE_MS) act("")
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun listenForPhrase() {
        listening = true
        val engine = ears ?: Ears(this).also { ears = it }
        engine.listen({ heard ->
            WakePhrase.commandAfter(heard)?.let { rest ->
                if (wokenAt == 0L) wokenAt = elapsedRealtime()
                command.hear(rest, elapsedRealtime())
            }
        }) { end ->
            listening = false
            resumeAt = elapsedRealtime() + if (end == Ears.End.FAILED) REST_MS * 8 else REST_MS
            if (end == Ears.End.DENIED) stopWake(this)
            else if (wokenAt > 0 && command.text.isNotEmpty()) act(command.text)
        }
    }

    private fun act(request: String) {
        rest()
        // Let go of the microphone before the next listener asks for it.
        resumeAt = elapsedRealtime() + 1_500
        val controls = ControlService.connected ?: return
        main.postDelayed({
            when {
                request.isBlank() -> controls.startListening()
                TalkPhrases.starts(request) -> startTalk(this)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                else -> controls.startGoal(request, spoken = true)
            }
        }, 120)
    }

    private fun settle() {
        if (waking || talking) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        endTalk(R.string.talk_ended, false)
        sleep()
        if (running === this) running = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
        onStateChanged?.invoke()
    }
}
