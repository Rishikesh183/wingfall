package app.wingfall

import android.graphics.Rect
import android.os.SystemClock.elapsedRealtime
import kotlinx.coroutines.CompletableDeferred

/* Every way a task can end: an answer, a proven result, a question, a drawing, or a stop. */

private const val POST_LENGTH = 280
private const val QUESTION_OPEN = 90_000L
private const val INTERRUPTED = "The previous request was interrupted."
private val refusals = setOf("no", "stop", "cancel", "never mind")

// ---- Answers and questions

/** Hands the screen over to a card. The task itself is over then, and the card can start the next one. */
internal fun TaskRun.present(goOnByVoice: Boolean = false, show: () -> Boolean): Nothing {
    showCard(goOnByVoice, show)
    leave()
}

private fun TaskRun.showCard(goOnByVoice: Boolean, show: () -> Boolean) {
    stop()
    call?.handoff()
    service.clearCursor()
    ink.clear()
    strip.close()
    if (!show()) {
        service.showHandle()
        return
    }
    val listens = goOnByVoice && source?.let { service.handsFree.afterTask(this, it, keepAnswer = true) } == true
    if (!listens) service.endVoiceFollowUp()
}

/** Asks the user something. [resolve] turns the reply into the next goal, or null if it isn't clear yet. */
internal fun TaskRun.ask(question: String, resolve: (String) -> String?): Nothing {
    val origin = here()
    val context = model.contextId
    val until = elapsedRealtime() + QUESTION_OPEN
    val soFar = previous.followedBy(goal, "Waiting for the user to clarify the current task.", notes.all)
        .withProgress(task.checkpoint())
    fun current() = model === ModelSession.current && context === model.contextId &&
        elapsedRealtime() < until && service.sameWindow(origin.windowId)
    traceStep("clarification turn=${journal.turns}")
    present {
        val shown = answer.showStatus(question) { reply, _, byVoice ->
            when {
                !current() -> false
                reply.trim().trimEnd('.').lowercase() in refusals || parseCommand(reply) == Command.Stop -> {
                    service.showHandle()
                    true
                }
                else -> resolve(reply)?.let {
                    service.beginAgent(it, model, origin.windowId, previous = soFar, sourcePackage = origin.packageName, spoken = byVoice)
                } ?: true.also { answer.repeatQuestion(question, spoken) }
            }
        }
        if (shown) answer.repeatQuestion(question, spoken)
        shown
    }
}

internal fun TaskRun.ask(question: String): Nothing = ask(question) { it }

/** Shows an answer, once it was checked against the screen as it is now. */
internal suspend fun TaskRun.reply(answered: AgentAction.Answer): Nothing {
    if (output != null) {
        throw Rethink("An answer does not prove that the action worked. Check its result instead.", R.string.agent_unverified)
    }
    val page = screen
    val post = open && call == null && journal.progressed && researchedPost(goal)
    if (post && answered.text.length > POST_LENGTH) {
        throw Rethink("That is too long for a post. Answer with nothing but the post, in fewer than $POST_LENGTH characters.", R.string.agent_format)
    }
    if (!isValidAnswer(answered, page)) throw Halt(R.string.agent_manual)
    val origin = here()
    if (page == null) {
        // An answer from an earlier look can still move out of the way of a photo.
        hold()
        showAnswer(answered, feed?.placementFor(origin), post)
    }
    val now = readHere { tree.agentSnapshot(origin, ::valid) }
    if (now == null || !page.source.canRefresh(now)) {
        if (now?.requiresPerson() != true && maySettle()) throw LookAgain(220)
        throw Halt(R.string.agent_focus)
    }
    val current = if (scope is ScopedTask.Previews) {
        now.previewRows(scope)?.takeIf(page::sameRows) ?: throw Halt(R.string.agent_focus)
    } else now.forAgent(page.app)
    val sought = search
    val lost = sought != null && !sought.verifiedOn(current) && !wasSeen(sought) &&
        !answersFromPicture(answered) && !leftUnanswered
    val moved = plannedWithImage && page.source != now || !page.sameRows(current)
    // A feed with a playing video never holds still. After one more look, the answer is about what was seen.
    // An answer from the notes of a longer task doesn't depend on an advert on the last page either.
    val fromNotes = open && scope == null && notes.all.isNotEmpty()
    if (lost || moved && !fromNotes && (movingAnswers++ == 0 || scope != null)) {
        throw Rethink("The screen changed. Answer from the rows as they are now.", R.string.agent_focus)
    }
    if (!moved && !isValidAnswer(answered, current)) throw Halt(R.string.agent_focus)
    showAnswer(answered, current.takeUnless { moved }, post)
}

private fun TaskRun.showAnswer(answered: AgentAction.Answer, page: AgentScreen?, post: Boolean): Nothing {
    traceStep("answer checked screen=${screen != null}")
    val origin = here()
    val words = answered.text
    if (open) notes.answered(goal, words)
    if (call != null) done(words)
    rememberTask()
    present(goOnByVoice = true) {
        if (post || scope == ScopedTask.PostDraft && goal.namesX()) {
            val stillHere = { ModelSession.current === model && service.sameWindow(origin.windowId) }
            return@present answer.showPost(words, goal.requestsPhoto(), stillHere, nextGoal(origin, words))
        }
        // What was in somebody's messages does not go on to the next request.
        val context = if (scope is ScopedTask.Previews) "Summarized visible previews." else words
        val shown = answer.show(if (page == null) answered.copy(anchor = null) else answered, page,
            copy = wantsWords(goal) && words.holdsDraft(goal), onFollowUp = nextGoal(origin, context))
        if (shown && !draft) service.speakResponse(spoken, words)
        shown
    }
}

// ---- Going on afterwards

private fun TaskRun.nextGoal(origin: SelectionSource, outcome: String): (String, Boolean, Boolean) -> Boolean =
    { words, handsFree, byVoice ->
        val allowed = ModelSession.current === model && permitted() && (!handsFree || service.handsFree.mayHear(model, origin))
        allowed && service.beginAgent(words, model, origin.windowId, previous = contextWith(outcome),
            voiceSource = origin.takeIf { handsFree }, sourcePackage = origin.packageName, spoken = byVoice)
    }

private fun TaskRun.contextWith(outcome: String) =
    previous.followedBy(goal, outcome, notes.all).withProgress(task.checkpoint())

internal fun TaskRun.completedContext() = contextWith("The previous task finished.")

/** Lets the user add to the goal, or say what should be different. */
internal fun TaskRun.changeCourse(message: String, interrupted: Boolean) {
    service.replies.stop()
    val origin = source
    if (origin == null || !service.sameWindow(origin.windowId)) {
        service.showHandle()
        return
    }
    // [message] can quote the screen. It stays on the phone, and the model only hears how the task ended.
    val outcome = if (interrupted) INTERRUPTED else completedContext().answer
    showCard(goOnByVoice = false) { answer.showStatus(message, nextGoal(origin, outcome)) }
}

private fun TaskRun.rememberTask(interrupted: Boolean = false) {
    val origin = source ?: return
    if (call != null || scope != null || !sharing || !valid() || !service.sameWindow(origin.windowId)) return
    val context = if (interrupted) contextWith(INTERRUPTED) else completedContext()
    service.tasks.remember(origin, model.contextId, model.access, context, elapsedRealtime())
}

// ---- Proven results

/** Ends the task if [quote] is on screen and shows that the goal was reached. */
internal suspend fun TaskRun.finishWithProof(quote: String, keepCursor: Boolean = false, selectedIn: AgentScreen? = null): Nothing {
    val origin = here()
    if (!journal.progressed && screen?.canFinishHere(goal, namedApps) != true) {
        throw Rethink("Nothing was done for the goal yet. Choose a step towards it.", R.string.agent_unverified)
    }
    val secret = output?.outputCheck(quote)
    if (secret != null) {
        // The phone compares this by itself. If it doesn't match, the model isn't told, or it could guess its way there.
        if (!readHere { tree.agentMatches(origin, secret, ::valid) }) throw Halt(R.string.agent_unverified)
        done(text(R.string.agent_evidence, quote))
    }
    val now = readHere { tree.agentSnapshot(origin, ::valid)?.forAgent(appName(origin.packageName)) }
    if (now?.source?.requiresPerson() == true) throw Halt(R.string.agent_challenge)
    if (selectedIn != null && now?.sameNamedSelection(selectedIn, goal, quote) != true) throw Halt(R.string.agent_unverified)
    val seen = screen?.evidence(quote) == true
    val proof = if (seen && now != null && search?.verifiedOn(now) != false) now.result(goal, quote) else null
    if (!proof.isNullOrBlank()) done(text(R.string.agent_evidence, proof), keepCursor = keepCursor)
    throw Rethink(
        if (seen) "That could not be confirmed. Look at the screen as it is now."
        else "That quote proves nothing. Quote a label marked read or selected, not one that can only be tapped.",
        R.string.agent_unverified)
}

/** Ends the task from inside a step. */
internal fun TaskRun.done(
    message: String, mood: DriftMood = DriftMood.DONE, keepCursor: Boolean = false, opened: Boolean = false, revisable: Boolean = false
): Nothing {
    finish(message, mood, keepCursor, opened, revisable)
    leave()
}

/** Shows how the task ended. [opened] if it was only about opening an app, which counts as done. */
internal fun TaskRun.finish(
    message: String, mood: DriftMood, keepCursor: Boolean = false, opened: Boolean = false, revisable: Boolean = false
) {
    if (!active) return
    val succeeded = mood == DriftMood.DONE || opened
    if (succeeded) rememberTask() else if (revisable && journal.progressed) rememberTask(interrupted = true)
    stop()
    if (!keepCursor) service.clearCursor()
    ink.clear()
    if (call != null) return call.finished(message, mood, if (keepCursor) source?.windowId else null)

    // Speaking comes first, so that the microphone does not hear the result.
    if (!draft && strip.visible) service.speakResponse(spoken, message)
    val listens = succeeded && source?.let { service.handsFree.afterTask(this, it, keepAnswer = false) } == true
    val state = when {
        listens -> R.string.drift_follow_up_soon
        mood == DriftMood.DONE -> R.string.agent_done
        mood == DriftMood.PAUSED -> R.string.agent_handed_off
        else -> R.string.agent_stopped
    }
    strip.update(mood, text(state), message, if (listens) R.string.stop else R.string.close, finished = true, keepStop = listens) {
        service.showHandle()
    }
    if (listens) return
    service.endVoiceFollowUp()
    if (!draft && source != null) {
        if (succeeded) strip.offerFollowUp(R.string.agent_continue) { changeCourse(message, interrupted = false) }
        else if (revisable) strip.offerFollowUp(R.string.agent_change) { changeCourse(message, interrupted = true) }
    }
    afterwards(6_000) { service.replies.afterSpeech { service.showHandle() } }
}

/** Ends the task because it can't go on. */
internal fun TaskRun.halt(reason: Int) {
    if (!active) return
    traceStep("stop ${service.resources.getResourceEntryName(reason)} phase=$phase")
    val stuck = reason in setOf(R.string.agent_stuck, R.string.agent_unverified, R.string.agent_missing, R.string.agent_manual)
    if ((stuck || reason == R.string.agent_limit || reason == R.string.agent_focus) && reportSoFar(reason)) return
    finish(text(reason), DriftMood.ERROR, revisable = stuck)
}

/** A long task that gets stuck still hands over what it found, and can go on from there. */
private fun TaskRun.reportSoFar(reason: Int): Boolean {
    val found = notes.all
    val origin = source ?: return false
    if (found.isEmpty() || call != null || tree.activeWindowId() != origin.windowId) return false
    rememberTask(interrupted = true)
    val message = text(R.string.agent_so_far, text(reason), found.takeLast(6).joinToString("\n") { "• $it" })
    showCard(goOnByVoice = false) { answer.showStatus(message, nextGoal(origin, INTERRUPTED)) }
    return true
}

// ---- Drawings

internal suspend fun TaskRun.draw(step: AgentAction.Draw): Nothing {
    if (step.canvas != null && !observing) throw Halt(R.string.agent_needs_screen)
    val canvas = step.canvas?.let { screen?.item(it)?.takeIf(AgentItem::canvas) ?: throw Halt(R.string.agent_canvas_missing) }
    if (canvas != null && screen?.source?.clearCanvas(canvas.target) != true) throw Halt(R.string.agent_canvas_missing)
    val lines = step.drawing.strokeCount
    if (canvas == null) {
        approve(step, service.resources.getQuantityString(R.plurals.agent_sketch, lines, lines), Decision.DIRECT)
        hold()
        val drawn = CompletableDeferred<Unit>()
        if (!ink.show(step.drawing, strip.bounds) { drawn.complete(Unit) }) throw Halt(R.string.agent_canvas_missing)
        drawn.await()
        hold()
        offerDrawing(step.drawing)
        leave()
    }
    approve(step, service.resources.getQuantityString(R.plurals.agent_canvas, lines, lines, canvas.label), Decision.REVIEW)
    hold()
    val origin = here()
    val approved = screen?.source ?: throw Halt(R.string.agent_focus)
    val area = with(canvas.target) { Rect(left, top, right, bottom) }
    val turn = ending
    val written = CompletableDeferred<Boolean>()
    val started = ink.write(step.drawing, area, strip.bounds, {
        approved.stillMatches(tree.agentSnapshot(origin) { ending == turn && valid() })
    }) { written.complete(it) }
    if (!started) throw Halt(R.string.agent_canvas_missing)
    if (!written.await() || !focused()) throw Halt(R.string.agent_unverified)
    done(text(R.string.agent_ink_sent), DriftMood.PAUSED)
}

/** The drawing stays on its paper for a while, with an offer to keep it. */
private fun TaskRun.offerDrawing(drawing: InkDrawing) {
    stop()
    service.endVoiceFollowUp()
    service.clearCursor()
    val turn = ending
    val alone = call == null
    val title = text(if (alone) R.string.agent_done else R.string.talk_title)
    val message = service.resources.getQuantityString(R.plurals.agent_drew, drawing.strokeCount, drawing.strokeCount)
    fun dismiss() {
        if (ending != turn) return
        if (call != null) call.dismissDrawing() else service.showHandle()
    }

    fun save() {
        if (ending != turn) return
        strip.update(DriftMood.WORKING, title, text(R.string.agent_saving), finished = alone)
        afterwards(0) {
            val saved = service.reads.result { service.saveDrawing(drawing) }.getOrDefault(false)
            val status = if (saved) R.string.agent_saved else R.string.agent_save_error
            strip.update(if (saved) DriftMood.DONE else DriftMood.ERROR, title, text(status), R.string.close, finished = alone) { dismiss() }
            afterwards(8_000) { dismiss() }
        }
    }

    call?.keepDrawing(message)
    strip.update(DriftMood.DONE, title, message, R.string.agent_save, finished = alone) { save() }
    afterwards(90_000) { dismiss() }
}
