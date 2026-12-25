package app.wingfall

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.core.view.isVisible

private const val FORGOTTEN_AFTER = 120_000L
private const val DRAWING_STAYS = 12_000L
private const val MESSAGE_STAYS = 4_500L
private const val SUCCESS_STAYS = 550L

internal fun driftMicrophoneOffMessage(voice: LocalVoice) =
    if (voice.isAvailable()) R.string.voice_disabled else R.string.voice_error_engine

/**
 * The panel that opens from the floating button. The user types or speaks here, and the words go to
 * the right place: a message, a task for the assistant, or a command for [ControlRunner].
 * Until they are sent, neither the words nor anything from the screen leave the phone.
 */
internal class ControlPanel(
    private val service: ControlService,
    private val manager: WindowManager,
    private val voice: LocalVoice,
    /** What was said before, if this panel continues a conversation. */
    private val conversation: PreviousExchange? = null
) {
    private val model = ModelSession.current
    private val view = PanelView(service, manager, model)
    private val runner = ControlRunner(service, this)
    private val main = Handler(Looper.getMainLooper())

    private var active = false
    /** The app below was looked at, so commands can be taken. */
    private var ready = false
    private var firstMove: (() -> Unit)? = null
    private var canFollowUp = false
    /** The user did not type this change. */
    private var filling = false
    private var drawing: ScreenArtwork? = null

    /** The page that the numbered list belongs to, while that list is open. */
    var inspection: ControlScreen? = null
        private set
    /** A search that the user could read while typing it. Pressing Run is then enough of a yes. */
    var previewedSearch: PhoneTask? = null
        private set
    var clicking by view::clicking
    val stopReady get() = view.stopReady
    fun showingPreview(words: String) = active && view.showing(words)

    // ---- Opening and closing

    fun show(goal: String? = null, listenNow: Boolean = false, resumeAt: SelectionSource? = null) {
        if (goal == null && voice === service.localVoice) service.prepareVoice()
        followUp = resumeAt
        firstMove = when {
            resumeAt != null -> {
                { if (canFollowUp && runner.observationSource == resumeAt) listen(resumeAt) else service.showHandle() }
            }
            listenNow -> ({ listen() })
            goal != null -> {
                {
                    fill(goal)
                    submit()
                }
            }
            else -> null
        }
        connect()
        view.entry.speak.isEnabled = false
        view.input.isEnabled = false
        view.show()
        active = true
        // Connecting takes a moment, so it starts now. Nothing is sent before the user speaks or submits.
        if (service.agentLive && model != null && model === ModelSession.current && model.config.isValid) {
            idleChannel = model.connectRealtime()
        }
        main.postDelayed(::leave, FORGOTTEN_AFTER)
        runner.start()
    }

    private fun connect() = with(view) {
        touchedOutside = { service.showHandle() }
        keyboardOpening = {
            service.endVoiceFollowUp()
            stopRecognizer()
        }
        stop.setOnClickListener { service.showHandle() }
        hide.setOnClickListener { service.hide() }
        allow.setOnClickListener { runner.confirm() }
        ask.setOnClickListener { submit(withModel = true) }

        entry.options = ::toggleOptions
        entry.submit.setOnClickListener { submit() }
        entry.speak.setOnClickListener { listen() }
        input.onEditorSubmit(EditorInfo.IME_ACTION_GO) { submit() }
        input.onEdit { edited() }

        voice.cancel = ::stopVoice
        voice.options = ::toggleOptions
        voice.resized = ::render
        voice.type = {
            stopVoice()
            keyboard(true)
        }

        quick.isChecked = service.quickNavigation
        quick.setOnClickListener { service.quickNavigation = quick.isChecked }
        inspect.setOnClickListener {
            service.endVoiceFollowUp()
            stopRecognizer()
            keyboard(false)
            if (labels.isVisible) {
                share.isChecked = false
                showList(false)
            } else runner.inspect()
        }
        share.setOnCheckedChangeListener { _, on -> if (on) runner.inspect() else showList(false) }
        useAgent.isChecked = model != null
        useAgent.setOnCheckedChangeListener { _, on ->
            if (!on) endFeed()
            reflectMode()
            render()
        }
        reflectMode()
    }

    private fun reflectMode() = with(view) {
        val agent = useAgent.isChecked
        guidance.isVisible = !agent
        if (agent) share.isChecked = false
        input.setHint(when {
            !agent -> R.string.screen_hint
            service.agentScreenAccess -> R.string.agent_goal
            else -> R.string.agent_goal_only
        })
    }

    private fun leave() {
        if (active) service.showHandle()
    }

    private fun leaveAfter(time: Long) {
        main.postDelayed({ service.replies.afterSpeech(::leave) }, time)
    }

    fun close() {
        active = false
        endFeed()
        main.removeCallbacksAndMessages(null)
        runner.cancel()
        drawing?.let {
            it.clear()
            if (it.parent != null) manager.removeViewImmediate(it)
        }
        drawing = null
        stopRecognizer()
        view.voice.reset()
        service.clearCursor()
        view.close()
    }

    // ---- The app below

    private val checkOrigin = Runnable {
        val window = runner.windowId
        if (!active || window == null) return@Runnable
        if (service.sameWindow(window) && (followUp == null || mayFollowUp())) return@Runnable
        traceStep("panel stop screen_changed")
        service.showHandle()
        Toast.makeText(service, R.string.screen_changed, Toast.LENGTH_SHORT).show()
    }

    /** Windows come and go in bursts, so one check covers all of a burst. */
    fun checkWindow() {
        if (active && runner.windowId != null && !main.hasCallbacks(checkOrigin)) main.postDelayed(checkOrigin, 100)
    }

    fun contentChanged(window: Int, edited: Boolean) {
        val live = feed
        if (live == null || window != runner.windowId) return
        if (edited) lostFocus() else live.changed(window)
    }

    private fun lostFocus() {
        endVoice()
        view.voice.reset()
        done(service.getString(R.string.agent_focus), leave = true)
    }

    /** The first look at the app is done. [screen] is null if Drift can't or may not see into it. */
    fun showScreen(screen: ControlScreen?, canLaunch: Boolean) {
        ready = true
        canFollowUp = screen != null && !screen.requiresPerson()
        view.canAsk = screen != null || canLaunch
        view.input.isEnabled = true
        view.entry.speak.isEnabled = true
        if (screen != null) changed(screen) else {
            view.app.setText(if (canLaunch) R.string.screen_launch_only else R.string.screen_local_only)
            view.inspect.isVisible = false
            view.guidance.isVisible = false
            if (!canLaunch) view.quick.isVisible = false
        }
        done("", leave = false)
        val move = firstMove
        firstMove = null
        move?.invoke()
    }

    fun changed(screen: ControlScreen, clearNumber: Boolean = false) {
        if (clearNumber) fill("")
        view.app.text = service.getString(R.string.screen_header, screen.packageName, screen.numberedTargets.size)
        showList(false)
    }

    private fun showList(shown: Boolean) {
        if (!shown) {
            inspection = null
            view.labels.text = ""
        }
        view.labels.isVisible = shown
        view.inspect.setText(if (shown) R.string.screen_hide_labels else R.string.screen_labels)
    }

    /** Lists the controls with numbers to use, or, before sharing, exactly what a model would get. */
    fun showLabels(screen: ControlScreen) {
        val sharing = view.share.isChecked
        inspection = screen.takeUnless { sharing }
        view.labels.text = if (sharing) {
            val names = screen.shareableLabels()
            if (names.isEmpty()) service.getString(R.string.screen_empty)
            else service.getString(R.string.screen_names, names.joinToString(" · "))
        } else {
            val rows = screen.numberedTargets.mapIndexed { index, target -> service.controlWords(index + 1, target) }
            rows.joinToString("\n").ifEmpty { service.getString(R.string.screen_no_labels) }
        }
        view.optionsOpen = true
        showList(true)
        done(if (sharing) "" else service.getString(R.string.screen_number_help), leave = false)
    }

    // ---- What the panel says

    /** Only the stop button stays. [message] is for screen readers. */
    fun working(message: String) = present("", message)

    fun review(message: String, confirm: Boolean = true) = present(message, message, confirm)

    private fun present(shown: String, spoken: String, asks: Boolean = false) {
        view.typing = false
        view.optionsOpen = false
        view.message = shown
        view.asking = asks
        view.stop.stateDescription = spoken
        view.render()
        view.scrollToTop()
    }

    fun done(message: String, leave: Boolean) {
        clicking = false
        if (leave) {
            ready = false
            view.optionsOpen = false
            showList(false)
            view.app.setText(R.string.screen_title)
            service.clearCursor()
        }
        view.typing = ready
        view.message = message
        view.asking = false
        view.render()
        view.scrollToTop()
        if (leave) leaveAfter(MESSAGE_STAYS)
    }

    /** All steps worked. Only a [receipt] is worth reading, since the app shows the rest. */
    fun completed(message: String, receipt: Boolean) {
        view.stop.stateDescription = message
        if (receipt) done(message, leave = true) else leaveAfter(SUCCESS_STAYS)
    }

    private fun toggleOptions() {
        if (!ready) return
        view.keyboard(false)
        if (view.voice.isVisible) stopVoice()
        view.optionsOpen = !view.optionsOpen
        if (!view.optionsOpen) view.share.isChecked = false
        view.render()
    }

    /** Draws on top of the app. False if there is no room for it. */
    fun annotate(request: GuideAnnotation, target: ControlTarget?, screen: ControlScreen): Boolean {
        val area = service.area
        fun ControlTarget.within() = Rect(left - area.left, top - area.top, right - area.left, bottom - area.top)
        val edge = (5 * service.resources.displayMetrics.density).toInt()
        val room = Rect(edge, edge, area.width() - edge, area.height() - edge)
        // A list is as large as the page, but there is room between its rows.
        val taken = screen.targets.filter { it.clickable || it.editor || !it.scrollable }.map { it.within() }
        val layer = ScreenArtwork(service)
        if (!layer.render(request, target?.within(), room, taken, view.stopBounds())) return false
        val place = service.layout(area.width())
        place.height = area.height()
        place.flags = place.flags or LayoutParams.FLAG_NOT_TOUCHABLE
        if (runCatching { manager.addView(layer, place) }.isFailure) {
            layer.clear()
            return false
        }
        drawing = layer
        view.stop.stateDescription = service.getString(R.string.guide_annotation)
        main.postDelayed(::leave, DRAWING_STAYS)
        return true
    }

    // ---- Typing

    private fun fill(text: String) {
        filling = true
        view.input.setText(text)
        filling = false
    }

    private fun edited() {
        view.entry.refresh()
        if (filling || !ready) return
        service.replies.stop()
        if (view.voice.isVisible) stopVoice()
        runner.cancel()
        service.clearCursor()
        view.share.isChecked = false
        previewedSearch = null
        val typed = if (view.useAgent.isChecked) null else parseCommand(view.input.text.toString())
        val search = (typed as? Command.Launch)?.destination
        val words = search?.let(service::searchWords)
        if (words != null || view.message.isNotEmpty()) done(words.orEmpty(), leave = false)
        if (words == null) return
        view.afterNextFrame { if (view.readable(words) && view.input.isShown) previewedSearch = search }
    }

    // ---- Speaking

    /** A connection that was made early and has not been used. */
    private var idleChannel: RealtimeChannel? = null
    /** Follows the words and the screen while the user speaks. */
    private var feed: LiveFeed? = null
    /** Made while the user speaks, so that the task that follows can show it at once. */
    var agentStrip: AgentStrip? = null
        private set
    /** The app that a hands-free conversation is about. */
    private var followUp: SelectionSource? = null
    /** Goes up with every end, so that a late result of the recognizer is ignored. */
    private var listening = 0

    private fun mayFollowUp(): Boolean {
        val app = followUp
        return app != null && model != null && service.handsFree.mayHear(model, app)
    }

    private fun stopRecognizer() {
        listening++
        voice.cancel()
    }

    private fun endVoice() {
        service.endVoiceFollowUp()
        followUp = null
        endFeed()
        stopRecognizer()
    }

    private fun stopVoice() {
        if (!active) return service.endVoiceFollowUp()
        endVoice()
        view.voice.reset()
        done("", leave = false)
    }

    /** Ends listening. If a task for [goal] follows, it gets the connection and what was prepared for it. */
    private fun endFeed(goal: String? = null): ListeningState? {
        val idle = idleChannel
        val live = feed
        idleChannel = null
        feed = null
        val used = goal != null && model != null && model === ModelSession.current && validAgentGoal(goal) &&
            !wantsEmailDraft(goal) && scopedTask(goal) == null && deviceQuestions(goal).isEmpty()
        if (live != null) return live.finish(goal.takeIf { used }).also { if (it == null) service.watchContent(false) }
        if (used && service.agentLive && idle?.available == true) return ListeningState(idle)
        idle?.close()
        return null
    }

    private fun listen(resumeAt: SelectionSource? = null) {
        if (!ready || !active) return
        service.replies.stop()
        val agent = model?.takeIf { view.useAgent.isChecked }
        if (resumeAt != null && (agent == null || !service.handsFree.mayHear(agent, resumeAt))) {
            service.showHandle()
            return
        }
        previewedSearch = null
        if (!service.microphoneAllowed) {
            service.endVoiceFollowUp()
            return done(service.getString(driftMicrophoneOffMessage(voice)), leave = false)
        }
        view.keyboard(false)
        service.clearCursor()
        view.share.isChecked = false
        view.optionsOpen = false
        view.typing = false
        voice.language = VoicePreference.language
        if (service.speakReplies) service.replies.prepare()

        val handsFree = agent != null && !agent.config.isRealtime && service.followUpVoiceEnabled
        followUp = resumeAt ?: if (handsFree) startConversation(agent) else null
        // If a conversation was wanted but can't start, the one request still waits for its final words.
        if (followUp == null && !handsFree && agent != null) startFeed(agent)
        view.voice.begin(when {
            followUp != null -> service.getString(R.string.drift_follow_up_listening)
            feed == null -> null
            feed?.channel == null -> service.getString(R.string.drift_preparing_voice)
            else -> service.getString(R.string.agent_live_listening)
        })
        val turn = ++listening
        if (followUp == null) return recognize(turn)
        // Hands-free listening starts only once the user can see how to stop it.
        view.voice.afterStopIsVisible({ recognize(turn) }) {
            if (active && turn == listening && followUp != null) stopVoice()
        }
    }

    private fun startConversation(agent: ModelSession): SelectionSource? = runner.observationSource?.takeIf {
        canFollowUp && service.handsFree.inFront(it) && service.handsFree.begin(agent, voice)
    }

    private fun startFeed(agent: ModelSession) {
        val window = runner.windowId ?: return
        val wanted = service.agentLive || service.earlyPlanning
        if (!wanted || agent !== ModelSession.current || !agent.config.isValid) return
        val channel = if (service.agentLive) idleChannel?.takeIf { it.available } ?: agent.connectRealtime() else null
        idleChannel = null
        val live = LiveFeed(service, agent, channel, ::lostFocus)
        feed = live
        service.watchContent(true)
        live.listen(window)
        if (agentStrip == null) agentStrip = AgentStrip(service, manager)
    }

    private fun recognize(turn: Int) {
        if (!active || turn != listening || !view.voice.isShown) return
        val conversing = followUp != null
        if (conversing && !mayFollowUp()) {
            service.showHandle()
            return
        }
        voice.start(view.voice, ::heardSoFar, { words -> submit(words, conversing = conversing) }) { problem ->
            service.endVoiceFollowUp()
            followUp = null
            endFeed()
            view.voice.reset()
            done(problem, leave = false)
            service.speakResponse(true, problem)
        }
    }

    private fun heardSoFar(words: String) {
        // An email or a message is private, so it is no longer passed on while the user speaks.
        val private = wantsEmailDraft(words) || isContactGoal(words, runner.observationSource?.packageName)
        if (feed != null && private) {
            endFeed()
            view.voice.endLive()
        }
        feed?.speech(words)
        view.voice.partial(if (feed?.channel == null) words else service.getString(R.string.agent_live_active, words))
    }

    // ---- Sending it off

    /** Takes what was [spoken], or else typed. [conversing] if it continues a hands-free conversation. */
    private fun submit(spoken: String? = null, withModel: Boolean = false, conversing: Boolean = false) {
        if (voice.isListening || spoken == null && view.voice.isVisible) return stopVoice()
        service.replies.stop()
        if (!conversing) service.endVoiceFollowUp()
        val text = spoken ?: view.input.text.toString()
        if (conversing && (!mayFollowUp() || isVoiceFollowUpStop(text))) {
            service.showHandle()
            return
        }
        if (!ready || spoken == null && view.input.text.hasAmbiguousFormatting()) {
            service.endVoiceFollowUp()
            endFeed()
            view.voice.reset()
            return done(service.getString(R.string.screen_no_match), leave = !ready)
        }
        val app = runner.observationSource?.packageName
        if (isContactGoal(text, app)) return sendContact(text, app, spoken != null)

        // Opening another app from Wingfall itself needs no model.
        val simple = runner.overOwnApp && (quickGoal(text) as? AgentAction.Open)?.launchOnly == true
        val forAgent = !withModel && !simple && view.useAgent.isChecked && parseCommand(text) != Command.Stop
        if (model != null && forAgent) return sendTask(model, text, spoken != null, conversing)
        sendCommand(text, spoken != null, model.takeIf { withModel })
    }

    private fun sendContact(text: String, app: String?, bySpeech: Boolean) {
        endFeed()
        val window = runner.windowId
        val started = window != null && service.beginContact(text, window, app, bySpeech)
        if (!started && active) done(service.getString(R.string.agent_focus), leave = true)
    }

    private fun sendTask(model: ModelSession, text: String, bySpeech: Boolean, conversing: Boolean) {
        val window = runner.windowId
        val heard = endFeed(text)
        val started = window != null && ModelSession.current === model && service.beginAgent(
            text, model, window, heard, previous = conversation.takeIf { conversing },
            voiceSource = followUp.takeIf { conversing }, spoken = bySpeech)
        if (started) return
        heard?.cancel()
        service.endVoiceFollowUp()
        service.watchContent(false)
        if (!active) return
        view.voice.reset()
        done(service.getString(R.string.model_cancelled), leave = true)
    }

    private fun sendCommand(text: String, bySpeech: Boolean, asked: ModelSession?) {
        service.endVoiceFollowUp()
        endFeed()
        if (bySpeech) {
            view.voice.reset()
            fill(text)
        }
        service.clearCursor()
        view.keyboard(false)
        val share = view.share.isChecked
        view.share.isChecked = false
        runner.run(text, view.quick.isChecked, asked, share, bySpeech)
    }
}
