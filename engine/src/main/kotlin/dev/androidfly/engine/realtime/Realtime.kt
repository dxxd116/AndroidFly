package dev.androidfly.engine.realtime

import kotlinx.coroutines.channels.ReceiveChannel

const val OPENAI_CALLS = "https://api.openai.com/v1/realtime/calls"
const val OPENAI_MODEL = "gpt-realtime-2.1"
const val OPENAI_CHANNEL = "oai-events"

enum class Provider { OPENAI, CUSTOM }
enum class OfferFormat { SDP, MULTIPART }

/** A personal project key is resolved only during an OpenAI call, never stored on a profile. */
class OpenAiApiKey private constructor(internal val value: String) {
    override fun toString() = "OpenAiApiKey(redacted)"
    fun bytes(): ByteArray = value.toByteArray(Charsets.UTF_8)

    companion object {
        private val syntax = Regex("""sk-[a-zA-Z0-9_-]{16,509}""")

        fun parse(value: String): OpenAiApiKey? =
            value.takeIf { syntax.matches(it) && !it.startsWith("sk-admin-") }?.let(::OpenAiApiKey)
    }
}

/** Only USB pairing and custom authentication use token. The OpenAI key is resolved separately. */
data class RealtimeProfile(
    val provider: Provider = Provider.OPENAI,
    val endpoint: String = OPENAI_CALLS,
    val model: String = OPENAI_MODEL,
    val token: String = "",
    val format: OfferFormat = OfferFormat.SDP,
    val useUsb: Boolean = false,
    val dataChannel: String = OPENAI_CHANNEL,
    val useApiKey: Boolean = false,
) {
    override fun toString() = "RealtimeProfile(provider=$provider, format=$format)"
}

sealed interface SignalResult {
    data class Answer(val sdp: String) : SignalResult
    data class Failure(val message: String) : SignalResult
}

fun interface Signaling {
    suspend fun exchange(profile: RealtimeProfile, offer: String): SignalResult
}

/** One ordered, reliable text data channel and optional muted-until-requested audio input. */
interface RealtimePeer : AutoCloseable {
    val events: ReceiveChannel<String>
    suspend fun offer(withMicrophone: Boolean): String
    suspend fun connect(answerSdp: String)
    fun send(message: String): Boolean
    fun microphone(enabled: Boolean)
    override fun close()
}

/** Provider-independent request path shared by the screen planner and the active WebRTC session. */
fun interface TextExchange {
    suspend fun complete(instructions: String, input: String): TextReply
}

sealed interface TextReply {
    data class Content(val text: String) : TextReply
    data class Failure(val message: String) : TextReply
}
