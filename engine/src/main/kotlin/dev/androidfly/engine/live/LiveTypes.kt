package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Screen

/** One user-approved app window. Bounds are in device pixels, the JPEG may be scaled. */
class LiveFrame(
    val jpeg: ByteArray, val bounds: Box, val width: Int, val height: Int, val signature: ByteArray,
    /** Screen coordinates of occluding surfaces, excluding editable fields in the app itself. */
    val obscured: List<Box> = emptyList(),
)

/** Normalized coordinates, inclusive 0..1000, relative to the image, never the entire device. */
data class ImagePoint(val x: Int, val y: Int) {
    init { require(x in 0..1000 && y in 0..1000) }
}

sealed interface LiveDecision {
    data class Tap(val id: Int) : LiveDecision
    data class TapAt(val point: ImagePoint) : LiveDecision
    data class Swipe(val from: ImagePoint, val to: ImagePoint) : LiveDecision
    data class Type(val id: Int, val text: String) : LiveDecision
    data object Back : LiveDecision
    data object Wait : LiveDecision
    data object Pause : LiveDecision
    data object Resume : LiveDecision
    data object Stop : LiveDecision
    data class Done(val answer: String) : LiveDecision
    data class Ask(val question: String) : LiveDecision
    data class Handoff(val reason: String) : LiveDecision
}

/** An approved operation applies to the exact screen on which it was planned. */
sealed interface LiveOperation {
    data class Semantic(val action: Action) : LiveOperation
    data class Gesture(val x: Int, val y: Int, val endX: Int = x, val endY: Int = y) : LiveOperation
}

sealed interface LiveGate {
    data class Permit(val operation: LiveOperation, val title: String, val review: String? = null) : LiveGate
    data class Block(val reason: String) : LiveGate
    data object Stale : LiveGate
}

class LiveObservation(
    val target: AppInfo,
    val goal: String,
    val frame: LiveFrame,
    val screen: Screen,
    val history: List<String>,
    val previousGoal: String? = null,
    val question: String? = null,
    /** A new spoken request may concern the session. A screen change never does. */
    val allowSessionControls: Boolean = false,
    /** Provider-side audio reference for this goal only. Never persisted or logged. */
    val speechItemId: String? = null,
)

/** Fixed diagnostic categories only. Never send transcript text to platform logs. */
enum class LiveVoiceEvent { LOCAL_ONSET, SPEECH_STARTED, BACKGROUND, UNCONFIRMED_STOP, TRANSCRIBED_STOP, MODEL_STOP, END_SESSION }

enum class LiveHold { FOCUS, COVERED }

interface LiveDevice {
    val captureIssue: String? get() = null
    /** No selected-app screen is available yet. Never inspect or act on another app while waiting. */
    val windowInterrupted: Boolean get() = false
    /** Full-display projection cannot isolate the app layer underneath the IME. */
    val requiresHiddenKeyboard: Boolean get() = false
    fun observe(): Screen?
    suspend fun capture(screen: Screen): LiveFrame?
    /** A hold precedes dispatch. No action has been attempted or approved by this check. */
    fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? = null
    suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution
}

interface LiveModel : AutoCloseable {
    suspend fun connect(onSpeech: (SpeechSignal) -> Unit)
    suspend fun transcribe(itemId: String): String
    /** Adapters without a second audio check keep the immediate short-stop behavior. */
    suspend fun confirmStop(itemId: String): Boolean = true
    suspend fun decide(input: LiveObservation): LiveDecision
    suspend fun speak(message: String)
    fun interrupt()
    fun listen(enabled: Boolean)
    override fun close()
}

sealed interface SpeechSignal {
    data object Started : SpeechSignal
    data class Committed(val itemId: String) : SpeechSignal
    data class Failed(val message: String) : SpeechSignal
}

/** Only use locally authored, display-safe text for these errors. */
class LiveFailure(val detail: String) : Exception(detail)
