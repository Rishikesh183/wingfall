package app.wingfall

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.telecom.TelecomManager
import android.os.Looper
import android.os.SystemClock.elapsedRealtime
import android.view.MotionEvent
import android.view.WindowManager

private const val SYSTEM_UI = "com.android.systemui"

// One direct user request. This flow has no model, history, screenshots or speculative retries.
internal class MessageRun(
    private val service: ControlService, manager: WindowManager,
    private val goal: String, private val origin: Int?, private val sourcePackage: String?,
    private val spoken: Boolean, private val clarification: ContactCommand?
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val strip = AgentStrip(service, manager).apply { outside = this@MessageRun::outside }
    private val started = elapsedRealtime()
    private val question = AnswerOverlay(service, manager)
    private var command: ContactCommand? = clarification ?: contactCommand(goal, sourcePackage)
    @Volatile private var running = true
    private var reviewing: ChatState? = null
    private var destination: MessageDestination? = null
    private val body get() = (command as MessageCommand).body
    private var pendingSource: SelectionSource? = null
    private val heading get() = if (command is PhoneCall) R.string.phone_local else R.string.chat_local
    // Set once the approved Send is dispatched. Android can echo that click back as an outside touch.
    private var dispatching = false

    private fun outside(event: MotionEvent) {
        // Same rule as TaskRun: only Android's own injected touch is ignored. A person's tap still stops Drift.
        val own = dispatching && event.deviceId in -1..0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
        if (!own) service.showHandle()
    }

    fun start() {
        traceStep("contact action=${command?.javaClass?.simpleName} named=${command?.named}")
        strip.show()
        strip.update(DriftMood.THINKING, service.getString(heading), service.getString(R.string.agent_starting))
        main.postDelayed({ finish(R.string.preview_expired) }, 40_000)
        strip.afterPreview { if (running) startFromApp() }
    }

    private fun later(delay: Long, work: () -> Unit) {
        main.postDelayed({ if (running) work() }, delay)
    }

    private fun <T> read(work: () -> T?, result: (T?) -> Unit) {
        service.reads.execute {
            if (!running) return@execute
            val value = runCatching(work).getOrNull()
            main.post { if (running) result(value) }
        }
    }

    private fun startFromApp() {
        read({ if (origin == null) service.tree.sessionSource() else service.tree.panelSource() }) { source ->
            // Nothing has happened yet, so a pulled-down shade or a heads-up notification can pass.
            val transient = source?.packageName == SYSTEM_UI
            if ((source == null || transient) && elapsedRealtime() - started < (if (transient) 6000 else 2500) &&
                (origin == null || service.sameWindow(origin))) {
                return@read later(60, ::startFromApp)
            }
            if (source == null || origin != null && source.windowId != origin ||
                sourcePackage != null && source.packageName != sourcePackage || !strip.visible)
                return@read finish(R.string.agent_focus)
            val parsed = command ?: contactCommand(goal, source.packageName)
            val pkg = source.packageName
            // Contacts are read off the main thread. Saved names decide where a spoken name ends.
            read({ service.withSavedNames(goal, parsed ?: missingBody(goal, pkg), pkg) ?: Unresolved }) { refined ->
                traceStep("contact saved parsed=${parsed?.javaClass?.simpleName} refined=${refined?.javaClass?.simpleName}")
                resume(source, parsed, refined as? ContactCommand)
            }
        }
    }

    private object Unresolved

    private fun resume(source: SelectionSource, parsed: ContactCommand?, refined: ContactCommand?) {
        if (!strip.visible) return finish(R.string.agent_focus)
        // "Send a message to Alex" names someone but no text. Ask for the text with the saved name.
        if (parsed == null && refined is ChatLookup) {
            return ask(source, service.getString(R.string.task_message_body, refined.recipient, refined.app.label)) { words ->
                MessageCommand(refined.app, refined.recipient, words)
            }
        }
        val request = refined ?: parsed
        if (request == null) {
            val app = messageNeedsRecipient(goal, source.packageName)
            if (app != null) {
                val prompt = service.getString(R.string.task_message_recipient, app.label)
                return ask(source, prompt, recipientFor = app) { lookupChat(it, app) }
            }
            // It reads like a contact request but has no direct form ("send hi to Alex and Lee",
            // "send Alex the photo"). The model agent can still do it with its usual previews.
            if (clarification == null && service.handOffContact(goal, source.windowId, source.packageName, spoken)) {
                traceStep("contact result=agent_handoff")
                return
            }
            return finish(R.string.chat_example)
        }
        command = request
        if (request.named && !service.contactAccess) return finish(R.string.chat_need_contacts)
        when (request) {
            is MessageCommand -> if (request.app == null) reviewCurrent(source) else openChat(source, request)
            is PhoneCall, is ChatLookup -> previewDestination(source, request)
        }
    }

    private fun ask(source: SelectionSource, prompt: String, recipientFor: ChatApp? = null, build: (String) -> ContactCommand?) {
        if (!strip.visible || service.tree.panelSource() != source) return finish(R.string.agent_focus)
        stop()
        strip.close()
        promptFor(source, prompt, spoken, elapsedRealtime() + 90_000, recipientFor, build)
    }

    private fun promptFor(source: SelectionSource, prompt: String, spoken: Boolean, deadline: Long,
                          recipientFor: ChatApp?, build: (String) -> ContactCommand?) {
        val visible = question.showStatus(prompt) { words, _, byVoice ->
            val next = build(words)
            when {
                elapsedRealtime() >= deadline || !service.sameWindow(source.windowId) -> false
                words.trim().lowercase().trimEnd('.') in setOf("cancel", "stop", "never mind") -> {
                    service.showHandle()
                    true
                }
                next == null || !words.isVisibleValue(MAX_ENTRY) -> {
                    question.repeatQuestion(prompt, byVoice)
                    true
                }
                recipientFor != null && next is ChatLookup -> {
                    question.close()
                    val bodyPrompt = service.getString(R.string.task_message_body, next.recipient, recipientFor.label)
                    promptFor(source, bodyPrompt, byVoice, deadline, null) { MessageCommand(recipientFor, next.recipient, it) }
                    true
                }
                else -> service.beginContact("", source.windowId, source.packageName, byVoice, next)
            }
        }
        if (visible) question.repeatQuestion(prompt, spoken) else service.showHandle()
    }

    private fun unknown(source: SelectionSource, request: ContactCommand) {
        if (!request.named) return finish(R.string.chat_number)
        ask(source, service.getString(R.string.task_contact_name), build = request::withRecipient)
    }

    // One lookup, one visible destination, one dispatch. A lookup never supplies message text.
    private fun previewDestination(source: SelectionSource, request: ContactCommand) {
        pendingSource = source
        service.watchContent(true)
        read({ service.messageDestination(request) }) { target ->
            if (target == null) return@read unknown(source, request)
            if (!strip.visible || service.tree.panelSource() != source) return@read finish(R.string.agent_focus)
            val preview = ContactPreview(request, target, source, service.canPlaceCalls, service.quickNavigation, elapsedRealtime())
            val place = preview.route == ContactRoute.CALL
            val review = preview.review
            traceStep("contact resolved review=$review directCall=$place")
            val label = when {
                place -> R.string.phone_place
                request is PhoneCall -> R.string.phone_dial
                else -> R.string.chat_view
            }
            val title = if (request is ChatLookup) request.app.label else service.getString(R.string.phone_local)
            val who = target.name?.let { "$it · " }.orEmpty() + target.number
            val detail = service.getString(label) + " · " + who
            val expires = elapsedRealtime() + 25_000
            fun proceed(approved: Boolean) {
                if (!running || pendingSource != source) return
                if (!strip.visible || elapsedRealtime() >= expires || !service.sameWindow(source.windowId) ||
                    !review && !service.quickNavigation) return finish(R.string.agent_focus)
                service.voiceReview.cancel()
                strip.update(DriftMood.WORKING, title, service.getString(R.string.chat_checking_target))
                read({ service.messageDestination(request) }) verified@{ fresh ->
                    if (!strip.visible) return@verified finish(R.string.agent_focus)
                    val route = preview.consume(elapsedRealtime(), service.tree.panelSource(), fresh,
                        service.canPlaceCalls, approved) ?: return@verified finish(R.string.agent_focus)
                    pendingSource = null
                    try {
                        if (route == ContactRoute.CALL) {
                            if (!service.canPlaceCalls) return@verified finish(R.string.chat_call_unavailable)
                            val telecom = service.getSystemService(TelecomManager::class.java)
                                ?: return@verified finish(R.string.chat_call_unavailable)
                            telecom.placeCall(Uri.fromParts("tel", target.number, null), Bundle.EMPTY)
                            finish(R.string.phone_requested)
                        } else {
                            val intent = service.messageIntent(target, request)
                                ?: return@verified finish(if (request is PhoneCall) R.string.chat_call_unavailable else R.string.chat_unavailable)
                            service.startActivity(intent)
                            finish(if (request is PhoneCall) R.string.phone_handoff else R.string.chat_lookup_handoff)
                        }
                    } catch (_: SecurityException) {
                        finish(if (request is PhoneCall) R.string.chat_call_unavailable else R.string.chat_unavailable)
                    } catch (_: RuntimeException) {
                        finish(if (request is PhoneCall) R.string.chat_call_unavailable else R.string.chat_unavailable)
                    }
                }
            }
            strip.update(DriftMood.PAUSED, title, detail, if (review) label else R.string.stop, approve = true,
                truncated = { finish(R.string.agent_too_long) }) {
                if (review) proceed(true) else service.showHandle()
            }
            if (review && spoken) service.voiceReview.start(strip, detail, {
                running && pendingSource == source && service.sameWindow(source.windowId)
            }) { proceed(true) }
            if (!review) strip.afterPreview {
                later(850) { if (strip.readableApproval) proceed(false) else finish(R.string.agent_focus) }
            }
            later(25_000) { if (pendingSource != null) finish(R.string.preview_expired) }
        }
    }

    private fun reviewCurrent(source: SelectionSource) {
        read({ service.withChat(source) { it.state } }) { chat ->
            when {
                chat == null -> finish(R.string.chat_open_first)
                chat.body.isNotEmpty() -> finish(R.string.chat_existing)
                else -> preview(chat)
            }
        }
    }

    private fun openChat(source: SelectionSource, request: MessageCommand) {
        read({ service.messageDestination(request) }) { target ->
            if (target == null) return@read unknown(source, request)
            val intent = runCatching { service.messageIntent(target, request) }.getOrNull()
                ?: return@read finish(R.string.chat_unavailable)
            if (!strip.visible || service.tree.panelSource() != source) return@read finish(R.string.agent_focus)
            destination = target
            strip.update(DriftMood.WORKING, request.app!!.label, service.getString(R.string.chat_opening, target.number))
            try {
                service.startActivity(intent)
            } catch (_: RuntimeException) {
                return@read finish(R.string.chat_unavailable)
            }
            val wait = DraftWait(target, body, elapsedRealtime())
            later(150) { awaitDraft(target, wait) }
        }
    }

    private fun awaitDraft(target: MessageDestination, wait: DraftWait, previous: ChatCheck? = null) {
        var stage = ChatCheck.FOREGROUND
        read({
            service.tree.selectionSource()?.takeIf { it.packageName == target.pkg }
                ?.let { source -> service.withChat(source, checking = { stage = it }) { it.state } }
        }) { chat ->
            if (stage != previous) traceStep("draft check=$stage elapsedMs=${elapsedRealtime() - started}")
            when (wait.check(elapsedRealtime(), chat)) {
                DraftWait.Result.PREVIEW -> preview(requireNotNull(chat))
                DraftWait.Result.WAIT -> later(180) { awaitDraft(target, wait, stage) }
                DraftWait.Result.HANDOFF -> {
                    traceStep("draft handoff controls=${chat != null} target=${chat?.let { target.matches(it.title) }} " +
                        "body=${chat?.body == body} button=${chat?.canSend}")
                    finish(R.string.chat_handoff)
                }
            }
        }
    }

    private fun preview(chat: ChatState) {
        if (!strip.visible || !service.sameWindow(chat.source.windowId)) return finish(R.string.agent_focus)
        val request = command as MessageCommand
        val auto = clarification == null && request.quickSend(service.quickNavigation && service.quickGreetings) && destination != null
        traceStep("draft verified automatic=$auto")
        val app = ChatApp.entries.firstOrNull { it.pkg == chat.source.packageName } ?: ChatApp.SMS
        val who = destination?.number?.takeIf { it != chat.title }?.let { chat.title + " · " + it } ?: chat.title
        val detail = service.getString(R.string.chat_preview, app.label, who, body)
        service.watchContent(true)
        reviewing = chat
        val expires = elapsedRealtime() + 25_000
        fun approve() {
            if (!running || reviewing !== chat) return
            service.voiceReview.cancel()
            reviewing = null
            if (!strip.visible || elapsedRealtime() >= expires || !service.sameWindow(chat.source.windowId) ||
                auto && !strip.readableApproval ||
                auto && (!service.quickGreetings || !service.quickNavigation)) return finish(R.string.agent_focus)
            strip.update(DriftMood.WORKING, app.label, service.getString(R.string.chat_checking))
            if (destination == null) fillReply(chat) else dispatch(chat)
        }
        strip.update(DriftMood.PAUSED, service.getString(if (auto) R.string.chat_soon else R.string.agent_review),
            detail, if (auto) R.string.stop else R.string.chat_send, approve = true,
            truncated = { finish(if (destination == null) R.string.agent_too_long else R.string.chat_handoff) }) {
            if (auto) service.showHandle() else approve()
        }
        if (!auto && spoken) service.voiceReview.start(strip, detail, {
            running && reviewing === chat && service.sameWindow(chat.source.windowId)
        }, approve = ::approve)
        if (auto) strip.afterPreview { later(2200, ::approve) }
        later(25_000) { if (reviewing === chat) finish(R.string.preview_expired) }
    }

    fun changed(window: Boolean, editedId: Int?) {
        pendingSource?.let {
            if (editedId == it.windowId || window && !service.sameWindow(it.windowId)) finish(R.string.agent_focus)
        }
        val chat = reviewing ?: return
        if (editedId == chat.source.windowId || window && !service.sameWindow(chat.source.windowId)) {
            finish(R.string.agent_focus)
        }
    }

    private fun fillReply(preview: ChatState) {
        read({ service.withChat(preview.source) { it.state == preview && it.fill(body) { running } } }) { filled ->
            if (filled != true) return@read finish(R.string.agent_focus)
            later(250) { dispatch(preview) }
        }
    }

    // Consume approval once. A failed click or an inconclusive receipt must never cause another click.
    private fun dispatch(preview: ChatState) {
        val target = destination
        dispatching = true
        read({
            if (target != null && service.messageDestination(requireNotNull(command)) != target) false
            else service.withChat(preview.source) {
                it.state.matchesApproval(preview, body) && it.click(body) { running }
            }
        }) { clicked ->
            traceStep("contact clickAccepted=${clicked == true}")
            if (clicked != true) return@read finish(R.string.chat_handoff)
            later(650) {
                var stage = ChatCheck.FOREGROUND
                read({ service.withChat(preview.source, checking = { stage = it }, receipt = true) { it.state } }) { after ->
                    // WhatsApp can expose its "Message" placeholder as text, so check that our words left the box.
                    if (after != null && after.title == preview.title && (after.body.isEmpty() || after.body.trim() != body.trim()))
                        finish(R.string.chat_submitted, DriftMood.DONE)
                    else {
                        traceStep("receipt check=$stage found=${after != null} empty=${after?.body?.isEmpty()}")
                        finish(R.string.chat_unverified)
                    }
                }
            }
        }
    }

    private fun finish(id: Int, mood: DriftMood = DriftMood.PAUSED) {
        if (!running) return
        traceStep("contact result=${service.resources.getResourceEntryName(id)}")
        stop()
        strip.update(mood, service.getString(heading), service.getString(id), R.string.close,
            finished = true) { service.showHandle() }
        // Avoid speaking over a call. Only read the generic result, never the draft or recipient.
        if (id != R.string.phone_requested && strip.visible) service.speakResponse(spoken, service.getString(id))
        main.postDelayed({ service.replies.afterSpeech { service.showHandle() } }, 5000)
    }

    private fun stop() {
        service.voiceReview.cancel()
        running = false
        pendingSource = null
        reviewing = null
        service.watchContent(false)
        main.removeCallbacksAndMessages(null)
    }

    override fun close() {
        stop()
        question.close()
        strip.close()
    }
}
