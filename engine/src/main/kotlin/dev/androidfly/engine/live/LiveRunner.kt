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
) {
    private var state = TaskState()
    private var generation = 0L
    private var closed = false
    private var connected = false
    private var manualPause = false
    private var speechPending = false
    private var speaking = false
    private var task: Job? = null
    private var startup: Job? = null
    private var expiry: Job? = null
    private var idle: Job? = null
    private var approval: CompletableDeferred<Unit>? = null
    private var goal = ""
    private var previous: String? = null
    private var question: String? = null
    private var verified = listOf<String>()
    private data class Interrupted(val goal: String, val steps: List<String>, val question: String?)
    private var interrupted: Interrupted? = null
    private var total = 0
    private var lastAnswer: String? = null
    var dispatching = false
        private set

    fun start(initialInstruction: String) {
        check(startup == null && !closed)
        show("Connecting to Live…", "Microphone off")
        expiry = scope.launch {
            delay(5 * 60_000L)
            stop("Live ended after five minutes")
        }
        startup = scope.launch {
            runSafely {
                if (withTimeoutOrNull(50_000L) { model.connect(::receive) } == null) {
                    throw LiveFailure("The Live connection timed out.")
                }
                if (closed) return@runSafely
                currentScreen()
                connected = true
                model.listen(true)
                if (initialInstruction.isBlank()) listenForNext() else begin(initialInstruction.trim())
            }
        }
    }

    private fun show(message: String, detail: String = "Listening · " + target.name,
                     phase: Phase = Phase.RUNNING, review: String? = null) {
        state = TaskState(phase, message, verified, review = review, liveDetail = detail)
        publish(state)
    }

    private fun listenForNext() {
        show(lastAnswer ?: "Listening…", if (lastAnswer == null) "Live · " + target.name else "Done · Listening for changes")
        idleLimit(if (lastAnswer == null) 60_000 else 25_000)
    }

    private fun idleLimit(millis: Long) {
        idle?.cancel()
        idle = scope.launch {
            delay(millis)
            val result = lastAnswer
            if (result != null) end(Phase.DONE, result) else stop("Live ended after inactivity")
        }
    }

    private fun invalidate() {
        generation++
        idle?.cancel()
        idle = null
        approval?.cancel()
        approval = null
        model.interrupt()
        task?.cancel()
        task = null
        speaking = false
    }

    /** Local energy detection may precede the network VAD event. It can only suspend work. */
    fun localSpeechStarted() {
        if (closed || !connected || manualPause || speechPending || speaking ||
            state.phase !in setOf(Phase.RUNNING, Phase.REVIEW) || task?.isActive != true
        ) return
        invalidate()
        show("Listening for changes…", "Paused · Say resume or redirect", Phase.PAUSED)
        idleLimit(45_000)
    }

    private fun receive(signal: SpeechSignal) {
        if (closed) return
        if (signal is SpeechSignal.Failed) {
            end(Phase.FAILED, signal.message)
            return
        }
        if (!connected || manualPause) return
        when (signal) {
            SpeechSignal.Started -> {
                invalidate()
                speechPending = true
                lastAnswer = null
                show("Listening…", "Actions suspended · " + target.name)
                idleLimit(40_000)
            }
            is SpeechSignal.Committed -> {
                if (!speechPending) return
                invalidate()
                val turn = generation
                show("Understanding…", "Actions suspended · " + target.name)
                task = scope.launch {
                    runSafely {
                        val text = model.transcribe(signal.itemId).trim()
                        checkpoint(turn)
                        speechPending = false
                        when {
                            text.isEmpty() -> {
                                show("I didn’t catch that. Please repeat.", "Paused · Listening", Phase.PAUSED)
                                idleLimit(45_000)
                            }
                            STOP.matches(text) -> stop("Stopped by voice")
                            PAUSE.matches(text) -> {
                                show("Paused by voice", "Listening · Say resume or redirect", Phase.PAUSED)
                                idleLimit(60_000)
                            }
                            RESUME.matches(text) -> resumeGoal()
                            else -> begin(text)
                        }
                    }
                }
            }
            is SpeechSignal.Failed -> Unit
        }
    }

    fun pause() {
        if (closed || manualPause) return
        if (!connected) return stop("Live setup cancelled")
        manualPause = true
        speechPending = false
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
                currentScreen()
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
        if (!closed && state === visible && state.phase == Phase.REVIEW) approval?.complete(Unit)
    }

    private fun begin(text: String) {
        interrupted = if (goal.isNotBlank()) Interrupted(goal, verified, question) else null
        previous = goal.ifBlank { previous }
        goal = text
        lastAnswer = null
        if (question == null) verified = emptyList()
        runGoal()
    }

    private fun runGoal() {
        invalidate()
        val turn = generation
        show("Working on your request", goal.take(100))
        task = scope.launch {
            runSafely {
                delay(300) // An admitted gesture from the preceding turn may be settling.
                loop(turn)
            }
        }
    }

    private suspend fun loop(turn: Long) {
        var stale = 0
        var waits = 0
        var next: Snapshot? = null
        while (true) {
            checkpoint(turn)
            val seen = next ?: snapshot(turn)
            next = null
            show("Looking at " + target.name + "…", "Live · Listening · " + (verified.lastOrNull() ?: goal))
            val decision = model.decide(LiveObservation(target, goal, seen.frame, seen.screen, verified,
                previous, question))
            checkpoint(turn)
            when (decision) {
                LiveDecision.Stop -> return stop("Stopped by voice")
                LiveDecision.Pause, LiveDecision.Resume -> {
                    val saved = interrupted
                    goal = saved?.goal.orEmpty()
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
                    if (++waits > 3) throw LiveFailure("The app didn’t become ready.")
                    show("Waiting for " + target.name + "…")
                    delay(900)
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
                    val waiting = CompletableDeferred<Unit>()
                    approval = waiting
                    show(permit.title, "Live · Listening", Phase.REVIEW, permit.review)
                    if (withTimeoutOrNull(60_000) { waiting.await() } == null) {
                        throw LiveFailure("The step was not approved in time.")
                    }
                    approval = null
                }
                show(permit.title, "Live · Listening · Step " + (verified.size + 1))
                delay(pace.previewMs)
            }
            val fresh = snapshot(turn)
            val requiredTab = tap?.target?.takeIf { it.tab }?.labels?.firstOrNull()
            val stableTab = if (decision is LiveDecision.Done && verified.isNotEmpty()) {
                seen.screen.elements.singleOrNull { it.tab && it.selected }?.labels?.firstOrNull()
            } else requiredTab
            if (!seen.matches(fresh, permit?.operation, stableTab)) {
                if (++stale > 2) throw LiveFailure("The app kept changing. Please try again.")
                next = fresh
                continue
            }
            if (decision is LiveDecision.Done) {
                interrupted = null
                lastAnswer = decision.answer
                previous = goal
                goal = ""
                question = null
                show(decision.answer, "Done · Listening for changes")
                speak(decision.answer, turn)
                listenForNext()
                return
            }
            val step = requireNotNull(permit)
            checkpoint(turn)
            dispatching = true
            val result = try {
                device.execute(fresh.screen, fresh.frame, step.operation)
            } finally {
                dispatching = false
            }
            checkpoint(turn)
            when (result) {
                Execution.Stale -> {
                    if (++stale > 2) throw LiveFailure("The target moved. Please try again.")
                    continue
                }
                is Execution.Failed -> throw LiveFailure(result.reason)
                Execution.Applied -> total++
            }
            show("Checking the result…", "Live · Listening · " + step.title)
            delay(pace.settleMs)
            var after = snapshot(turn)
            var checks = 0
            // A page can start animating before the accessibility tab selection changes.
            // Re-observe the result, never repeat a dispatched action.
            while ((!after.hasEffect(fresh, step.operation) ||
                    (requiredTab != null && !after.screen.selected(requiredTab))) && ++checks < 4) {
                delay(350)
                after = snapshot(turn)
            }
            if (!after.hasEffect(fresh, step.operation)) {
                throw LiveFailure("I couldn’t verify the last action. I stopped without repeating it.")
            }
            // Do not turn unrelated screen changes into proof that a specific tab was opened.
            if (requiredTab != null && !after.screen.selected(requiredTab)) {
                throw LiveFailure("I couldn’t verify that the requested tab was selected.")
            }
            verified = verified + step.title
            stale = 0
            waits = 0
            next = after
        }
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

    private fun currentScreen(): Screen {
        if (!canOperate()) throw LiveFailure("The phone is locked or unavailable.")
        val screen = device.observe() ?: throw LiveFailure("The selected app is no longer visible.")
        liveScreenBlock(target, screen)?.let { throw LiveFailure(it) }
        return screen
    }

    private suspend fun snapshot(turn: Long): Snapshot {
        repeat(3) { attempt ->
            checkpoint(turn)
            val before = currentScreen()
            val frame = device.capture(before)
            checkpoint(turn)
            if (frame != null) {
                val after = currentScreen()
                if (before.windowId == after.windowId && before.controls() == after.controls()) {
                    return Snapshot(after, frame)
                }
            }
            if (attempt < 2) delay(340)
        }
        throw LiveFailure(device.captureIssue ?: "I couldn’t read a stable image of this app. Please try again.")
    }

    private suspend fun checkpoint(turn: Long) {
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
        invalidate()
        startup?.cancel()
        expiry?.cancel()
        model.close()
        state = TaskState(phase, reason, verified)
        publish(state)
        onEnd()
    }

    private companion object {
        const val TAIL = """(?:吧|一下吧)?[\s,，.!。！?？]*"""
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
            screen.packageName != other.screen.packageName || screen.keyboardVisible != other.screen.keyboardVisible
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
