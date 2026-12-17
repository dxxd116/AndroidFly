package dev.androidfly.engine.live

import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Box
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Screen

/** One verified app window. Bounds are in device pixels, the JPEG may be scaled. */
class LiveFrame(
    val jpeg: ByteArray, val bounds: Box, val width: Int, val height: Int, val signature: ByteArray,
    /** Screen coordinates of occluding surfaces, excluding editable fields in the app itself. */
    val obscured: List<Box> = emptyList(),
    /** Local checks for a focused editor that Android omitted from the view tree. */
    val editor: EditorProof? = null,
    /** Areas redacted in the image beyond the private fields identified in the tree. */
    val redactedAreas: List<Box> = emptyList(),
)

/** Normalized coordinates, inclusive 0..1000, relative to the image, never the entire device. */
data class ImagePoint(val x: Int, val y: Int) {
    init { require(x in 0..1000 && y in 0..1000) }
}

/** A point the provider already proposed. This is never counted as a verified step. */
enum class TapOutcome { NO_VISIBLE_CHANGE, COVERED }
data class TapFeedback(val point: ImagePoint, val outcome: TapOutcome)

sealed interface LiveDecision {
    data object OpenWebsite : LiveDecision
    /** Request an app choice for a later step. A screen result cannot name a package. */
    data object ChooseApp : LiveDecision
    data class Tap(val id: Int) : LiveDecision
    data class TapAt(val point: ImagePoint) : LiveDecision
    data class Swipe(val from: ImagePoint, val to: ImagePoint) : LiveDecision
    data class Type(val id: Int, val text: String) : LiveDecision
    /** A message proposal is bound to a visible chat, never a generic editing permission. */
    data class Draft(val id: Int, val text: String, val recipient: String) : LiveDecision
    /** Request voice review of the single verified label in the current visual proof. */
    data object ReviewSend : LiveDecision
    data object Back : LiveDecision
    data object Wait : LiveDecision
    data object Pause : LiveDecision
    data object Resume : LiveDecision
    data object Stop : LiveDecision
    data class Done(val answer: String) : LiveDecision
    data class Ask(val question: String) : LiveDecision
    data class Handoff(val reason: String) : LiveDecision
}

/** User utterances only. Never retain a frame, draft or approval in clarification history. */
data class LiveFollowUp(val task: String, val replies: List<String>)

enum class LiveReviewReply { APPROVE, DECLINE, CHANGE, UNCLEAR }

/** App selection deliberately has no frame, view tree, or device action. */
class LiveAppRequest(
    val goal: String,
    val apps: List<AppInfo>,
    val current: AppInfo? = null,
    val history: List<String> = emptyList(),
    val previousGoal: String? = null,
    val question: String? = null,
    val speechItemId: String? = null,
    val continuation: Boolean = false,
    val followUp: LiveFollowUp? = null,
)

sealed interface LiveAppChoice {
    data class Open(val app: AppInfo) : LiveAppChoice
    data object Current : LiveAppChoice
    data class Ask(val question: String) : LiveAppChoice
}

/** An approved operation applies to the exact screen on which it was planned. */
sealed interface LiveOperation {
    class OpenWebsite internal constructor(val host: String) : LiveOperation {
        fun matches(screen: Screen): Boolean = screen.browserHost == host ||
            screen.browserHost == "www.$host" || screen.browserHost == host.removePrefix("www.")
    }
    data class Semantic(
        val action: Action, val chat: ChatBinding? = null, val point: Gesture? = null,
    ) : LiveOperation
    data class Gesture(val x: Int, val y: Int, val endX: Int = x, val endY: Int = y) : LiveOperation
}

sealed interface LiveGate {
    data class Permit(
        val operation: LiveOperation, val title: String, val review: String? = null,
        val voiceReview: Boolean = false,
    ) : LiveGate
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
    /** The app directory is sent only in an image-free app choice request. */
    val canChooseApp: Boolean = false,
    val followUp: LiveFollowUp? = null,
    val draftReady: Boolean = false,
    /** The same provider's earlier proposal, only for revising an unchanged, verified draft. */
    internal val previousProposal: ChatBinding? = null,
    val tapFeedback: List<TapFeedback> = emptyList(),
)

/** Fixed diagnostic categories only. Never send transcript text to platform logs. */
enum class LiveVoiceEvent { LOCAL_ONSET, SPEECH_STARTED, BACKGROUND, UNCONFIRMED_STOP, TRANSCRIBED_STOP, MODEL_STOP, END_SESSION }

/** The instruction was retired while the same session remains usable. */
enum class LiveRecovery { UNVERIFIED, REJECTED, BLOCKED, STALE, REPEATED, REVIEW_EXPIRED, HANDOFF, STEP_LIMIT, PROVIDER_TURN }

enum class LiveHold { FOCUS, COVERED }

/** Diagnostic labels only. Do not attach transcripts, recipient names or messages. */
enum class LiveEvent {
    QUESTION_APP, QUESTION_SCREEN, REVIEW_TOUCH, REVIEW_NAVIGATION, REVIEW_SEND,
    REVIEW_BY_VOICE, REVIEW_BY_TOUCH, REVIEW_DECLINED, REVIEW_CHANGED, REVIEW_UNCLEAR,
    DRAFT_VERIFIED, DRAFT_FOLLOW_UP, DRAFT_REVISED, CHAT_CHANGED, SEND_DISPATCHED, SEND_VERIFIED, SEND_UNVERIFIED,
    APP_STAY, APP_CHANGE_REQUESTED, APP_OPEN,
    TAP_NO_VISIBLE_CHANGE, TAP_COVERED, TAP_REPEAT_BLOCKED,
    DRAFT_RETAINED, SEND_LABEL_VERIFIED, SEND_LABEL_UNAVAILABLE,
}

interface LiveDevice {
    val apps: List<AppInfo> get() = emptyList()
    /** Accepting the launch atomically rebinds observation and input. The runner verifies arrival. */
    fun switchApp(app: AppInfo): Execution = Execution.Failed("App switching is unavailable.")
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
    /** An adapter that cannot check speech must never infer consent. */
    suspend fun reviewReply(itemId: String, transcript: String, sending: Boolean): LiveReviewReply =
        LiveReviewReply.CHANGE
    suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice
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
class LiveFailure(val detail: String, val turnOnly: Boolean = false) : Exception(detail)
