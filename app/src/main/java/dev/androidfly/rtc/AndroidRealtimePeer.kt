package dev.androidfly.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Handler
import android.os.Looper
import dev.androidfly.engine.realtime.OPENAI_CHANNEL
import dev.androidfly.engine.realtime.RealtimePeer
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioProcessingOptions
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * A single, non-trickle WebRTC session. Synchronous operations and the onset
 * listener run on [owner]. Suspend operations dispatch to the same looper.
 * Close the peer on that looper before shutting down a caller-owned handler.
 */
class AndroidRealtimePeer(
    context: Context,
    private val channelLabel: String = OPENAI_CHANNEL,
    private val owner: Handler = Handler(Looper.getMainLooper()),
    private val configureAudio: JavaAudioDeviceModule.Builder.() -> Unit = {},
) : RealtimePeer {
    private val context = context.applicationContext
    private val dispatcher = owner.asCoroutineDispatcher().immediate
    private val incoming = Channel<String>(EVENT_QUEUE_CAPACITY)
    override val events: ReceiveChannel<String> = incoming

    private enum class State { NEW, OFFERING, OFFERED, CONNECTING, OPEN, CLOSED }
    private var state = State.NEW
    private var closedReason: IOException? = null
    private var audioDevice: JavaAudioDeviceModule? = null
    private var audioScheduler: ScheduledExecutorService? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    @Volatile private var recording = false
    private var playbackRequested = false
    private var receiveAudioNegotiated = false
    private var speechOnset: (() -> Unit)? = null
    private var voiceOnset: VoiceOnset? = null
    private val recordingGeneration = AtomicLong()
    private var pendingSdp: CompletableDeferred<SdpResult>? = null
    private val gathered = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()
    private val callbackFailurePending = AtomicBoolean(false)

    private data class SdpResult(val description: SessionDescription?)

    override suspend fun offer(withMicrophone: Boolean): String = withContext(dispatcher) {
        if (state == State.CLOSED) throw closedReason ?: IOException("WebRTC peer closed")
        check(state == State.NEW) { "A peer can create only one offer" }
        state = State.OFFERING
        try {
            initialize(withMicrophone)
            val connection = peer ?: throw IOException("Could not create WebRTC peer")
            val offer = awaitSdp { connection.createOffer(it, MediaConstraints()) }.description
                ?: throw IOException("WebRTC did not create an offer")
            awaitSdp { connection.setLocalDescription(it, offer) }
            // This exchange has no trickle ICE. Include candidates gathered up to the bound.
            withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) { gathered.await() }
            if (state == State.CLOSED) throw IOException("WebRTC peer closed while creating offer")
            val sdp = connection.localDescription?.description
                ?: throw IOException("WebRTC did not set the local offer")
            state = State.OFFERED
            sdp
        } catch (error: CancellationException) {
            closeOnOwner(null)
            throw error
        } catch (error: Exception) {
            val failure = error as? IOException ?: IOException("Could not create WebRTC offer", error)
            closeOnOwner(failure)
            throw failure
        }
    }

    override suspend fun connect(answerSdp: String) = withContext(dispatcher) {
        if (state == State.CLOSED) throw closedReason ?: IOException("WebRTC peer closed")
        check(state == State.OFFERED) { "An offer must be created before connecting" }
        state = State.CONNECTING
        try {
            val connection = peer ?: throw IOException("WebRTC peer is closed")
            awaitSdp { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answerSdp)) }
            if (withTimeoutOrNull(CONNECT_TIMEOUT_MS) { opened.await(); true } != true) {
                throw IOException("Timed out waiting for the WebRTC data channel")
            }
            if (state == State.CLOSED) throw IOException("WebRTC peer closed while connecting")
            state = State.OPEN
        } catch (error: CancellationException) {
            closeOnOwner(null)
            throw error
        } catch (error: Exception) {
            val failure = error as? IOException ?: IOException("Could not connect WebRTC peer", error)
            closeOnOwner(failure)
            throw failure
        }
    }

    override fun send(message: String): Boolean {
        checkOwnerThread()
        val dataChannel = channel ?: return false
        if (state != State.OPEN || dataChannel.state() != DataChannel.State.OPEN) return false
        val bytes = message.toByteArray(Charsets.UTF_8)
        if (bytes.size > EVENT_SIZE_LIMIT_BYTES) return false
        return dataChannel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    override fun microphone(enabled: Boolean) {
        checkOwnerThread()
        if (!enabled) {
            stopMicrophone()
            return
        }
        if (recording) return
        val track = audioTrack ?: throw IOException("Microphone was not enabled for this session")
        val connection = peer ?: throw IOException("WebRTC peer is closed")
        if (state != State.OPEN) throw IOException("WebRTC is not connected")
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Microphone permission is required")
        }
        if (!track.setEnabled(true)) throw IOException("Could not enable the microphone track")
        voiceOnset?.reset()
        recordingGeneration.incrementAndGet()
        recording = true
        connection.setAudioRecording(true)
    }

    /**
     * Receive audio is negotiated by voice offers. Playback stays off unless requested.
     * Calling this before the offer also permits receive-only audio for a text session.
     */
    fun playout(enabled: Boolean) {
        checkOwnerThread()
        if (state == State.CLOSED) {
            if (enabled) throw IOException("WebRTC peer is closed")
            return
        }
        if (enabled && state != State.NEW && !receiveAudioNegotiated) {
            throw IOException("This WebRTC offer did not negotiate audio playback")
        }
        playbackRequested = enabled
        peer?.setAudioPlayout(enabled)
    }

    /**
     * Install an optional, local microphone-onset hint before creating the offer.
     * The listener runs on the owner thread and is never called after mute or close.
     * Server voice activity detection remains responsible for recognizing a speech turn.
     */
    fun detectSpeech(onset: (() -> Unit)?) {
        checkOwnerThread()
        check(state == State.NEW) { "Set the speech listener before creating the offer" }
        speechOnset = onset
        voiceOnset = if (onset == null) null else VoiceOnset()
    }

    override fun close() {
        checkOwnerThread()
        closeOnOwner(null)
    }

    private fun initialize(withMicrophone: Boolean) {
        synchronized(AndroidRealtimePeer::class.java) {
            if (!initialized) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
                )
                initialized = true
            }
        }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        audioScheduler = scheduler
        val builder = JavaAudioDeviceModule.builder(context)
        if (voiceOnset != null) builder.setSamplesReadyCallback(::onMicrophoneSamples)
        val module = builder
            .apply(configureAudio)
            .setScheduler(scheduler)
            .setEnableVolumeLogger(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(message: String) = audioFailure(message)
                override fun onWebRtcAudioRecordStartError(
                    code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    message: String,
                ) = audioFailure(message)
                override fun onWebRtcAudioRecordError(message: String) = audioFailure(message)
            })
            .createAudioDeviceModule()
        audioDevice = module
        val peerFactory = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        factory = peerFactory
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val connection = peerFactory.createPeerConnection(config, object : PeerConnection.Observer {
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
            override fun onDataChannel(dataChannel: DataChannel) {
                // We create the only channel; discard any independently opened remote channel.
                owner.post { dataChannel.close(); dataChannel.dispose() }
            }
            override fun onRenegotiationNeeded() = Unit
            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                if (state == PeerConnection.PeerConnectionState.FAILED ||
                    state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    state == PeerConnection.PeerConnectionState.CLOSED
                ) {
                    failFromCallback("WebRTC connection ${state.name.lowercase()}")
                }
            }
        }) ?: throw IOException("Could not create WebRTC peer")
        peer = connection
        connection.setAudioRecording(false)
        connection.setAudioPlayout(playbackRequested)
        receiveAudioNegotiated = withMicrophone || playbackRequested
        if (withMicrophone) {
            // Advertise the actual stream before creating the non-renegotiated SDP offer.
            // Both the track and the recorder stay off until the provider clears its buffer.
            val source = peerFactory.createAudioSource(MediaConstraints())
                ?: throw IOException("Could not create microphone source")
            audioSource = source
            val track = peerFactory.createAudioTrack("androidfly-microphone", source)
                ?: throw IOException("Could not create microphone track")
            audioTrack = track
            if (voiceOnset != null || playbackRequested) {
                // The platform effect is used when available; WebRTC otherwise uses its
                // communication processing. Local samples can precede software AEC.
                track.setAudioProcessingOptions(AudioProcessingOptions.communication())
            }
            if (!track.setEnabled(false)) throw IOException("Could not mute the microphone track")
            connection.addTransceiver(
                track,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                    listOf("androidfly-voice"),
                ),
            )
        } else {
            // A connection check or a typed instruction never attaches an input source.
            connection.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(
                    if (playbackRequested) RtpTransceiver.RtpTransceiverDirection.RECV_ONLY
                    else RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                ),
            )
        }
        val dataChannel = connection.createDataChannel(channelLabel, DataChannel.Init().apply { ordered = true })
            ?: throw IOException("Could not create WebRTC data channel")
        channel = dataChannel
        dataChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                owner.post {
                    if (state == State.CLOSED) return@post
                    when (dataChannel.state()) {
                        DataChannel.State.OPEN -> opened.complete(Unit)
                        DataChannel.State.CLOSED -> closeOnOwner(IOException("WebRTC data channel closed"))
                        else -> Unit
                    }
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) {
                    failFromCallback("WebRTC received a binary event")
                    return
                }
                if (buffer.data.remaining() > EVENT_SIZE_LIMIT_BYTES) {
                    failFromCallback("WebRTC event exceeded the size limit")
                    return
                }
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val message = bytes.toString(Charsets.UTF_8)
                if (incoming.trySend(message).isFailure) failFromCallback("WebRTC event queue is full")
            }
        })
    }

    private suspend fun awaitSdp(start: (SdpObserver) -> Unit): SdpResult {
        val result = CompletableDeferred<SdpResult>()
        pendingSdp = result
        try {
            start(object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) { result.complete(SdpResult(description)) }
                override fun onSetSuccess() { result.complete(SdpResult(null)) }
                override fun onCreateFailure(message: String) { result.completeExceptionally(IOException("WebRTC SDP: $message")) }
                override fun onSetFailure(message: String) { result.completeExceptionally(IOException("WebRTC SDP: $message")) }
            })
            return withTimeoutOrNull(SDP_TIMEOUT_MS) { result.await() }
                ?: throw IOException("Timed out waiting for WebRTC SDP")
        } finally {
            if (pendingSdp === result) pendingSdp = null
        }
    }

    private fun audioFailure(message: String) {
        owner.post {
            if (state != State.CLOSED && recording) {
                closeOnOwner(IOException("Microphone failed: $message"))
            }
        }
    }

    private fun onMicrophoneSamples(samples: JavaAudioDeviceModule.AudioSamples) {
        if (!recording || samples.audioFormat != AudioFormat.ENCODING_PCM_16BIT) return
        val detector = voiceOnset ?: return
        val generation = recordingGeneration.get()
        if (!detector.accept(samples.data, samples.sampleRate, samples.channelCount)) return
        owner.post {
            if (recording && state == State.OPEN && recordingGeneration.get() == generation) {
                speechOnset?.invoke()
            }
        }
    }

    private fun failFromCallback(message: String) {
        // PeerConnection.dispose must run after the native callback has returned.
        if (callbackFailurePending.compareAndSet(false, true)) {
            owner.post { if (state != State.CLOSED) closeOnOwner(IOException(message)) }
        }
    }

    private fun stopMicrophone() {
        if (!recording) return
        recording = false
        recordingGeneration.incrementAndGet()
        voiceOnset?.reset()
        audioTrack?.setEnabled(false)
        peer?.setAudioRecording(false)
    }

    private fun closeOnOwner(reason: IOException?) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        val closed = reason ?: IOException("WebRTC peer closed")
        closedReason = closed
        pendingSdp?.completeExceptionally(closed)
        gathered.completeExceptionally(closed)
        opened.completeExceptionally(closed)
        incoming.close(reason)
        stopMicrophone()
        speechOnset = null
        voiceOnset = null
        peer?.setAudioPlayout(false)
        channel?.unregisterObserver()
        channel?.close()
        channel?.dispose()
        channel = null
        peer?.dispose()
        peer = null
        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
        factory?.dispose()
        factory = null
        audioDevice?.release()
        audioDevice = null
        audioScheduler?.shutdownNow()
        audioScheduler = null
    }

    private fun checkOwnerThread() {
        check(Looper.myLooper() == owner.looper) { "WebRTC peer operations must run on the owner thread" }
    }

    private companion object {
        const val SDP_TIMEOUT_MS = 10_000L
        const val ICE_GATHERING_TIMEOUT_MS = 5_000L
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val EVENT_QUEUE_CAPACITY = 256
        const val EVENT_SIZE_LIMIT_BYTES = 128 * 1024
        var initialized = false
    }
}
