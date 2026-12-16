package dev.androidfly.rtc

import android.content.Context
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.MainActivity
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.RealtimeSession
import dev.androidfly.engine.realtime.SignalResult
import dev.androidfly.engine.realtime.Signaling
import dev.androidfly.engine.realtime.TextReply
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.webrtc.AudioTrackSink

/** Exercises the actual capture callback, codec, SRTP and decoder on two native peers.
 * Requires an isolated, muted emulator. No device audio is sent off the emulator. */
class SyntheticAudioTest {
    @Test fun decodesNonSilentAudioAtTheReceivingPeer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val supplied = args.getString("voiceFixture") == "pcm"
        val input = if (supplied) {
            File(ctx.cacheDir, "test-command.pcm").readBytes().also { require(it.size in 3200..160000) }
        } else {
            val signal = ByteBuffer.allocate(32_000).order(ByteOrder.LITTLE_ENDIAN)
            repeat(16_000) { i ->
                val t = i / 16_000.0
                signal.putShort((10_000 * sin(2 * PI * (220 + 330 * t) * t)).toInt().toShort())
            }
            signal.array()
        }
        val decoded = ByteArrayOutputStream()
        val receivedRate = AtomicInteger()
        val sent = CompletableDeferred<Unit>()
        var offset = 0
        val sink = AudioTrackSink { buffer, bits, rate, channels, frames, _ ->
            if (rate >= 16_000 && bits == 16 && channels == 1 && decoded.size() < 960_000) {
                receivedRate.set(rate)
                val bytes = ByteArray(frames * 2)
                buffer.get(bytes)
                decoded.write(bytes)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            withContext(Dispatchers.Main) {
                val profile = RealtimeProfile(Provider.CUSTOM, "https://localhost/rtc", "local-test")
                var other: Loopback? = null
                val signaling = Signaling { _, sdp ->
                    val remote = Loopback(realtime = true, audioSink = sink)
                    other = remote
                    SignalResult.Answer(remote.answer(sdp))
                }
                val session = RealtimeSession(profile, signaling, {
                    AndroidRealtimePeer(ctx, profile.dataChannel) {
                        setInputSampleRate(16_000)
                        setAudioBufferCallback { buffer, _, _, _, _, timestamp ->
                            // Replace every microphone frame, including trailing silence.
                            buffer.clear()
                            val count = minOf(buffer.remaining(), input.size - offset)
                            buffer.put(input, offset, count)
                            offset += count
                            while (buffer.hasRemaining()) buffer.put(0.toByte())
                            buffer.rewind()
                            if (offset == input.size) sent.complete(Unit)
                            timestamp
                        }
                    }
                })
                try {
                    assertNull(session.startVoice())
                    withTimeout(12_000) { sent.await() }
                    delay(400)
                    assertTrue(session.finishVoice() is TextReply.Content)
                } finally {
                    session.close()
                    other?.close()
                }
            }
        }
        val pcm = decoded.toByteArray()
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val rate = receivedRate.get()
        assertTrue("No decoded audio was received", rate > 0 && samples.remaining() >= rate / 2)
        var audible = 0
        while (samples.hasRemaining()) if (abs(samples.get().toInt()) > 500) audible++
        assertTrue("The receiving peer decoded silence", audible > rate / 50)
        if (supplied) File(ctx.cacheDir, "test-decoded-$rate.pcm").writeBytes(pcm)
        assertEquals(input.size, offset)
    }
}
