package dev.androidfly.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class Pace(val previewMs: Long, val settleMs: Long) {
    DELIBERATE(1250, 700), BALANCED(550, 380), FAST(180, 220)
}

enum class Phase {
    IDLE, RUNNING, PAUSED, REVIEW, ASKING, DONE, STOPPED, FAILED;

    val active: Boolean get() = this == RUNNING || this == PAUSED || this == REVIEW || this == ASKING
}

data class TaskState(
    val phase: Phase = Phase.IDLE,
    val message: String = "",
    val steps: List<String> = emptyList(),
    val highlight: Box? = null,
    val review: String? = null,
    val asksToShare: Boolean = false,
    val liveDetail: String? = null,
    /** Pending action in screen pixels. Keep the toolbar clear without drawing an outline. */
    val liveTarget: Box? = null,
    /** Live reviews only. An approval applies to the exact step shown. */
    val liveReview: LiveReview? = null,
)

enum class LiveReview { TOUCH, NAVIGATION, SEND }

sealed interface Task {
    data class Local(val commands: List<Step>) : Task
    data class Assisted(
        val goal: String,
        val planner: Planner,
        val provider: String,
        val close: () -> Unit = {},
    ) : Task
}

/**
 * One foreground task per service. All calls and state transitions are confined to the main thread.
 * The only suspension between final target validation and injection belongs to the Android driver.
 */
class TaskRunner(
    private val scope: CoroutineScope,
    private val driver: Driver,
    private val ownPackage: String,
    private val canOperate: () -> Boolean = { true },
) {
    private val live = MutableStateFlow(TaskState())
    val state = live.asStateFlow()
    private val changes = MutableStateFlow(0L)
    private var job: Job? = null
    private var pace = Pace.BALANCED
    private var apps = emptyList<AppInfo>()
    private var expectedPackage: String? = null
    private var actions = 0
    private var response: String? = null
    var dispatchingGesture: Boolean = false
        private set

    fun start(task: Task, speed: Pace = Pace.BALANCED) {
        job?.cancel()
        pace = speed
        expectedPackage = null
        actions = 0
        response = null
        live.value = TaskState(Phase.RUNNING, "Getting ready…")
        job = scope.launch {
            // Give the command activity a chance to reveal the user's app.
            delay(260)
            if (!checkpoint()) return@launch
            apps = if (task is Task.Assisted || (task is Task.Local && task.commands.any { it is Step.Open })) {
                driver.installedApps()
            } else emptyList()
            when (task) {
                is Task.Local -> local(task.commands)
                is Task.Assisted -> assisted(task)
            }
        }.also { running ->
            if (task is Task.Assisted) running.invokeOnCompletion { task.close() }
        }
    }

    fun screenChanged() { changes.value++ }

    fun pause() {
        if (live.value.phase == Phase.RUNNING) live.value = live.value.copy(phase = Phase.PAUSED, highlight = null)
    }

    fun resume() {
        if (live.value.phase == Phase.PAUSED) live.value = live.value.copy(phase = Phase.RUNNING)
    }

    fun approve() {
        if (live.value.phase == Phase.REVIEW) {
            live.value = live.value.copy(phase = Phase.RUNNING, review = null, asksToShare = false)
        }
    }

    fun answer(text: String) {
        if (live.value.phase == Phase.ASKING && text.isNotBlank()) {
            response = text
            live.value = live.value.copy(phase = Phase.RUNNING, message = "Continuing…")
        }
    }

    fun stop(reason: String = "Stopped") {
        job?.cancel()
        response = null
        if (live.value.phase.active) finish(Phase.STOPPED, reason)
    }

    fun clear() {
        stop()
        live.value = TaskState()
    }

    private fun finish(phase: Phase, title: String, highlight: Box? = null) {
        live.value = TaskState(phase, title, live.value.steps, highlight)
        apps = emptyList()
    }

    private fun fail(reason: String): Boolean {
        finish(Phase.FAILED, reason)
        return false
    }

    private suspend fun checkpoint(): Boolean {
        currentCoroutineContext().ensureActive()
        val phase = state.first { it.phase != Phase.PAUSED && it.phase != Phase.REVIEW && it.phase != Phase.ASKING }.phase
        if (phase != Phase.RUNNING) return false
        if (!canOperate()) return fail("The phone is locked or unavailable.")
        return true
    }

    private suspend fun review(detail: String, sharing: Boolean = false): Boolean {
        if (!checkpoint()) return false
        live.value = live.value.copy(phase = Phase.REVIEW, review = detail, asksToShare = sharing)
        return checkpoint()
    }

    private suspend fun awaitUpdate() {
        val last = changes.value
        withTimeoutOrNull(180) { changes.first { it != last } }
        delay(55) // Coalesce bursts from Android animations and text layout.
    }

    private suspend fun observeUntil(attempts: Int = 17, ready: (Screen) -> Boolean): Screen? {
        repeat(attempts) {
            if (!checkpoint()) return null
            val screen = driver.observe()
            if (screen != null && screen.packageName != ownPackage && ready(screen)) return screen
            awaitUpdate()
        }
        return null
    }

    // Android can publish several intermediate layouts while an activity or keyboard animates.
    // Confirm only the chosen element, so a running clock elsewhere cannot block the operation.
    private suspend fun stableTarget(attempts: Int, resolve: (Screen) -> Resolution): Pair<Screen?, Resolution> {
        var result: Resolution = Resolution.Missing("No app is visible. Try opening one first.")
        var last: Pair<Int, Element>? = null
        val screen = observeUntil(attempts) { current ->
            result = resolve(current)
            if (current.restricted() || (expectedPackage != null && current.packageName != expectedPackage)) {
                return@observeUntil true
            }
            val target = (result as? Resolution.Ready)?.action?.element ?: (result as? Resolution.Found)?.target
            if (target == null) {
                last = null
                return@observeUntil result !is Resolution.Missing
            }
            val identity = current.windowId to target
            val stable = last == identity
            last = identity
            stable
        }
        return screen to result
    }

    private suspend fun local(commands: List<Step>) {
        if (commands.isEmpty() || commands.size > MAX_STEPS) {
            fail("Give me between 1 and $MAX_STEPS steps.")
            return
        }
        for (step in commands) {
            if (!checkpoint()) return
            if (step is Step.Open) {
                when (val result = findApp(step.app, apps)) {
                    is Resolution.Ready -> if (!act(driver.observe() ?: Screen("", emptyList()), result.action)) return
                    is Resolution.Missing -> { fail(result.reason); return }
                    is Resolution.Ambiguous -> { fail(result.reason); return }
                    is Resolution.Found -> error("An app requires a launch action")
                }
                continue
            }
            live.value = live.value.copy(message = if (step is Step.WaitFor) "Waiting for ${step.label}" else "Looking at the screen…", highlight = null)
            val (screen, match) = stableTarget(if (step is Step.WaitFor) 44 else 16) { resolve(step, it, apps) }
            if (screen == null) {
                if (state.value.phase.active) fail((match as? Resolution.Missing)?.reason ?: "The app is unavailable.")
                return
            }
            if (!sameApp(screen)) return
            when (val resolved = match) {
                is Resolution.Ambiguous -> { fail(resolved.reason); return }
                is Resolution.Missing -> { fail(resolved.reason); return }
                is Resolution.Ready -> {
                    if (!act(screen, resolved.action)) return
                    if (step is Step.Search && !search(step, resolved.action)) return
                }
                is Resolution.Found -> live.value = live.value.copy(steps = live.value.steps + resolved.title)
            }
        }
        finish(Phase.DONE, if (commands.last() is Step.Point) live.value.message else "Done", live.value.highlight)
    }

    private fun sameApp(screen: Screen): Boolean {
        if (expectedPackage != null && expectedPackage != screen.packageName) {
            return fail("The active app changed. Start a new instruction here.")
        }
        expectedPackage = screen.packageName
        return true
    }

    private suspend fun search(step: Step.Search, first: Action): Boolean {
        if (first is Action.Tap) {
            val (screen, result) = stableTarget(18) { current ->
                val fields = current.elements.filter { it.editable && !it.password && it.enabled }
                val field = fields.filter { it.isSearch() }.ifEmpty { fields.filter { it.focused } }.singleOrNull()
                if (field != null) Resolution.Ready(Action.Type(field, step.query))
                else Resolution.Missing("Tap the search field and try again.")
            }
            if (screen == null || result !is Resolution.Ready) return fail("Search opened, but I couldn’t identify the field.")
            if (!sameApp(screen) || !act(screen, result.action)) return false
        }
        val current = driver.observe() ?: return fail("The search field disappeared.")
        if (!sameApp(current)) return false
        val field = current.elements.singleOrNull { it.editable && it.focused && it.value == step.query }
        // Many apps filter live and expose no keyboard action. Only submit identifiable search fields.
        if (field != null && field.isSearch() && field.canSubmit) return act(current, Action.Submit(field))
        return true
    }

    private suspend fun assisted(task: Task.Assisted) {
        var goal = task.goal
        val shared = mutableSetOf<String>()
        val history = mutableListOf<String>()
        var lastQuestion: String? = null
        var previous: Pair<Screen, Action>? = null
        repeat(MAX_STEPS + 2) {
            if (!checkpoint()) return
            live.value = live.value.copy(message = "Reading controls…", highlight = null)
            var screen = observeUntil { it.elements.isNotEmpty() }
            if (screen == null) {
                if (state.value.phase.active) fail("No visible controls. Please take over.")
                return
            }
            if (screen.restricted()) { fail("Private screen. Please take over."); return }
            if (shared.add(screen.packageName)) {
                val name = if (driver.isHomePackage(screen.packageName)) "your home screen" else
                    apps.firstOrNull { it.packageName == screen.packageName }?.name ?: screen.packageName
                if (!review("Share your request, app list and visible labels from $name with ${task.provider} for this task?",
                        sharing = true)) return
                val fresh = driver.observe()
                if (fresh == null || fresh.packageName != screen.packageName || fresh.restricted()) {
                    fail("The screen changed before sharing.")
                    return
                }
                screen = fresh
            }
            live.value = live.value.copy(message = "Planning the next step…")
            val redacted = screen.forModel()
            val decision = task.planner.next(ModelRequest(goal, redacted, apps, history.toList(), lastQuestion))
            if (!checkpoint()) return
            when (decision) {
                is Decision.Done -> { finish(Phase.DONE, decision.answer); return }
                is Decision.Failure -> { fail(decision.reason); return }
                is Decision.Ask -> {
                    live.value = live.value.copy(phase = Phase.ASKING, message = decision.question)
                    if (!checkpoint()) return
                    lastQuestion = decision.question
                    goal += "\nUser clarification: " + response.orEmpty()
                    response = null
                    if (goal.length > MAX_INSTRUCTION_LENGTH) { fail("Start a shorter new request."); return }
                }
                is Decision.Act -> {
                    val next = decision.action.withOriginalField(screen)
                    val current = driver.observe()
                    if (current == null || current.packageName != screen.packageName || current.windowId != screen.windowId ||
                        current.restricted()
                    ) { fail("The screen changed while planning. Please try again."); return }
                    if (previous == screen to next) { fail("The model repeated a step without progress."); return }
                    if (next is Action.Open && next.app !in apps) { fail("That app is unavailable."); return }
                    previous = screen to next
                    if (!act(screen, next, model = true)) return
                    history.add(next.kind)
                    if (next is Action.Point) { finish(Phase.DONE, next.title(), next.target.bounds); return }
                }
            }
        }
        fail("Step limit reached. Give me a new instruction to continue.")
    }

    private fun Action.withOriginalField(screen: Screen): Action {
        val original = screen.elements.firstOrNull { it.id == element?.id } ?: return this
        return when (this) {
            is Action.Type -> copy(target = original)
            is Action.Submit -> copy(target = original)
            is Action.Tap -> copy(target = original)
            is Action.Point -> copy(target = original)
            is Action.Scroll -> copy(target = original)
            else -> this
        }
    }

    private suspend fun act(screen: Screen, action: Action, model: Boolean = false): Boolean {
        if (!checkpoint()) return false
        if (++actions > MAX_STEPS) return fail("The task reached its action limit.")
        val title = action.title()
        val box = action.element?.bounds.takeUnless { action is Action.Scroll }
        live.value = live.value.copy(message = title, highlight = box)
        when (val gate = guard(screen, action, model)) {
            Gate.Proceed -> Unit
            is Gate.Manual -> return fail(gate.reason)
            is Gate.Review -> if (!review(gate.detail)) return false
        }
        delay(pace.previewMs)
        if (!checkpoint()) return false
        if (action is Action.Point) {
            val current = driver.observe()
            if (current?.windowId != screen.windowId || action.target !in current.elements) return fail("The control moved.")
            delay(1100)
        } else {
            dispatchingGesture = action is Action.Scroll
            val applied = try {
                driver.perform(screen, action)
            } finally {
                dispatchingGesture = false
            }
            currentCoroutineContext().ensureActive()
            when (applied) {
                Execution.Stale -> return fail("The screen changed. Please try again.")
                is Execution.Failed -> return fail(applied.reason)
                Execution.Applied -> Unit
            }
            live.value = live.value.copy(highlight = null)
            delay(pace.settleMs)
            if (!verify(screen, action)) return false
        }
        live.value = live.value.copy(steps = live.value.steps + title)
        return true
    }

    private suspend fun verify(before: Screen, action: Action): Boolean {
        val observed = observeUntil(if (action is Action.Open) 30 else 12) { after ->
            when (action) {
                is Action.Open -> after.packageName == action.app.packageName
                is Action.Type -> after.packageName == before.packageName && after.elements.any {
                    it.editable && !it.password && (it.id == action.target.id || it.focused) && it.value == action.value
                }
                Action.Home -> driver.isHomePackage(after.packageName)
                is Action.Tap -> after != before || (action.target.selected && action.target in after.elements)
                else -> after != before
            }
        }
        if (observed == null) {
            if (!state.value.phase.active) return false
            return fail(when (action) {
                is Action.Open -> "I couldn’t confirm that ${action.app.name} opened."
                is Action.Type -> "I couldn’t verify the entered text."
                else -> "Android accepted the action, but I couldn’t verify a change."
            })
        }
        expectedPackage = when (action) {
            is Action.Open, Action.Back, Action.Home -> observed.packageName
            // AOSP and Pixel Settings delegate only search to a separate system app.
            is Action.Tap -> if (before.packageName == "com.android.settings" && action.target.isSearch() &&
                observed.packageName in setOf("com.android.settings.intelligence", "com.google.android.settings.intelligence")
            ) observed.packageName else before.packageName
            else -> before.packageName
        }
        return true
    }
}
