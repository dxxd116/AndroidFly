package dev.androidfly.engine

/** The local language can refer to labels. Resolve them on a fresh screen before each step. */
sealed interface Step {
    data class Open(val app: String) : Step
    data class Tap(val label: String) : Step
    data class Type(val value: String, val field: String? = null) : Step
    data class Search(val query: String) : Step
    data class Point(val label: String) : Step
    data class WaitFor(val label: String) : Step
    data class Scroll(val direction: Direction) : Step
    data object Submit : Step
    data object Back : Step
    data object Home : Step
}

enum class Direction { UP, DOWN, LEFT, RIGHT }

const val MAX_STEPS = 16
const val MAX_INSTRUCTION_LENGTH = 1600

sealed interface Plan {
    data class Commands(val steps: List<Step>) : Plan
    data class Unsupported(val reason: String) : Plan
}

data class AppInfo(val name: String, val packageName: String)

data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int)

data class Element(
    val id: Int,
    val labels: List<String>,
    val bounds: Box,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val scrollable: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
    val checked: Boolean? = null,
    val selected: Boolean = false,
    /** Only for local verification of editable fields. Never supplied to the model. */
    val value: String? = null,
    val canSubmit: Boolean = false,
    val tab: Boolean = false,
    /** Nearest retained accessibility ancestor in this observation. */
    val parentId: Int? = null,
    /** Short name of a standard Android widget, when available. */
    val widget: String? = null,
)

data class Screen(
    val packageName: String,
    val elements: List<Element>,
    val windowId: Int = -1,
    val keyboardVisible: Boolean = false,
    /** Local evidence from Chrome's native, unfocused address bar. Never send the address to the model. */
    val browserHost: String? = null,
    /** This observation's native address field. Its traversal index can change when Chrome opens the keyboard. */
    val browserAddressId: Int? = null,
)

/** Concrete operations. A target is only valid for the screen which provided it. */
sealed interface Action {
    data class Open(val app: AppInfo) : Action
    data class Tap(val target: Element) : Action
    data class Type(val target: Element, val value: String) : Action
    data class Submit(val target: Element) : Action
    data class Point(val target: Element) : Action
    data class Scroll(val direction: Direction, val target: Element? = null) : Action
    data object Back : Action
    data object Home : Action
}

sealed interface Execution {
    /** Android accepted the action. The caller still has to check its effect. */
    data object Applied : Execution
    data object Stale : Execution
    data class Failed(val reason: String) : Execution
}

interface Driver {
    fun installedApps(): List<AppInfo>
    fun isHomePackage(packageName: String): Boolean
    fun observe(): Screen?
    suspend fun perform(expected: Screen, action: Action): Execution
}

data class ModelRequest(
    val goal: String,
    val screen: Screen,
    val apps: List<AppInfo>,
    val history: List<String>,
    val previousQuestion: String? = null,
)

sealed interface Decision {
    data class Act(val action: Action) : Decision
    data class Done(val answer: String) : Decision
    data class Ask(val question: String) : Decision
    data class Failure(val reason: String) : Decision
}

fun interface Planner {
    suspend fun next(request: ModelRequest): Decision
}
