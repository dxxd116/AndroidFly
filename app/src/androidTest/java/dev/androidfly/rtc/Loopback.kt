package dev.androidfly.rtc

import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

/** Local native peer. The fixture supplies deterministic protocol messages, never model inference. */
internal class Loopback(
    private val realtime: Boolean = false,
    private val audioSink: AudioTrackSink? = null,
    private val plan: ((JSONObject) -> String)? = null,
) : AutoCloseable {
    private val greeted = AtomicBoolean(false)
    val received = CopyOnWriteArrayList<String>()
    val receivedImages = CopyOnWriteArrayList<Int>()
    @Volatile var userSpeech: String = "Open Clock"
    val label: String get() = requireNotNull(channel).label()
    private val gathered = CompletableDeferred<Unit>()
    private val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    @Volatile private var channel: DataChannel? = null
    private var closed = false
    private val peer = requireNotNull(
        factory.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            },
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
                }
                override fun onIceCandidate(candidate: IceCandidate) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                override fun onAddStream(stream: MediaStream) = Unit
                override fun onRemoveStream(stream: MediaStream) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onTrack(transceiver: RtpTransceiver) {
                    if (audioSink != null) (transceiver.receiver.track() as? AudioTrack)?.addSink(audioSink)
                }
                override fun onDataChannel(dataChannel: DataChannel) {
                    channel = dataChannel
                    fun greet() {
                        if (realtime && dataChannel.state() == DataChannel.State.OPEN && greeted.compareAndSet(false, true)) {
                            send("""{"type":"session.created"}""")
                        }
                    }
                    dataChannel.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() = greet()
                        override fun onMessage(buffer: DataChannel.Buffer) {
                            val bytes = ByteArray(buffer.data.remaining())
                            buffer.data.get(bytes)
                            val text = bytes.toString(Charsets.UTF_8)
                            send(if (realtime) reply(JSONObject(text)) else "echo:$text")
                        }
                    })
                    greet()
                }
            },
        ),
    ).apply {
        setAudioRecording(false)
        setAudioPlayout(audioSink != null)
    }

    private fun reply(event: JSONObject): String {
        val type = event.getString("type")
        received += type
        return when (type) {
            "session.update" -> JSONObject().put("type", "session.updated").put("session", event.getJSONObject("session")).toString()
            "response.cancel", "output_audio_buffer.clear" -> """{"type":"output_audio_buffer.cleared"}"""
            "input_audio_buffer.clear" -> """{"type":"input_audio_buffer.cleared"}"""
            "input_audio_buffer.commit" -> """{"type":"input_audio_buffer.committed","item_id":"speech"}"""
            "response.create" -> {
                val request = event.getJSONObject("response")
                val input = request.getJSONArray("input").getJSONObject(0)
                val image = input.optJSONArray("content")?.optJSONObject(1)
                if (image?.optString("type") == "input_image") {
                    val jpeg = android.util.Base64.decode(image.getString("image_url").substringAfter("base64,"), android.util.Base64.DEFAULT)
                    val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    if (bitmap != null) {
                        receivedImages += bitmap.height
                        bitmap.recycle()
                    }
                }
                val text = if (input.optString("type") == "item_reference") userSpeech
                else if (plan != null) plan(JSONObject(input.getJSONArray("content").getJSONObject(0).getString("text")))
                else """{"type":"tap","target_id":"e3"}"""
                val item = if (request.has("tools")) {
                    JSONObject().put("type", "function_call").put("status", "completed")
                        .put("name", request.getJSONObject("tool_choice").getString("name"))
                        .put("arguments", text)
                } else {
                    val part = JSONObject().put("type", "output_text").put("text", text)
                    JSONObject().put("type", "message").put("role", "assistant")
                        .put("content", JSONArray().put(part))
                }
                val response = JSONObject().put("id", "resp-" + received.size)
                    .put("status", "completed").put("metadata", request.getJSONObject("metadata"))
                    .put("output", JSONArray().put(item))
                JSONObject().put("type", "response.done").put("response", response).toString()
            }
            else -> """{"type":"error"}"""
        }
    }

    suspend fun receivedAudioBytes(): Long {
        val bytes = CompletableDeferred<Long>()
        peer.getStats { report ->
            val inbound = report.statsMap.values.firstOrNull {
                it.type == "inbound-rtp" && it.members["kind"] == "audio"
            }
            bytes.complete((inbound?.members?.get("bytesReceived") as? Number)?.toLong() ?: 0L)
        }
        return bytes.await()
    }

    suspend fun answer(offer: String): String = withContext(Dispatchers.Main) {
        awaitSdp { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val answer = requireNotNull(awaitSdp { peer.createAnswer(it, MediaConstraints()) }.description)
        awaitSdp { peer.setLocalDescription(it, answer) }
        withTimeout(10_000) { gathered.await() }
        requireNotNull(peer.localDescription).description
    }

    private data class SdpResult(val description: SessionDescription?)

    private suspend fun awaitSdp(start: (SdpObserver) -> Unit): SdpResult {
        val result = CompletableDeferred<SdpResult>()
        start(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) { result.complete(SdpResult(description)) }
            override fun onSetSuccess() { result.complete(SdpResult(null)) }
            override fun onCreateFailure(message: String) { result.completeExceptionally(AssertionError(message)) }
            override fun onSetFailure(message: String) { result.completeExceptionally(AssertionError(message)) }
        })
        return withTimeout(10_000) { result.await() }
    }

    fun send(message: String): Boolean = requireNotNull(channel).send(
        DataChannel.Buffer(ByteBuffer.wrap(message.toByteArray(Charsets.UTF_8)), false),
    )

    override fun close() {
        if (closed) return
        closed = true
        channel?.unregisterObserver()
        channel?.close()
        channel?.dispose()
        peer.dispose()
        factory.dispose()
    }
}
