package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Execution
import dev.androidfly.engine.LiveReview
import dev.androidfly.engine.MAX_STEPS
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.key
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Main-thread session owner. The event reader outlives each turn. Every interruption invalidates
 * the generation before cancelling the in-flight request, approval, delay or gesture callback.
 */
class LiveRunner(
    private val scope: CoroutineScope,
    target: AppInfo?,
    private val device: LiveDevice,
    private val model: LiveModel,
    private val pace: Pace,
    private val canOperate: () -> Boolean,
    private val publish: (TaskState) -> Unit,
    private val onEnd: () -> Unit,
    private val voiceEvent: (LiveVoiceEvent) -> Unit = {},
    private val onRecovery: (LiveRecovery) -> Unit = {},
    private val onEvent: (LiveEvent) -> Unit = {},
) {
    private var state = TaskState()
    private var generation = 0L
    private var closed = false
    private var connected = false
    private enum class Launch { MODEL, PICKER, RESUME }
    private var switching = false
    val canSwitchApp get() = connected && !closed && !switching && device.apps.isNotEmpty()
    var currentApp: AppInfo? = target
        private set
    private val target get() = checkNotNull(currentApp)
    private val appLabel get() = currentApp?.name ?: "Say what you need"
    private var choosingApp = false
    private var lastHandoffAt = -1
    private var manualPause = false
    private var pausedQuestion: String? = null
    private var windowMuted = false
    private enum class SpeechPhase { IDLE, RECORDING, TRANSCRIBING }
    private var speech = SpeechPhase.IDLE
    private val speechPending get() = speech != SpeechPhase.IDLE
    private var localHold: Job? = null
    private var beforeSpeech: TaskState? = null
    private var pendingEffect: PendingEffect? = null
    private data class PendingEffect(
        val before: Snapshot, val step: LiveGate.Permit, val requiredTab: String?, val point: ImagePoint?,
    )
    private var speaking = false
    private var task: Job? = null
    private var startup: Job? = null
    private var approval: CompletableDeferred<Boolean>? = null
    private var reviewSpeech: Job? = null
    private var reviewPrompt: Job? = null
    private val sendPrompt get() = if ((followUp?.task ?: goal).any { it in '\u4e00'..'\u9fff' })
        "可修改内容，或说「确认发送」「不要发送」" else "Say “Send it”, “Don’t send”, or give an edit"
    private var visibilityEpoch = 0L
    private var goal = ""
    private var speechItemId: String? = null
    private var previous: String? = null
    private var question: String? = null
    private var followUp: LiveFollowUp? = null
    private var draft: ChatBinding? = null
    private var verified = listOf<String>()
    private var tapFeedback = emptyList<TapFeedback>()
    private data class Interrupted(
        val goal: String, val steps: List<String>, val question: String?, val speechItemId: String?,
        val effect: PendingEffect?, val choosingApp: Boolean, val lastHandoffAt: Int,
        val followUp: LiveFollowUp?, val draft: ChatBinding?, val tapFeedback: List<TapFeedback>,
    )
    private var interrupted: Interrupted? = null
    private var lastAnswer: String? = null
    var dispatching = false
        private set
    var awaitingFocus = false
        private set

    fun start(initialInstruction: String) {
        check(startup == null && !closed)
        show("Connecting to Live…", "Microphone off")
        startup = scope.launch {
            runSafely {
                if (withTimeoutOrNull(50_000L) { model.connect(::receive) } == null) {
                    throw LiveFailure("The Live connection timed out.")
                }
                if (closed) return@runSafely
                if (currentApp != null) awaitScreen(generation)
                else checkpoint(generation)
                connected = true
                model.listen(true)
                if (initialInstruction.isBlank()) listenForNext() else begin(initialInstruction.trim())
            }
        }
    }

    private fun show(message: String, detail: String = "Listening · " + appLabel,
                     phase: Phase = Phase.RUNNING, review: String? = null, operation: LiveOperation? = null,
                     reviewMode: LiveReview? = null) {
        val target = when (operation) {
            is LiveOperation.Gesture -> Box(
                minOf(operation.x, operation.endX), minOf(operation.y, operation.endY),
                maxOf(operation.x, operation.endX) + 1, maxOf(operation.y, operation.endY) + 1,
            )
            is LiveOperation.Semantic -> when (val action = operation.action) {
                is Action.Tap -> action.target.bounds
                is Action.Type -> action.target.bounds
                is Action.Submit -> action.target.bounds
                else -> null
            }
            is LiveOperation.OpenWebsite, null -> null
        }
        state = TaskState(phase, message, verified, review = review, liveDetail = detail, liveTarget = target,
            liveReview = reviewMode)
        if ((!windowMuted && localHold == null) || manualPause) publish(state)
    }

    private fun listenForNext() {
        show(lastAnswer ?: "Listening…", if (lastAnswer == null) "Live · " + appLabel else "Done · Listening for changes")
    }

    // An uncertain or rejected step retires only this instruction. Keeping an empty goal
    // prevents a subsequent "resume" or background utterance from replaying the input.
    private fun requestInstruction(reason: LiveRecovery, message: String) {
        // Only keep an already verified draft for a fresh user turn. An accepted
        // operation, an attempted app switch or a stale chat ends this association.
        val unsent = draft?.takeIf {
            pendingEffect == null && !choosingApp &&
                (reason == LiveRecovery.BLOCKED || reason == LiveRecovery.PROVIDER_TURN)
        }
        if (approval != null) invalidate()
        clearGoal()
        draft = unsent
        if (unsent != null) onEvent(LiveEvent.DRAFT_RETAINED)
        onRecovery(reason)
        val hint = if (unsent != null) "Draft unsent · Ask to review or edit" else "Listening · Give a new instruction"
        show(message, hint, Phase.ASKING)
    }

    private fun invalidate() {
        generation++
        localHold?.cancel()
        localHold = null
        approval?.cancel()
        approval = null
        cancelReviewAudio()
        model.interrupt()
        task?.cancel()
        task = null
        speaking = false
        switching = false
        awaitingFocus = false
    }

    private fun cancelReviewAudio() {
        reviewPrompt?.cancel()
        reviewPrompt = null
        reviewSpeech?.cancel()
        reviewSpeech = null
    }

    /** A sound is an early warning, not a new command. Keep the in-flight turn
     * intact unless the provider confirms a speech turn. */
    fun localSpeechStarted() {
        if (closed || !connected || manualPause || windowMuted || speechPending || speaking || localHold != null ||
            state.phase !in setOf(Phase.RUNNING, Phase.REVIEW) || task?.isActive != true
        ) return
        voiceEvent(LiveVoiceEvent.LOCAL_ONSET)
        localHold = scope.launch {
            delay(1_200)
            localHold = null
            if (!windowMuted) publish(state)
        }
        publish(TaskState(Phase.RUNNING, "Listening for changes…", verified, liveDetail = "Actions suspended"))
    }

    private fun receive(signal: SpeechSignal) {
        if (closed) return
        if (signal is SpeechSignal.Failed) {
            end(Phase.FAILED, signal.message)
            return
        }
        if (!connected || manualPause || windowMuted || switching) return
        val waiting = approval
        if (waiting != null && waiting.isActive && state.phase == Phase.REVIEW &&
            (state.liveReview == LiveReview.SEND || state.liveReview == LiveReview.NAVIGATION)
        ) {
            receiveReview(signal, waiting)
            return
        }
        when (signal) {
            SpeechSignal.Started -> {
                voiceEvent(LiveVoiceEvent.SPEECH_STARTED)
                if (!speechPending) beforeSpeech = state
                invalidate()
                speech = SpeechPhase.RECORDING
                show("Listening…", "Actions suspended · " + appLabel)
            }
            is SpeechSignal.Committed -> {
                if (speech != SpeechPhase.RECORDING) return
                invalidate()
                speech = SpeechPhase.TRANSCRIBING
                val turn = generation
                show("Understanding…", "Actions suspended · " + appLabel)
                task = scope.launch {
                    runSafely {
                        val text = model.transcribe(signal.itemId).trim()
                        checkpoint(turn)
                        val endSession = END_SESSION.matches(text)
                        val shortStop = !endSession && STOP.matches(text)
                        // Speech onset already suspended all pending actions. Check a short
                        // stop against the original audio before muting a possible redirect.
                        val confirmed = shortStop && model.confirmStop(signal.itemId)
                        checkpoint(turn)
                        speech = SpeechPhase.IDLE
                        val prior = beforeSpeech
                        beforeSpeech = null
                        when {
                            text.isEmpty() -> {
                                voiceEvent(LiveVoiceEvent.BACKGROUND)
                                when {
                                    prior?.phase == Phase.PAUSED || prior?.phase == Phase.ASKING -> {
                                        state = prior
                                        if (!windowMuted) publish(prior)
                                    }
                                    goal.isNotEmpty() -> runGoal()
                                    else -> listenForNext()
                                }
                            }
                            endSession -> {
                                voiceEvent(LiveVoiceEvent.END_SESSION)
                                stop("Live ended by voice")
                            }
                            confirmed -> suspendForStop(LiveVoiceEvent.TRANSCRIBED_STOP)
                            shortStop -> {
                                voiceEvent(LiveVoiceEvent.UNCONFIRMED_STOP)
                                clearGoal()
                                show("I didn’t catch that. Please repeat.", "Listening · Actions suspended", Phase.ASKING)
                            }
                            PAUSE.matches(text) -> {
                                show("Paused by voice", "Listening · Say resume or redirect", Phase.PAUSED)
                            }
                            RESUME.matches(text) -> resumeGoal()
                            else -> begin(text, signal.itemId, replying = prior?.phase == Phase.ASKING && question != null)
                        }
                    }
                }
            }
            is SpeechSignal.Failed -> Unit
        }
    }

    /**
     * Keep the original action suspended, with its original expiry, while checking a reply.
     * A newer audio item cancels the check, not the pending question. A redirect cancels both.
     */
    private fun receiveReview(signal: SpeechSignal, waiting: CompletableDeferred<Boolean>) {
        val sending = state.liveReview == LiveReview.SEND
        when (signal) {
            SpeechSignal.Started -> {
                voiceEvent(LiveVoiceEvent.SPEECH_STARTED)
                localHold?.cancel()
                localHold = null
                if (!speechPending) beforeSpeech = state
                cancelReviewAudio()
                model.interrupt()
                speech = SpeechPhase.RECORDING
                state = state.copy(liveDetail = "Listening…", liveTarget = null)
                publish(state)
            }
            is SpeechSignal.Committed -> {
                if (speech != SpeechPhase.RECORDING) return
                speech = SpeechPhase.TRANSCRIBING
                val turn = generation
                state = state.copy(liveDetail = "Checking your reply…")
                publish(state)
                reviewSpeech = scope.launch {
                    runSafely {
                        val text = model.transcribe(signal.itemId).trim()
                        checkpoint(turn)
                        if (approval !== waiting || !waiting.isActive) return@runSafely
                        val response = when {
                            text.isBlank() -> LiveReviewReply.UNCLEAR
                            END_SESSION.matches(text) -> return@runSafely stop("Live ended by voice")
                            STOP.matches(text) -> {
                                if (model.confirmStop(signal.itemId)) {
                                    checkpoint(turn)
                                    return@runSafely suspendForStop(LiveVoiceEvent.TRANSCRIBED_STOP)
                                }
                                LiveReviewReply.UNCLEAR
                            }
                            PAUSE.matches(text) -> return@runSafely pause()
                            else -> model.reviewReply(signal.itemId, text, sending)
                        }
                        checkpoint(turn)
                        if (approval !== waiting || !waiting.isActive || windowMuted) return@runSafely
                        speech = SpeechPhase.IDLE
                        val reviewed = beforeSpeech ?: state
                        beforeSpeech = null
                        val answer = if (response == LiveReviewReply.APPROVE && !affirmativeReview(text, sending)) {
                            LiveReviewReply.UNCLEAR
                        } else response
                        when (answer) {
                            LiveReviewReply.APPROVE -> {
                                onEvent(LiveEvent.REVIEW_BY_VOICE)
                                waiting.complete(true)
                            }
                            LiveReviewReply.DECLINE -> {
                                onEvent(LiveEvent.REVIEW_DECLINED)
                                invalidate()
                                clearGoal()
                                show(if (sending) "Message left unsent" else "Step cancelled")
                            }
                            LiveReviewReply.CHANGE -> {
                                onEvent(LiveEvent.REVIEW_CHANGED)
                                question = null
                                begin(text, signal.itemId, replying = true)
                            }
                            LiveReviewReply.UNCLEAR -> {
                                onEvent(LiveEvent.REVIEW_UNCLEAR)
                                state = reviewed.copy(liveDetail = if (sending) sendPrompt
                                    else "Say yes or no, or tap Allow")
                                publish(state)
                            }
                        }
                    }
                }
            }
            is SpeechSignal.Failed -> Unit
        }
    }

    // A short transcript or model choice can come from background audio. Stop all
    // input and sharing immediately, but keep the connection recoverable. Resume
    // returns to listening and can never replay the interrupted operation.
    private fun suspendForStop(source: LiveVoiceEvent) {
        voiceEvent(source)
        val message = if (source == LiveVoiceEvent.MODEL_STOP) "Possible stop · paused" else "Heard stop · paused"
        if (source == LiveVoiceEvent.MODEL_STOP) interrupted?.let { verified = it.steps }
        clearGoal()
        pause()
        if (!closed) show(message, "Mic off · Tap Resume or Stop", Phase.PAUSED)
    }

    private fun clearGoal() {
        goal = ""
        choosingApp = false
        lastHandoffAt = -1
        speechItemId = null
        previous = null
        question = null
        followUp = null
        draft = null
        tapFeedback = emptyList()
        pausedQuestion = null
        interrupted = null
        pendingEffect = null
        lastAnswer = null
    }

    /** Suspend capture during a persistent obstruction without cancelling a dispatched step.
     * The Android monitor only calls this after checking the target and device lock state.
     */
    fun windowObscured(obscured: Boolean) {
        if (closed || !connected || currentApp == null || switching || windowMuted == obscured) return
        windowMuted = obscured
        if (manualPause) return
        model.listen(!obscured)
        if (obscured) {
            visibilityEpoch++
            // An approval is scoped to a screen the user can still see.
            if (approval?.complete(false) == true) {
                cancelReviewAudio()
                speech = SpeechPhase.IDLE
                beforeSpeech = null
                show("Checking " + appLabel + " again")
            }
            // Muting discards a partially recorded turn. A committed item already
            // belongs to the provider and can finish while screen access waits.
            if (speech == SpeechPhase.RECORDING) {
                invalidate()
                speech = SpeechPhase.IDLE
                beforeSpeech = null
                show("Please repeat your instruction", "Live · Listening", Phase.ASKING)
            }
            val phase = if (state.phase == Phase.PAUSED) Phase.PAUSED else Phase.RUNNING
            publish(TaskState(phase, "Waiting for " + appLabel, verified,
                liveDetail = "App covered · Microphone off"))
        } else {
            publish(state)
        }
    }

    /** Opening the keyboard before giving an instruction isn't a takeover.
     * A deliberate touch during an active operation still gives the user priority. */
    fun outsideTouch() {
        if (connected && !windowMuted && !manualPause && !dispatching && !awaitingFocus &&
            goal.isNotBlank() && task?.isActive == true && !speechPending
        ) pause()
    }

    fun pause() {
        if (closed || manualPause) return
        if (!connected) return stop("Live setup cancelled")
        if (state.phase == Phase.ASKING) pausedQuestion = question
        manualPause = true
        speech = SpeechPhase.IDLE
        beforeSpeech = null
        invalidate()
        try {
            model.listen(false)
        } catch (_: Exception) {
            return stop("Live connection ended")
        }
        show("Paused · " + appLabel, "Mic off · Tap Resume", Phase.PAUSED)
    }

    fun resume() {
        if (closed || !connected || switching || state.phase != Phase.PAUSED) return
        try {
            // A tap can arrive before the next window poll, in either direction.
            // Trust the selected window we see now, never the last mute marker.
            if (currentApp != null && currentScreen() == null) {
                openFromControls(target, Launch.RESUME)
                return
            }
            if (manualPause || windowMuted) model.listen(true)
        } catch (_: Exception) {
            return stop("Return to the selected app and start Live again")
        }
        windowMuted = false
        manualPause = false
        resumeGoal()
    }

    /** Called only after the local picker paused sharing and the user chose an app.
     * A manual selection starts with an empty goal, including when a review was pending. */
    fun switchApp(app: AppInfo) {
        if (!canSwitchApp || !manualPause || app !in device.apps) return
        clearGoal()
        verified = emptyList()
        openFromControls(app, Launch.PICKER)
    }

    private fun openFromControls(app: AppInfo, reason: Launch) {
        invalidate()
        manualPause = false
        switching = true
        val turn = generation
        task = scope.launch {
            runSafely {
                if (openApp(turn, app, reason)) resumeGoal()
            }
        }
    }

    private suspend fun openApp(turn: Long, app: AppInfo, reason: Launch): Boolean {
        checkpoint(turn)
        switching = true
        model.listen(false)
        if (device.switchApp(app) != Execution.Applied) {
            switching = false
            if (reason != Launch.MODEL) {
                manualPause = true
                show("Couldn’t open " + app.name, "Mic off · Retry Resume or use Apps", Phase.PAUSED)
            } else {
                model.listen(true)
                requestInstruction(LiveRecovery.REJECTED, "Couldn’t open " + app.name + ". Choose an app or try again.")
            }
            return false
        }
        // Returning to the same app keeps an accepted action pending verification.
        // A new destination must never inherit an action from the old window.
        val firstApp = currentApp == null
        currentApp = app
        choosingApp = false
        visibilityEpoch++
        windowMuted = false
        if (reason == Launch.RESUME) {
            show("Returning to " + app.name, "Resuming · Microphone off")
        } else {
            interrupted = null
            pendingEffect = null
            draft = null
            tapFeedback = emptyList()
            show("Opening " + app.name, "Switching apps · Microphone off")
        }
        val arrived = withTimeoutOrNull(20_000) {
            delay(300)
            while (currentScreen() == null) {
                checkpoint(turn)
                delay(200)
            }
            true
        }
        checkpoint(turn)
        switching = false
        if (arrived != true) {
            if (reason != Launch.RESUME) clearGoal()
            manualPause = true
            show(app.name + " didn’t appear", "Mic off · Retry Resume or use Apps", Phase.PAUSED)
            return false
        }
        if (reason == Launch.MODEL && !firstApp) verified = verified + "Opened ${app.name}"
        model.listen(true)
        return true
    }

    private fun resumeGoal() {
        pausedQuestion?.let {
            pausedQuestion = null
            show(it, "Live · Answer by voice", Phase.ASKING)
            return
        }
        if (goal.isEmpty()) {
            listenForNext()
        } else {
            runGoal()
        }
    }

    fun approve(visible: TaskState) {
        if (!closed && !windowMuted && !speechPending && localHold == null && state === visible &&
            state.phase == Phase.REVIEW && state.liveReview != LiveReview.SEND
        ) {
            if (approval?.complete(true) == true) onEvent(LiveEvent.REVIEW_BY_TOUCH)
        }
    }

    private fun begin(text: String, itemId: String? = null, replying: Boolean = false) {
        val writing = pendingEffect?.takeIf {
            val operation = it.step.operation as? LiveOperation.Semantic
            operation?.chat != null && operation.action is Action.Type
        }
        // An edit can arrive between commit and readback or while the model is still
        // choosing a control. Preserve the writer's identity, never an approval.
        val draftReply = writing != null || draft != null && pendingEffect == null
        if (draftReply) onEvent(LiveEvent.DRAFT_FOLLOW_UP)
        interrupted = if (goal.isNotBlank()) {
            Interrupted(goal, verified, question, speechItemId, pendingEffect, choosingApp, lastHandoffAt, followUp, draft, tapFeedback)
        } else null
        if ((replying || draftReply) && goal.isNotBlank()) {
            val context = followUp ?: LiveFollowUp(goal, emptyList())
            followUp = context.copy(replies = (context.replies + text).takeLast(6))
            // Keep the app and screen stage that actually asked the question. A
            // redirect can still select choose_app from the current screen.
        } else {
            // The current app is the context for every new request. Only an explicit model
            // decision from that screen or the manual picker can change a bound target.
            choosingApp = currentApp == null
            if (!choosingApp) onEvent(LiveEvent.APP_STAY)
            followUp = null
            question = null
            if (!draftReply) draft = null
            tapFeedback = emptyList()
            verified = emptyList()
        }
        lastHandoffAt = -1
        // Finish checking an already issued write, then interpret the new utterance
        // before opening any review. Do not replay the write or review the old text.
        pendingEffect = writing
        previous = goal.ifBlank { previous }
        goal = text
        speechItemId = itemId
        lastAnswer = null
        runGoal(itemId != null)
    }

    private fun runGoal(spoken: Boolean = false) {
        invalidate()
        val turn = generation
        show("Working on your request", goal.take(100))
        task = scope.launch {
            runSafely {
                delay(300) // An admitted gesture from the preceding turn may be settling.
                loop(turn, spoken)
            }
        }
    }

    /** Route a fresh request without reading the foreground app. No window or gesture is
     * available until a local launch has been confirmed on the selected display. */
    private suspend fun chooseApp(turn: Long): Boolean {
        val apps = device.apps
        if (apps.isEmpty()) {
            requestInstruction(LiveRecovery.BLOCKED, "No apps are available for Live.")
            return false
        }
        show("Choosing an app…", goal.take(100))
        val request = LiveAppRequest(goal, apps, currentApp, verified, previous, question, speechItemId,
            continuation = lastHandoffAt == verified.size, followUp = followUp)
        val choice = model.chooseApp(request)
        checkpoint(turn)
        when (choice) {
            is LiveAppChoice.Ask -> {
                onEvent(LiveEvent.QUESTION_APP)
                question = choice.question
                show(choice.question, "Live · Answer by voice", Phase.ASKING)
                speak(choice.question, turn)
                return false
            }
            LiveAppChoice.Current -> if (currentApp == null) {
                requestInstruction(LiveRecovery.BLOCKED, "Which app should I use?")
                return false
            }
            is LiveAppChoice.Open -> {
                val app = choice.app
                if (app !in apps) {
                    requestInstruction(LiveRecovery.BLOCKED, "That app isn’t available. Try another app or tap Apps.")
                    return false
                }
                if (app != currentApp) {
                    val name = app.name.key()
                    if (apps.count { it.name.key() == name } > 1) {
                        requestInstruction(LiveRecovery.BLOCKED, "More than one app has that name. Tap Apps to choose one.")
                        return false
                    }
                    if (verified.size >= MAX_STEPS) {
                        requestInstruction(LiveRecovery.STEP_LIMIT, "That request reached its step limit. What should I do next?")
                        return false
                    }
                    onEvent(LiveEvent.APP_OPEN)
                    show("Opening " + app.name, goal.take(100))
                    delay(pace.previewMs)
                    return openApp(turn, app, Launch.MODEL)
                }
            }
        }
        onEvent(LiveEvent.APP_STAY)
        choosingApp = false
        return true
    }

    private suspend fun loop(turn: Long, spoken: Boolean) {
        var stale = 0
        var waits = 0
        var allowSessionControls = spoken
        var next: Snapshot? = pendingEffect?.let { verifyEffect(turn, it) ?: return }
        while (true) {
            checkpoint(turn)
            if (choosingApp && !chooseApp(turn)) return
            val seen = next ?: snapshot(turn)
            next = null
            if (windowMuted) continue
            val observedEpoch = visibilityEpoch
            show("Looking at " + appLabel + "…", "Live · Listening · " + (verified.lastOrNull() ?: goal))
            val canChooseApp = lastHandoffAt != verified.size && verified.size < MAX_STEPS &&
                device.apps.any { it != currentApp }
            if (draft?.ready(seen.evidence) == false) return chatChanged()
            if (draft != null && seen.frame.editor != null) {
                onEvent(if (chatSendButton(seen.evidence, seen.frame.bounds) != null)
                    LiveEvent.SEND_LABEL_VERIFIED else LiveEvent.SEND_LABEL_UNAVAILABLE)
            }
            val decision = model.decide(
                LiveObservation(target, goal, seen.frame, seen.screen, verified, previous, question,
                    allowSessionControls, speechItemId, canChooseApp, followUp, draft != null,
                    previousProposal = draft?.takeIf { followUp != null }, tapFeedback = tapFeedback),
            )
            allowSessionControls = false
            checkpoint(turn)
            when (decision) {
                LiveDecision.Stop -> return suspendForStop(LiveVoiceEvent.MODEL_STOP)
                LiveDecision.Pause, LiveDecision.Resume -> {
                    val saved = interrupted
                    goal = saved?.goal.orEmpty()
                    speechItemId = saved?.speechItemId
                    verified = saved?.steps.orEmpty()
                    question = saved?.question
                    pendingEffect = saved?.effect
                    followUp = saved?.followUp
                    draft = saved?.draft
                    tapFeedback = saved?.tapFeedback.orEmpty()
                    choosingApp = saved?.choosingApp == true
                    lastHandoffAt = saved?.lastHandoffAt ?: -1
                    interrupted = null
                    if (decision == LiveDecision.Pause) {
                        show("Paused by voice", "Listening · Say resume or redirect", Phase.PAUSED)
                    } else resumeGoal()
                    return
                }
                is LiveDecision.Ask -> {
                    onEvent(LiveEvent.QUESTION_SCREEN)
                    question = decision.question
                    show(decision.question, "Live · Answer by voice", Phase.ASKING)
                    speak(decision.question, turn)
                    return
                }
                is LiveDecision.Handoff -> return requestInstruction(LiveRecovery.HANDOFF, "Please take over. " + decision.reason)
                LiveDecision.ChooseApp -> {
                    if (!canChooseApp) {
                        return requestInstruction(LiveRecovery.BLOCKED, "Which app should I use next?")
                    }
                    onEvent(LiveEvent.APP_CHANGE_REQUESTED)
                    choosingApp = true
                    lastHandoffAt = verified.size
                    stale = 0
                    waits = 0
                    continue
                }
                LiveDecision.OpenWebsite -> {
                    // Repeating a destination while the previous navigation is loading
                    // should check that navigation, not launch another tab. A different
                    // choice (including a question about the site) remains a redirect.
                    val accepted = interrupted?.effect
                    val site = accepted?.step?.operation as? LiveOperation.OpenWebsite
                    if (site != null && site.host == requestedWebsite(target, goal)?.host) {
                        interrupted = null
                        pendingEffect = accepted
                        next = verifyEffect(turn, accepted) ?: return
                        continue
                    }
                }
                LiveDecision.Wait -> {
                    show("Waiting for " + appLabel + "…")
                    // Poll locally between decisions. Do not keep sending the same
                    // unchanging loading screen to the provider on a tight loop.
                    val polls = minOf(10, 1 shl minOf(waits, 4))
                    var observed = seen
                    for (i in 0 until polls) {
                        delay(900)
                        observed = snapshot(turn)
                        if (!seen.matches(observed, null, null)) break
                    }
                    waits = if (seen.matches(observed, null, null)) waits + 1 else 0
                    if (waits >= 5) throw LiveFailure("The app did not respond while waiting for it to load.")
                    next = observed
                    continue
                }
                else -> Unit
            }
            val permit = if (decision is LiveDecision.Done) null else {
                if (verified.size >= MAX_STEPS) {
                    return requestInstruction(LiveRecovery.STEP_LIMIT, "That request reached its step limit. What should I do next?")
                }
                val instruction = if (decision is LiveDecision.Type) {
                    followUp?.let { (listOf(it.task) + it.replies).firstOrNull { line -> decision.text in line } }
                } else null
                when (val gate = liveGate(target, instruction ?: goal, seen.screen, seen.frame.bounds, decision, draft, seen.frame.editor)) {
                    is LiveGate.Block -> return requestInstruction(LiveRecovery.BLOCKED, gate.reason)
                    LiveGate.Stale -> {
                        if (++stale > 2) return requestInstruction(LiveRecovery.STALE, "I couldn’t locate the requested control.")
                        continue
                    }
                    is LiveGate.Permit -> gate
                }
            }
            val point = (decision as? LiveDecision.TapAt)?.point?.takeIf { permit?.operation is LiveOperation.Gesture }
            if (point != null) {
                if (tapFeedback.any { it.point == point }) {
                    onEvent(LiveEvent.TAP_REPEAT_BLOCKED)
                    if (++stale > 1) {
                        return requestInstruction(LiveRecovery.REPEATED, "That point didn’t work. I won’t tap it again.")
                    }
                    continue
                }
                if (tapFeedback.size >= MAX_POINT_MISSES) {
                    return requestInstruction(LiveRecovery.UNVERIFIED, "I couldn’t verify those taps. Please check the screen.")
                }
            }
            val semantic = permit?.operation as? LiveOperation.Semantic
            val tap = semantic?.action as? Action.Tap
            val sending = semantic?.chat != null && tap != null
            if ((tap?.target?.tab == true || permit?.operation is LiveOperation.OpenWebsite) && permit.title in verified) {
                if (++stale > 1) return requestInstruction(LiveRecovery.REPEATED, "That would repeat a completed step. What should I do next?")
                continue
            }
            if (permit != null) {
                if (permit.review != null) {
                    if (observedEpoch != visibilityEpoch || windowMuted) continue
                    val waiting = CompletableDeferred<Boolean>()
                    approval = waiting
                    val mode = when {
                        sending -> LiveReview.SEND
                        permit.voiceReview -> LiveReview.NAVIGATION
                        else -> LiveReview.TOUCH
                    }
                    val detail = when (mode) {
                        LiveReview.SEND -> sendPrompt
                        LiveReview.NAVIGATION -> "Say yes or no, or tap Allow"
                        LiveReview.TOUCH -> "Tap Allow to approve this step"
                    }
                    onEvent(when (mode) {
                        LiveReview.SEND -> LiveEvent.REVIEW_SEND
                        LiveReview.NAVIGATION -> LiveEvent.REVIEW_NAVIGATION
                        LiveReview.TOUCH -> LiveEvent.REVIEW_TOUCH
                    })
                    show(permit.title, detail, Phase.REVIEW, permit.review, permit.operation, mode)
                    if (sending) {
                        val language = followUp?.task ?: goal
                        val prompt = if (language.any { it in '\u4e00'..'\u9fff' }) {
                            "请核对收件人和草稿。你可以修改内容、确认或取消。"
                        } else "Check the recipient and draft. You can change the wording, confirm or decline."
                        reviewPrompt = scope.launch { runSafely { speak(prompt, turn) } }
                    }
                    val approved = withTimeoutOrNull(60_000) { waiting.await() }
                    approval = null
                    cancelReviewAudio()
                    speech = SpeechPhase.IDLE
                    beforeSpeech = null
                    if (approved == null) {
                        return requestInstruction(LiveRecovery.REVIEW_EXPIRED, "The approval expired. I didn’t perform that step.")
                    }
                    if (!approved) continue
                }
                show(permit.title, "Live · Listening · Step " + (verified.size + 1), operation = permit.operation)
                delay(pace.previewMs)
            }
            val fresh = if (permit == null) snapshot(turn) else beforeDispatch(turn, seen, permit.operation, point)
            if (fresh == null) continue
            if (semantic?.chat?.permits(fresh.evidence, semantic.action) == false) return chatChanged()
            val requiredTab = tap?.target?.takeIf { it.tab }?.labels?.firstOrNull()
            val stableTab = if (decision is LiveDecision.Done && verified.isNotEmpty()) {
                seen.screen.elements.singleOrNull { it.tab && it.selected }?.labels?.firstOrNull()
            } else requiredTab
            if ((permit?.review != null && observedEpoch != visibilityEpoch) ||
                !seen.matches(fresh, permit?.operation, stableTab)
            ) {
                if (sending) return chatChanged()
                // Discard the decision, not the goal. A moving app is responsive.
                // Require it to settle locally before spending another model turn.
                next = if (++stale >= 3) awaitStable(turn, fresh) else fresh
                continue
            }
            if (decision is LiveDecision.Done) {
                finishInstruction(if (draft != null) "Draft ready · Not sent" else decision.answer, turn)
                return
            }
            val step = requireNotNull(permit)
            checkpoint(turn)
            val pending = PendingEffect(fresh, step, requiredTab, point)
            // Mark the operation before Android accepts it. Even if speech arrives
            // before the completion callback, recovery may only verify its effect.
            pendingEffect = pending
            dispatching = true
            val result = try {
                device.execute(fresh.screen, fresh.frame, step.operation)
            } finally {
                dispatching = false
            }
            checkpoint(turn)
            when (result) {
                Execution.Stale -> {
                    pendingEffect = null
                    if (sending) return chatChanged()
                    if (++stale >= 3) next = awaitStable(turn, snapshot(turn))
                    continue
                }
                is Execution.Failed -> return requestInstruction(LiveRecovery.REJECTED, result.reason)
                Execution.Applied -> if (sending) onEvent(LiveEvent.SEND_DISPATCHED)
            }
            next = verifyEffect(turn, pending) ?: return
            stale = 0
            waits = 0
        }
    }

    private fun chatChanged() {
        onEvent(LiveEvent.CHAT_CHANGED)
        requestInstruction(LiveRecovery.STALE, "The chat, draft or Send button changed. Nothing was sent.")
    }

    private suspend fun finishInstruction(answer: String, turn: Long) {
        val completed = goal
        clearGoal()
        previous = completed
        lastAnswer = answer
        show(answer, "Done · Listening for changes")
        speak(answer, turn)
        listenForNext()
    }

    private suspend fun verifyEffect(turn: Long, pending: PendingEffect): Snapshot? {
        val (before, step, requiredTab) = pending
        show("Checking the result…", "Live · Listening · " + step.title)
        delay(pace.settleMs)
        // Only count usable observations. A covered window can outlast the entire
        // schedule. Do not submit another input or provider request while waiting.
        val website = step.operation is LiveOperation.OpenWebsite
        val operation = step.operation as? LiveOperation.Semantic
        val chat = operation?.chat
        val sending = chat != null && operation.action is Action.Tap
        val checks = if (website) WEBSITE_CHECKS else STEP_CHECKS
        for ((attempt, waitMs) in checks.withIndex()) {
            delay(waitMs)
            val after = snapshot(turn)
            // Android can report a keyboard before the field's input connection
            // is ready. Let the same visible app settle before asking for a step.
            if (attempt < 2 && !before.screen.keyboardVisible && after.screen.keyboardVisible &&
                after.frame.editor == null && after.screen.elements.none { it.editable }
            ) continue
            if (chat != null) {
                if (sending) {
                    if (!chat.cleared(after.evidence)) continue
                    pendingEffect = null
                    verified = verified + "Sent message"
                    onEvent(LiveEvent.SEND_VERIFIED)
                    finishInstruction(if ((followUp?.task ?: goal).any { it in '\u4e00'..'\u9fff' }) {
                        "已提交发送。"
                    } else "Message submitted", turn)
                    return null
                }
                if (!chat.ready(after.evidence)) continue
                // The editor readback can arrive before its adjacent label is drawn.
                if (attempt < 2 && after.frame.editor != null &&
                    chatSendButton(after.evidence, after.frame.bounds) == null
                ) continue
                if (operation.action is Action.Type && !operation.action.target.value.isNullOrEmpty()) {
                    onEvent(LiveEvent.DRAFT_REVISED)
                }
                draft = chat
                onEvent(LiveEvent.DRAFT_VERIFIED)
            }
            if ((chat != null || after.hasEffect(before, step.operation)) &&
                (requiredTab == null || after.screen.selected(requiredTab))
            ) {
                tapFeedback = emptyList()
                verified = verified + step.title
                pendingEffect = null
                return after
            }
        }
        if (pending.point != null) {
            // A visually unchanged app can still be fully responsive. Return a new observation
            // and the original request to the model without concluding that the tap succeeded.
            pendingEffect = null
            tapFeedback = tapFeedback + TapFeedback(pending.point, TapOutcome.NO_VISIBLE_CHANGE)
            onEvent(LiveEvent.TAP_NO_VISIBLE_CHANGE)
            return snapshot(turn)
        }
        if (sending) {
            onEvent(LiveEvent.SEND_UNVERIFIED)
            requestInstruction(LiveRecovery.UNVERIFIED, "Please check this chat. I couldn’t verify the send and won’t repeat it.")
            return null
        }
        requestInstruction(LiveRecovery.UNVERIFIED, if (website) "I couldn’t confirm the website loaded. What should I do next?"
            else "I couldn’t verify that step. I won’t repeat it. What should I do next?")
        return null
    }

    private suspend fun speak(message: String, turn: Long) {
        speaking = true
        try {
            model.speak(message)
            checkpoint(turn)
        } finally {
            if (generation == turn) speaking = false
        }
    }

    private suspend fun awaitStable(turn: Long, initial: Snapshot): Snapshot {
        show("Waiting for " + appLabel + " to settle", "Live · Actions suspended")
        var previous = initial
        while (true) {
            delay(850)
            val next = snapshot(turn)
            if (previous.matches(next, null, null)) return next
            previous = next
        }
    }

    /** Never poll by sending the action. Once it is accepted, verification stays in the
     * original turn and waits for a usable view of the result, even through an overlay. */
    private suspend fun beforeDispatch(
        turn: Long, seen: Snapshot, operation: LiveOperation, point: ImagePoint?,
    ): Snapshot? {
        var fresh = snapshot(turn)
        var coveredPolls = 0
        while (fresh.screen.windowId == seen.screen.windowId && fresh.screen.controls() == seen.screen.controls()) {
            val hold = device.holdFor(fresh.screen, operation) ?: break
            awaitingFocus = hold == LiveHold.FOCUS
            val hint = if (awaitingFocus) "Touch " + appLabel + " to restore focus"
                else "Waiting for the control to be visible"
            if (state.message != hint) show(hint, "Live · Actions suspended", operation = operation)
            do {
                // Allow time for a transient overlay to move. A blocked image tap must
                // never be left armed indefinitely while the phone is otherwise usable.
                if (point != null && hold == LiveHold.COVERED && coveredPolls++ >= 5) {
                    tapFeedback = tapFeedback + TapFeedback(point, TapOutcome.COVERED)
                    onEvent(LiveEvent.TAP_COVERED)
                    return null
                }
                delay(250)
                val current = awaitScreen(turn)
                if (current.windowId != fresh.screen.windowId || current.controls() != fresh.screen.controls() ||
                    current.keyboardVisible != fresh.screen.keyboardVisible
                ) break
            } while (device.holdFor(current, operation) == hold)
            fresh = snapshot(turn)
        }
        awaitingFocus = false
        return fresh
    }

    private fun currentScreen(): Screen? {
        if (!canOperate()) throw LiveFailure("The phone is locked or unavailable.")
        val screen = device.observe()
        if (screen == null) {
            if (device.windowInterrupted) return null
            throw LiveFailure("The selected app is no longer visible.")
        }
        liveScreenBlock(target, screen)?.let { throw LiveFailure(it) }
        return screen
    }

    private suspend fun awaitScreen(turn: Long): Screen {
        while (true) {
            checkpoint(turn)
            val screen = currentScreen()
            if (screen != null && !windowMuted) return screen
            if (!windowMuted && state.message != "Waiting for " + appLabel) {
                show("Waiting for " + appLabel, "Live · Actions suspended")
            }
            delay(200)
        }
    }

    private suspend fun snapshot(turn: Long): Snapshot {
        var failures = 0
        while (failures < 20) {
            val before = awaitScreen(turn)
            if (before.keyboardVisible && device.requiresHiddenKeyboard) {
                if (state.message != "Hide the keyboard to continue") {
                    show("Hide the keyboard to continue", "Live · Actions suspended")
                }
                delay(250)
                continue
            }
            val frame = device.capture(before)
            checkpoint(turn)
            if (frame != null) {
                val after = awaitScreen(turn)
                if (before.windowId == after.windowId && before.keyboardVisible == after.keyboardVisible &&
                    before.controls() == after.controls() && (frame.editor == null || frame.editor.source == after)
                ) {
                    return Snapshot(after, frame)
                }
                // A changed view is a sign of activity, not failed screen access.
                failures = 0
                delay(200)
                continue
            } else if (device.windowInterrupted) {
                failures = 0
                delay(200)
                continue
            }
            if (++failures == 3) show("Waiting for " + appLabel + " to respond", "Live · Retrying screen access")
            delay(minOf(1_200L, failures * 250L))
        }
        throw LiveFailure(device.captureIssue ?: "I couldn’t read a stable image of this app. Please try again.")
    }

    private suspend fun checkpoint(turn: Long) {
        localHold?.join()
        currentCoroutineContext().ensureActive()
        if (closed || turn != generation || manualPause) throw CancellationException("Turn superseded")
        if (!canOperate()) throw LiveFailure("The phone is locked or unavailable.")
    }

    private suspend fun runSafely(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: LiveFailure) {
            currentCoroutineContext().ensureActive()
            if (error.turnOnly && connected) {
                speech = SpeechPhase.IDLE
                beforeSpeech = null
                requestInstruction(LiveRecovery.PROVIDER_TURN, error.detail)
            } else end(Phase.FAILED, error.detail)
        } catch (_: SecurityException) {
            end(Phase.FAILED, "Android denied microphone or window access.")
        } catch (_: Exception) {
            end(Phase.FAILED, "The Live connection or app control failed.")
        }
    }

    fun stop(reason: String = "Live stopped") = end(Phase.STOPPED, reason)

    private fun end(phase: Phase, reason: String) {
        if (closed) return
        closed = true
        clearGoal()
        beforeSpeech = null
        invalidate()
        startup?.cancel()
        model.close()
        state = TaskState(phase, reason, verified)
        publish(state)
        onEnd()
    }

    private companion object {
        const val MAX_POINT_MISSES = 3
        val STEP_CHECKS = longArrayOf(0, 350, 350, 500, 800, 1000, 1500, 1500)
        val WEBSITE_CHECKS = STEP_CHECKS + longArrayOf(2000, 3000, 4000, 5000)
        const val TAIL = """(?:吧|一下吧)?[\s,，.!。！?？]*"""
        val END_SESSION = Regex("""(?i)(?:(?:please\s+)?(?:end|stop|close|quit)\s+(?:the\s+)?(?:live(?:\s+session)?|session)|(?:请|马上|立即)?(?:结束|关闭|退出|停止)(?:实时控制|实时会话|实时模式|本次会话|整个会话|live))""" + TAIL)
        val STOP = Regex("""(?i)(?:please\s+)?(?:stop(?: now| it| that| live| the task| doing that)?|cancel(?: it| the task)?|end (?:the )?session|(?:请|马上|立即)?停止(?:操作|任务|执行|控制)?|停下(?:来)?|停|取消(?:任务|操作)?|结束(?:任务|控制|会话)?|别动了|不要继续了)""" + TAIL)
        val PAUSE = Regex("""(?i)(?:please\s+)?(?:pause(?: it| now)?|wait|hold on|wait a (?:moment|second)|(?:请|先)?暂停(?:一下|操作|任务)?|等一下|稍等(?:一下)?|(?:先)?停一下|等一等|等会儿?)""" + TAIL)
        val RESUME = Regex("""(?i)(?:please\s+)?(?:resume|go on|continue|继续(?:操作|执行|任务)?|恢复(?:执行)?)""" + TAIL)
    }
}

private fun Screen.selected(name: String): Boolean = elements.any { element ->
    element.selected && element.labels.any { it.equals(name, ignoreCase = true) }
}

private fun Screen.namedTab(name: String) = elements.singleOrNull { element ->
    element.tab && element.enabled && !element.editable && (element.clickable || element.selected) &&
        element.labels.any { it.equals(name, ignoreCase = true) }
}

private fun Screen.controls() = elements.filter { it.clickable || it.editable || it.scrollable || it.selected }

private class Snapshot(val screen: Screen, val frame: LiveFrame) {
    val evidence get() = frame.editor?.verificationScreen ?: screen

    fun matches(other: Snapshot, operation: LiveOperation?, requestedTab: String?): Boolean {
        if (frame.bounds != other.frame.bounds || screen.windowId != other.screen.windowId ||
            screen.packageName != other.screen.packageName || screen.keyboardVisible != other.screen.keyboardVisible ||
            frame.obscured != other.frame.obscured
        ) return false
        // A live clock, score or feed can change between frames. For a model-selected
        // Android tab, require the exact same tab strip, selected page and
        // fields. The driver also reacquires the node at dispatch. Coordinates,
        // generic buttons, typing and back never receive this exception.
        val tab = requestedTab?.let { screen.namedTab(it) }
        if (tab != null && tab == other.screen.namedTab(requestedTab) &&
            ((operation == null && tab.selected) || (operation as? LiveOperation.Semantic)?.action == Action.Tap(tab))
        ) {
            val navigation = screen.elements.filter { it.tab || it.editable || it.password || it.selected }
            if (navigation.any { it.tab && it.selected } &&
                navigation == other.screen.elements.filter { it.tab || it.editable || it.password || it.selected }
            ) return true
        }
        if (screen.controls() != other.screen.controls()) return false
        if (operation is LiveOperation.Gesture || (operation as? LiveOperation.Semantic)?.point != null) {
            return screen == other.screen && frame.jpeg.contentEquals(other.frame.jpeg)
        }
        // Minor changes such as a clock ticking do not invalidate an unchanged semantic control.
        return !visualChange(other, 12)
    }

    fun hasEffect(before: Snapshot, operation: LiveOperation): Boolean {
        if (operation is LiveOperation.OpenWebsite) return operation.matches(screen)
        val action = (operation as? LiveOperation.Semantic)?.action
        if (action is Action.Type) {
            return screen.elements.any { it.editable && it.value == action.value &&
                (it.id == action.target.id || it.focused) }
        }
        if (action is Action.Tap && action.target.editable) {
            if (action.target.focused) return false
            // Chrome reconstructs the toolbar when entering edit mode. Only the
            // verified native field may follow that move, never a page edit control.
            val id = if (before.screen.browserAddressId == action.target.id) {
                screen.browserAddressId ?: return false
            } else action.target.id
            return screen.elements.any { it.id == id && it.editable && it.focused }
        }
        return screen.windowId != before.screen.windowId || screen.controls() != before.screen.controls() ||
            screen.keyboardVisible != before.screen.keyboardVisible || visualChange(before, 4)
    }

    private fun visualChange(other: Snapshot, threshold: Int): Boolean {
        val a = frame.signature
        val b = other.frame.signature
        if (a.size != b.size || a.isEmpty()) return true
        var differing = 0
        for (index in a.indices) {
            if (abs((a[index].toInt() and 255) - (b[index].toInt() and 255)) >= 16 && ++differing >= threshold) return true
        }
        return false
    }
}
