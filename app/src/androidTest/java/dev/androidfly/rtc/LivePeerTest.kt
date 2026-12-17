package dev.androidfly.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.MainActivity
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioProcessingOptions
import org.webrtc.audio.JavaAudioDeviceModule

/** Native audio tests use an isolated muted emulator and replace every captured sample. */
@RunWith(AndroidJUnit4::class)
class LivePeerTest {
    private fun audioSection(sdp: String) = sdp.substringAfter("m=audio ").substringBefore("\r\nm=")

    @Test fun receiveOnlyOfferRequiresExplicitPlayoutAndHasNoMicrophoneTrack() = runBlocking {
        val client = AndroidRealtimePeer(ApplicationProvider.getApplicationContext())
        try {
            withContext(Dispatchers.Main) { client.playout(true) }
            val offer = client.offer(false)
            assertTrue(audioSection(offer).contains("a=recvonly"))
            assertFalse(offer.contains("androidfly-microphone"))
            withContext(Dispatchers.Main) { client.playout(false) }
        } finally {
            withContext(Dispatchers.Main) { client.close() }
        }
    }

    @Test fun dedicatedOwnerNegotiatesAndClosesWithoutUsingMainForPeerOperations() = runBlocking {
        val ownerThread = HandlerThread("AndroidFly peer test").apply { start() }
        val owner = Handler(ownerThread.looper)
        val dispatcher = owner.asCoroutineDispatcher()
        val client = AndroidRealtimePeer(ApplicationProvider.getApplicationContext(), owner = owner)
        var remote: Loopback? = null
        try {
            assertTrue(runCatching { client.playout(false) }.exceptionOrNull() is IllegalStateException)
            val offer = client.offer(false)
            val other = withContext(Dispatchers.Main) { Loopback() }
            remote = other
            client.connect(other.answer(offer))
            withContext(dispatcher) {
                assertEquals(owner.looper, Looper.myLooper())
                assertTrue(owner.looper != Looper.getMainLooper())
                client.microphone(false)
                client.playout(false)
                assertTrue(client.send("dedicated owner"))
            }
            assertEquals("echo:dedicated owner", withTimeout(10_000) { client.events.receive() })
            withContext(dispatcher) { client.close() }
            assertTrue(client.events.receiveCatching().isClosed)
        } finally {
            withContext(dispatcher) { client.close() }
            withContext(Dispatchers.Main) { remote?.close() }
            ownerThread.quitSafely()
            ownerThread.join(2_000)
        }
        assertFalse(ownerThread.isAlive)
    }

    @Test fun closingDedicatedOwnerDuringConnectReleasesWaiter() = runBlocking {
        val ownerThread = HandlerThread("AndroidFly closing test").apply { start() }
        val owner = Handler(ownerThread.looper)
        val dispatcher = owner.asCoroutineDispatcher()
        val client = AndroidRealtimePeer(ApplicationProvider.getApplicationContext(), owner = owner)
        var remote: Loopback? = null
        try {
            val offer = client.offer(false)
            val other = withContext(Dispatchers.Main) { Loopback() }
            remote = other
            val answer = other.answer(offer)
            withContext(Dispatchers.Main) { other.close() }
            withContext(dispatcher) {
                val connecting = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { client.connect(answer) }
                }
                client.close()
                assertTrue(withTimeout(10_000) { connecting.await() }.exceptionOrNull() is IOException)
                assertFalse(client.send("after close"))
            }
        } finally {
            withContext(dispatcher) { client.close() }
            withContext(Dispatchers.Main) { remote?.close() }
            ownerThread.quitSafely()
            ownerThread.join(2_000)
        }
        assertFalse(ownerThread.isAlive)
    }

    @Test fun localOnsetRunsOnMainOnlyDuringAnActiveMicrophoneTurn() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val count = AtomicInteger()
        val onMain = AtomicBoolean(false)
        val detected = CompletableDeferred<Unit>()
        var sample = 0L
        val client = AndroidRealtimePeer(context) {
            setInputSampleRate(16_000)
            setAudioBufferCallback { buffer, _, channels, rate, _, timestamp ->
                buffer.clear()
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                while (buffer.remaining() >= channels * 2) {
                    val value = (900 * sin(2 * PI * 300 * sample++ / rate)).toInt().toShort()
                    repeat(channels) { buffer.putShort(value) }
                }
                buffer.rewind()
                timestamp
            }
        }
        var remote: Loopback? = null
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                withContext(Dispatchers.Main) {
                    client.detectSpeech {
                        onMain.set(Looper.myLooper() == Looper.getMainLooper())
                        count.incrementAndGet()
                        detected.complete(Unit)
                    }
                }
                val offer = client.offer(true)
                assertTrue(audioSection(offer).contains("a=sendrecv"))
                val other = withContext(Dispatchers.Main) { Loopback() }
                remote = other
                client.connect(other.answer(offer))
                delay(200)
                assertEquals(0, count.get())
                withContext(Dispatchers.Main) { client.microphone(true) }
                withTimeout(8_000) { detected.await() }
                assertTrue(onMain.get())
                assertEquals(1, count.get())
                withContext(Dispatchers.Main) { client.microphone(false) }
                delay(400)
                assertEquals(1, count.get())
            } finally {
                withContext(Dispatchers.Main) {
                    client.close()
                    remote?.close()
                }
            }
        }
    }

    @Test fun localOnsetRunsOnDedicatedOwnerAndStopsOnMuteAndClose() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val ownerThread = HandlerThread("AndroidFly speech test").apply { start() }
        val owner = Handler(ownerThread.looper)
        val dispatcher = owner.asCoroutineDispatcher()
        val count = AtomicInteger()
        val onOwner = AtomicBoolean(false)
        val detected = CompletableDeferred<Unit>()
        var sample = 0L
        val client = AndroidRealtimePeer(context, owner = owner) {
            setInputSampleRate(16_000)
            setAudioBufferCallback { buffer, _, channels, rate, _, timestamp ->
                buffer.clear()
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                while (buffer.remaining() >= channels * 2) {
                    val value = (900 * sin(2 * PI * 300 * sample++ / rate)).toInt().toShort()
                    repeat(channels) { buffer.putShort(value) }
                }
                buffer.rewind()
                timestamp
            }
        }
        var remote: Loopback? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                withContext(dispatcher) {
                    client.detectSpeech {
                        onOwner.set(Looper.myLooper() == owner.looper && Looper.myLooper() != Looper.getMainLooper())
                        count.incrementAndGet()
                        detected.complete(Unit)
                    }
                }
                val offer = client.offer(true)
                assertTrue(audioSection(offer).contains("a=sendrecv"))
                val other = withContext(Dispatchers.Main) { Loopback() }
                remote = other
                client.connect(other.answer(offer))
                delay(200)
                assertEquals(0, count.get())
                withContext(dispatcher) { client.microphone(true) }
                withTimeout(8_000) { detected.await() }
                assertTrue(onOwner.get())
                assertEquals(1, count.get())
                withContext(dispatcher) { client.microphone(false) }
                delay(400)
                assertEquals(1, count.get())
                withContext(dispatcher) { client.close() }
                delay(200)
                assertEquals(1, count.get())
            }
        } finally {
            withContext(dispatcher) { client.close() }
            withContext(Dispatchers.Main) { remote?.close() }
            ownerThread.quitSafely()
            ownerThread.join(2_000)
        }
        assertFalse(ownerThread.isAlive)
    }

    @Test fun remoteAudioReachesPlayoutOnlyAfterItIsEnabled() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val played = AtomicInteger()
        val client = AndroidRealtimePeer(context) {
            setPlaybackSamplesReadyCallback { samples ->
                if (samples.audioFormat == AudioFormat.ENCODING_PCM_16BIT) {
                    val bytes = samples.data
                    var offset = 0
                    while (offset + 1 < bytes.size) {
                        val value = ((bytes[offset].toInt() and 0xff) or
                            (bytes[offset + 1].toInt() shl 8)).toShort().toInt()
                        if (kotlin.math.abs(value) > 100) {
                            played.incrementAndGet()
                            break
                        }
                        offset += 2
                    }
                }
            }
        }
        var sender: ToneSender? = null
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                val offer = client.offer(true)
                val other = withContext(Dispatchers.Main) { ToneSender(context) }
                sender = other
                client.connect(other.answer(offer))
                delay(400)
                assertEquals(0, played.get())
                withContext(Dispatchers.Main) { client.playout(true) }
                withTimeout(8_000) {
                    while (played.get() < 5) delay(25)
                }
                withContext(Dispatchers.Main) { client.playout(false) }
                delay(250) // Allow a callback already in progress to finish.
                val stopped = played.get()
                delay(300)
                assertEquals(stopped, played.get())
            } finally {
                withContext(Dispatchers.Main) {
                    client.close()
                    sender?.close()
                }
            }
        }
    }

    /** A real local peer sends a synthetic tone. It never uses an external endpoint. */
    private class ToneSender(context: Context) : AutoCloseable {
        private val gathered = CompletableDeferred<Unit>()
        private val scheduler = Executors.newSingleThreadScheduledExecutor()
        private var sample = 0L
        private val module = JavaAudioDeviceModule.builder(context)
            .setScheduler(scheduler)
            .setEnableVolumeLogger(false)
            .setInputSampleRate(16_000)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioBufferCallback { buffer, _, channels, rate, _, timestamp ->
                buffer.clear()
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                while (buffer.remaining() >= channels * 2) {
                    val value = (4_000 * sin(2 * PI * 400 * sample++ / rate)).toInt().toShort()
                    repeat(channels) { buffer.putShort(value) }
                }
                buffer.rewind()
                timestamp
            }
            .createAudioDeviceModule()
        private val factory = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory()
        private val source: AudioSource = factory.createAudioSource(MediaConstraints())
        private val track: AudioTrack = factory.createAudioTrack("synthetic-tone", source).apply {
            setAudioProcessingOptions(AudioProcessingOptions.raw())
        }
        @Volatile private var channel: DataChannel? = null
        private val peer = requireNotNull(factory.createPeerConnection(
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
                override fun onDataChannel(dataChannel: DataChannel) { channel = dataChannel }
            },
        )).apply {
            setAudioPlayout(false)
            addTrack(track, listOf("test-tone"))
            setAudioRecording(true)
        }

        suspend fun answer(offer: String): String = withContext(Dispatchers.Main) {
            awaitSdp { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
            val description = requireNotNull(awaitSdp { peer.createAnswer(it, MediaConstraints()) })
            awaitSdp { peer.setLocalDescription(it, description) }
            withTimeout(10_000) { gathered.await() }
            requireNotNull(peer.localDescription).description
        }

        private suspend fun awaitSdp(start: (SdpObserver) -> Unit): SessionDescription? {
            val result = CompletableDeferred<SessionDescription?>()
            start(object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) { result.complete(description) }
                override fun onSetSuccess() { result.complete(null) }
                override fun onCreateFailure(error: String) { result.completeExceptionally(AssertionError(error)) }
                override fun onSetFailure(error: String) { result.completeExceptionally(AssertionError(error)) }
            })
            return withTimeout(10_000) { result.await() }
        }

        override fun close() {
            channel?.close()
            channel?.dispose()
            peer.dispose()
            track.dispose()
            source.dispose()
            factory.dispose()
            module.release()
            scheduler.shutdownNow()
        }
    }
}
