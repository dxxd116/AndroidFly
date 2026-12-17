package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Execution
import dev.androidfly.engine.MAX_STEPS
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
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
    private val target: AppInfo,
    private val device: LiveDevice,
    private val model: LiveModel,
    private val pace: Pace,
    private val canOperate: () -> Boolean,
    private val publish: (TaskState) -> Unit,
    private val onEnd: () -> Unit,
    private val voiceEvent: (LiveVoiceEvent) -> Unit = {},
) {
    private var state = TaskState()
    private var generation = 0L
    private var closed = false
    private var connected = false
    private var manualPause = false
    private var windowMuted = false
    private enum class SpeechPhase { IDLE, RECORDING, TRANSCRIBING }
    private var speech = SpeechPhase.IDLE
    private val speechPending get() = speech != SpeechPhase.IDLE
    private var localHold: Job? = null
    private var beforeSpeech: TaskState? = null
    private var pendingEffect: PendingEffect? = null
    private data class PendingEffect(
        val before: Snapshot, val step: LiveGate.Permit, val requiredTab: String?,
    )
    private var speaking = false
    private var task: Job? = null
    private var startup: Job? = null
    private var idle: Job? = null
    private var approval: CompletableDeferred<Boolean>? = null
    private var visibilityEpoch = 0L
    private var goal = ""
    private var speechItemId: String? = null
    private var previous: String? = null
    private var question: String? = null
    private var verified = listOf<String>()
    private data class Interrupted(
        val goal: String, val steps: List<String>, val question: String?, val speechItemId: String?,
    )
    private var interrupted: Interrupted? = null
    private var total = 0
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
                awaitScreen(generation)
                connected = true
                model.listen(true)
                if (initialInstruction.isBlank()) listenForNext() else begin(initialInstruction.trim())
            }
        }
    }

    private fun show(message: String, detail: String = "Listening · " + target.name,
                     phase: Phase = Phase.RUNNING, review: String? = null) {
        state = TaskState(phase, message, verified, review = review, liveDetail = detail)
        if ((!windowMuted && localHold == null) || manualPause) publish(state)
    }

    private fun listenForNext() {
        show(lastAnswer ?: "Listening…", if (lastAnswer == null) "Live · " + target.name else "Done · Listening for changes")
        idleLimit(if (lastAnswer == null) 60_000 else 25_000)
    }

    private fun idleLimit(millis: Long) {
        idle?.cancel()
        idle = scope.launch {
            // Only count time in which the user can actually interact with Live.
            var left = millis
            while (left > 0) {
                val epoch = visibilityEpoch
                val tick = minOf(left, 500L)
                delay(tick)
                if (!windowMuted && visibilityEpoch == epoch) left -= tick
            }
            val result = lastAnswer
            if (result != null) end(Phase.DONE, result) else stop("Live ended after inactivity")
        }
    }

    private fun invalidate() {
        generation++
        localHold?.cancel()
        localHold = null
        idle?.cancel()
        idle = null
        approval?.cancel()
        approval = null
        model.interrupt()
        task?.cancel()
        task = null
        speaking = false
        awaitingFocus = false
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
        if (!connected || manualPause || windowMuted) return
        when (signal) {
            SpeechSignal.Started -> {
                voiceEvent(LiveVoiceEvent.SPEECH_STARTED)
                if (!speechPending) beforeSpeech = state
                invalidate()
                speech = SpeechPhase.RECORDING
                show("Listening…", "Actions suspended · " + target.name)
                idleLimit(40_000)
            }
            is SpeechSignal.Committed -> {
                if (speech != SpeechPhase.RECORDING) return
                invalidate()
                speech = SpeechPhase.TRANSCRIBING
                val turn = generation
                show("Understanding…", "Actions suspended · " + target.name)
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
                                        publish(prior)
                                        idleLimit(60_000)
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
                                idleLimit(60_000)
                            }
                            PAUSE.matches(text) -> {
                                show("Paused by voice", "Listening · Say resume or redirect", Phase.PAUSED)
                                idleLimit(60_000)
                            }
                            RESUME.matches(text) -> resumeGoal()
                            else -> begin(text, signal.itemId)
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
        speechItemId = null
        previous = null
        question = null
        interrupted = null
        pendingEffect = null
        lastAnswer = null
    }

    /** Suspend capture during a persistent obstruction without cancelling a dispatched step.
     * The Android monitor only calls this after checking the target and device lock state.
     */
    fun windowObscured(obscured: Boolean) {
        if (closed || !connected || windowMuted == obscured) return
        windowMuted = obscured
        if (manualPause) return
        model.listen(!obscured)
        if (obscured) {
            visibilityEpoch++
            // An approval is scoped to a screen the user can still see.
            if (approval?.complete(false) == true) show("Checking " + target.name + " again")
            // Muting discards a partially recorded turn. A committed item already
            // belongs to the provider and can finish while screen access waits.
            if (speech == SpeechPhase.RECORDING) {
                invalidate()
                speech = SpeechPhase.IDLE
                beforeSpeech = null
                show("Please repeat your instruction", "Live · Listening", Phase.ASKING)
                idleLimit(60_000)
            }
            publish(TaskState(Phase.RUNNING, "Waiting for " + target.name, verified,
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
        manualPause = true
        speech = SpeechPhase.IDLE
        beforeSpeech = null
        invalidate()
        try {
            model.listen(false)
        } catch (_: Exception) {
            return stop("Live connection ended")
        }
        show("Microphone and screen sharing paused", "Live · Tap resume", Phase.PAUSED)
        idleLimit(60_000)
    }

    fun resume() {
        if (closed || !connected || state.phase != Phase.PAUSED) return
        if (manualPause) {
            try {
                if (windowMuted || currentScreen() == null) {
                    show("Return to " + target.name, "Live · Tap resume", Phase.PAUSED)
                    return
                }
                model.listen(true)
            } catch (_: Exception) {
                return stop("Return to the selected app and start Live again")
            }
        }
        manualPause = false
        resumeGoal()
    }

    private fun resumeGoal() {
        if (goal.isEmpty()) {
            listenForNext()
        } else {
            runGoal()
        }
    }

    fun approve(visible: TaskState) {
        if (!closed && !windowMuted && localHold == null && state === visible && state.phase == Phase.REVIEW) {
            approval?.complete(true)
        }
    }

    private fun begin(text: String, itemId: String? = null) {
        interrupted = if (goal.isNotBlank()) Interrupted(goal, verified, question, speechItemId) else null
        pendingEffect = null
        previous = goal.ifBlank { previous }
        goal = text
        speechItemId = itemId
        lastAnswer = null
        if (question == null) verified = emptyList()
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

    private suspend fun loop(turn: Long, spoken: Boolean) {
        var stale = 0
        var waits = 0
        var allowSessionControls = spoken
        var next: Snapshot? = pendingEffect?.let { verifyEffect(turn, it) }
        while (true) {
            checkpoint(turn)
            val seen = next ?: snapshot(turn)
            next = null
            if (windowMuted) continue
            val observedEpoch = visibilityEpoch
            show("Looking at " + target.name + "…", "Live · Listening · " + (verified.lastOrNull() ?: goal))
            val decision = model.decide(LiveObservation(target, goal, seen.frame, seen.screen, verified,
                previous, question, allowSessionControls, speechItemId))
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
                    interrupted = null
                    if (decision == LiveDecision.Pause) {
                        show("Paused by voice", "Listening · Say resume or redirect", Phase.PAUSED)
                        idleLimit(60_000)
                    } else resumeGoal()
                    return
                }
                is LiveDecision.Ask -> {
                    question = decision.question
                    show(decision.question, "Live · Answer by voice", Phase.ASKING)
                    speak(decision.question, turn)
                    idleLimit(60_000)
                    return
                }
                is LiveDecision.Handoff -> throw LiveFailure("Please take over. " + decision.reason)
                LiveDecision.Wait -> {
                    show("Waiting for " + target.name + "…")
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
                if (verified.size >= MAX_STEPS || total >= MAX_STEPS * 2) {
                    throw LiveFailure("Live reached its step limit.")
                }
                when (val gate = liveGate(target, goal, seen.screen, seen.frame.bounds, decision)) {
                    is LiveGate.Block -> throw LiveFailure(gate.reason)
                    LiveGate.Stale -> {
                        if (++stale > 2) throw LiveFailure("I couldn’t locate the requested control.")
                        continue
                    }
                    is LiveGate.Permit -> gate
                }
            }
            val tap = (permit?.operation as? LiveOperation.Semantic)?.action as? Action.Tap
            if (tap?.target?.tab == true && permit.title in verified) {
                if (++stale > 1) throw LiveFailure("That would repeat a completed step. Please take over.")
                continue
            }
            if (permit != null) {
                if (permit.review != null) {
                    if (observedEpoch != visibilityEpoch || windowMuted) continue
                    val waiting = CompletableDeferred<Boolean>()
                    approval = waiting
                    show(permit.title, "Live · Listening", Phase.REVIEW, permit.review)
                    val approved = withTimeoutOrNull(60_000) { waiting.await() }
                    approval = null
                    if (approved == null) {
                        throw LiveFailure("The step was not approved in time.")
                    }
                    if (!approved) continue
                }
                show(permit.title, "Live · Listening · Step " + (verified.size + 1))
                delay(pace.previewMs)
            }
            val fresh = if (permit == null) snapshot(turn) else beforeDispatch(turn, seen, permit.operation)
            val requiredTab = tap?.target?.takeIf { it.tab }?.labels?.firstOrNull()
            val stableTab = if (decision is LiveDecision.Done && verified.isNotEmpty()) {
                seen.screen.elements.singleOrNull { it.tab && it.selected }?.labels?.firstOrNull()
            } else requiredTab
            if ((permit?.review != null && observedEpoch != visibilityEpoch) ||
                !seen.matches(fresh, permit?.operation, stableTab)
            ) {
                // Discard the decision, not the goal. A moving app is responsive.
                // Require it to settle locally before spending another model turn.
                next = if (++stale >= 3) awaitStable(turn, fresh) else fresh
                continue
            }
            if (decision is LiveDecision.Done) {
                interrupted = null
                lastAnswer = decision.answer
                previous = goal
                goal = ""
                speechItemId = null
                question = null
                show(decision.answer, "Done · Listening for changes")
                speak(decision.answer, turn)
                listenForNext()
                return
            }
            val step = requireNotNull(permit)
            checkpoint(turn)
            val pending = PendingEffect(fresh, step, requiredTab)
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
                    if (++stale >= 3) next = awaitStable(turn, snapshot(turn))
                    continue
                }
                is Execution.Failed -> throw LiveFailure(result.reason)
                Execution.Applied -> total++
            }
            next = verifyEffect(turn, pending)
            stale = 0
            waits = 0
        }
    }

    private suspend fun verifyEffect(turn: Long, pending: PendingEffect): Snapshot {
        val (before, step, requiredTab) = pending
        show("Checking the result…", "Live · Listening · " + step.title)
        delay(pace.settleMs)
        var after = snapshot(turn)
        var checks = 0
        while ((!after.hasEffect(before, step.operation) ||
                (requiredTab != null && !after.screen.selected(requiredTab))) && ++checks < 4) {
            delay(350)
            after = snapshot(turn)
        }
        if (!after.hasEffect(before, step.operation)) {
            throw LiveFailure("I couldn’t verify the last action. I stopped without repeating it.")
        }
        if (requiredTab != null && !after.screen.selected(requiredTab)) {
            throw LiveFailure("I couldn’t verify that the requested tab was selected.")
        }
        verified = verified + step.title
        pendingEffect = null
        return after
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
        show("Waiting for " + target.name + " to settle", "Live · Actions suspended")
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
    private suspend fun beforeDispatch(turn: Long, seen: Snapshot, operation: LiveOperation): Snapshot {
        var fresh = snapshot(turn)
        while (fresh.screen.windowId == seen.screen.windowId && fresh.screen.controls() == seen.screen.controls()) {
            val hold = device.holdFor(fresh.screen, operation) ?: break
            awaitingFocus = hold == LiveHold.FOCUS
            val hint = if (awaitingFocus) "Touch " + target.name + " to restore focus"
                else "Waiting for the control to be visible"
            if (state.message != hint) show(hint, "Live · Actions suspended")
            do {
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
            if (!windowMuted && state.message != "Waiting for " + target.name) {
                show("Waiting for " + target.name, "Live · Actions suspended")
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
                    before.controls() == after.controls()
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
            if (++failures == 3) show("Waiting for " + target.name + " to respond", "Live · Retrying screen access")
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
            end(Phase.FAILED, error.detail)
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
        if (operation is LiveOperation.Gesture) {
            return screen == other.screen && frame.jpeg.contentEquals(other.frame.jpeg)
        }
        // Minor changes such as a clock ticking do not invalidate an unchanged semantic control.
        return !visualChange(other, 12)
    }

    fun hasEffect(before: Snapshot, operation: LiveOperation): Boolean {
        val action = (operation as? LiveOperation.Semantic)?.action
        if (action is Action.Type) {
            return screen.elements.any { it.editable && it.value == action.value &&
                (it.id == action.target.id || it.focused) }
        }
        if (action is Action.Tap && action.target.editable) {
            return screen.elements.any { it.id == action.target.id && it.focused } && !action.target.focused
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
