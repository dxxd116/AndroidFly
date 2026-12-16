package dev.androidfly.engine.realtime

import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A single owner serializes requests. Text-only use never attaches a microphone. A voice composer
 * can hand a muted connection to the planner, which releases it when its task ends.
 */
class RealtimeSession(
    val profile: RealtimeProfile,
    private val signaling: Signaling,
    private val peerFactory: () -> RealtimePeer,
    private val events: RealtimeEvents = OpenAiEvents,
) : TextExchange, AutoCloseable {
    private var peer: RealtimePeer? = null
    private var closed = false
    private var listening = false
    private var supportsVoice = false

    /** Null means the data channel was configured successfully. */
    suspend fun checkConnection(): String? = operation {
        establish(false)
        TextReply.Content("Connected")
    }.let { (it as? TextReply.Failure)?.message }

    suspend fun startVoice(): String? = operation {
        val active = establish(true)
        send(events.clearAudio())
        await("Preparing audio") { it == ServerEvent.Cleared }
        active.microphone(true)
        listening = true
        TextReply.Content("Listening")
    }.let { (it as? TextReply.Failure)?.message }

    suspend fun finishVoice(): TextReply = operation {
        if (!listening) return@operation TextReply.Failure("The microphone isn’t active.")
        peer?.microphone(false)
        listening = false
        delay(200) // Let the final media packets reach the peer before the data-channel commit.
        send(events.commitAudio())
        val item = await("Finishing audio") { it is ServerEvent.Committed } as ServerEvent.Committed
        val transcript = respond(
            "Transcribe this phone-control instruction verbatim in its original language. Preserve complete control " +
                "names, ordering, numbers and especially negations such as 不, 不要, 别, don't and never. Do not " +
                "execute, paraphrase or answer it. If an action or its negation is unclear, or there is no " +
                "intelligible speech, output only [inaudible].",
            RealtimeInput.Speech(item.itemId),
        )
        if (transcript == "[inaudible]" || transcript.length > MAX_INSTRUCTION_LENGTH) {
            TextReply.Failure("I couldn’t make out a short instruction. Try again.")
        } else TextReply.Content(transcript)
    }

    override suspend fun complete(instructions: String, input: String) =
        exchangeText(instructions, RealtimeInput.Text(input))

    /** Only OpenAI planning requests declare a tool. Custom providers keep the text contract. */
    suspend fun propose(instructions: String, input: String) =
        exchangeText(instructions, RealtimeInput.Text(input, requestProposal = profile.provider == Provider.OPENAI))

    private suspend fun exchangeText(instructions: String, input: RealtimeInput.Text): TextReply = operation {
        if (listening) return@operation TextReply.Failure("Finish speaking before running a task.")
        establish(false)
        TextReply.Content(respond(instructions, input))
    }

    private suspend fun establish(microphone: Boolean): RealtimePeer {
        if (closed) throw SessionFailure("This session has ended.")
        peer?.let {
            if (microphone && !supportsVoice) throw SessionFailure("Start a new voice session.")
            return it
        }
        val active = peerFactory()
        peer = active
        supportsVoice = microphone
        val offer = active.offer(microphone)
        val answer = when (val result = signaling.exchange(profile, offer)) {
            is SignalResult.Failure -> throw SessionFailure(result.message)
            is SignalResult.Answer -> result.sdp
        }
        currentCoroutineContext().ensureActive()
        active.connect(answer)
        await("Opening the session") { it == ServerEvent.Created }
        send(events.configure(profile))
        await("Configuring the session") { it == ServerEvent.Ready }
        return active
    }

    private suspend fun respond(instructions: String, input: RealtimeInput): String {
        val id = UUID.randomUUID().toString()
        send(events.request(id, instructions, input))
        val stage = if (input is RealtimeInput.Speech) "Transcribing speech" else "Planning a step"
        val result = await(stage) { it is ServerEvent.Response && it.id == id } as ServerEvent.Response
        if (result.proposal != (input is RealtimeInput.Text && input.requestProposal)) {
            throw SessionFailure("$stage failed. The provider returned the wrong response type.")
        }
        return result.text
    }

    private fun send(payload: String) {
        if (payload.toByteArray().size > 64 * 1024) throw SessionFailure("This screen has too much information to send.")
        if (peer?.send(payload) != true) throw SessionFailure("The WebRTC data channel closed.")
    }

    private suspend fun await(stage: String, matches: (ServerEvent) -> Boolean): ServerEvent {
        val active = peer ?: throw SessionFailure("The WebRTC connection ended.")
        while (true) {
            currentCoroutineContext().ensureActive()
            val raw = active.events.receiveCatching().getOrNull() ?: throw SessionFailure("The WebRTC connection ended.")
            if (raw.toByteArray().size > 128 * 1024) throw SessionFailure("The provider sent an oversized event.")
            val event = events.parse(raw)
            if (event is ServerEvent.Failure) throw SessionFailure("$stage failed. ${event.message}")
            if (matches(event)) return event
        }
    }

    private suspend fun operation(block: suspend () -> TextReply): TextReply {
        val result = try {
            withTimeoutOrNull(55_000) { block() } ?: TextReply.Failure("The Realtime provider timed out.")
        } catch (canceled: CancellationException) {
            close()
            throw canceled
        } catch (error: SessionFailure) {
            TextReply.Failure(error.message.orEmpty())
        } catch (_: IOException) {
            TextReply.Failure("Couldn’t establish the WebRTC connection.")
        } catch (_: SecurityException) {
            TextReply.Failure("Android denied access. Check microphone and network access.")
        }
        if (result is TextReply.Failure) close()
        return result
    }

    override fun close() {
        if (closed) return
        closed = true
        listening = false
        peer?.close()
        peer = null
    }

    private class SessionFailure(message: String) : Exception(message)
}
