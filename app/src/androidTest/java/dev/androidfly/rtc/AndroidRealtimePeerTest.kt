package dev.androidfly.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.MainActivity
import dev.androidfly.engine.Action
import dev.androidfly.engine.Box
import dev.androidfly.engine.Decision
import dev.androidfly.engine.Element
import dev.androidfly.engine.ModelRequest
import dev.androidfly.engine.Screen
import dev.androidfly.engine.model.ScreenPlanner
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.RealtimeSession
import dev.androidfly.engine.realtime.SignalResult
import dev.androidfly.engine.realtime.Signaling
import dev.androidfly.engine.realtime.TextReply
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidRealtimePeerTest {
    @Test
    fun negotiatesAndExchangesOrderedTextWithoutMicrophone() = runBlocking {
        val client = AndroidRealtimePeer(ApplicationProvider.getApplicationContext())
        var remote: Loopback? = null
        try {
            val offer = client.offer(false)
            assertTrue(offer.contains("m=audio "))
            assertTrue(offer.contains("m=application "))
            assertTrue(!offer.contains("androidfly-microphone"))
            val other = withContext(Dispatchers.Main) { Loopback() }
            remote = other
            val answer = other.answer(offer)
            client.connect(answer)
            withContext(Dispatchers.Main) {
                client.microphone(false)
                assertTrue(runCatching { client.microphone(true) }.exceptionOrNull() is IOException)
                assertTrue(client.send("first: 你好"))
                assertTrue(client.send("second"))
                assertTrue(!client.send("x".repeat(128 * 1024 + 1)))
            }
            assertEquals("echo:first: 你好", withTimeout(10_000) { client.events.receive() })
            assertEquals("echo:second", withTimeout(10_000) { client.events.receive() })
            assertTrue(withContext(Dispatchers.Main) { other.send("x".repeat(128 * 1024 + 1)) })
            val failure = withTimeout(10_000) { client.events.receiveCatching().exceptionOrNull() }
            assertTrue(failure is IOException)
        } finally {
            withContext(Dispatchers.Main) {
                client.close()
                remote?.close()
            }
        }
    }

    @Test
    fun voiceOfferNegotiatesTheMutedTrackAndCaptureOnlyRunsWhileListening() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val frames = AtomicInteger()
        val context = ApplicationProvider.getApplicationContext<Context>()
        ActivityScenario.launch(MainActivity::class.java).use {
            withContext(Dispatchers.Main) {
                val client = AndroidRealtimePeer(context) {
                    setAudioBufferCallback { _, _, _, _, _, timestamp ->
                        frames.incrementAndGet()
                        timestamp
                    }
                }
                var remote: Loopback? = null
                try {
                    val offer = client.offer(true)
                    assertTrue(offer.contains("msid:androidfly-voice androidfly-microphone"))
                    assertTrue(runCatching { client.microphone(true) }.exceptionOrNull() is IOException)
                    val other = Loopback()
                    remote = other
                    client.connect(other.answer(offer))
                    delay(350)
                    assertEquals(0, frames.get())
                    client.microphone(true)
                    withTimeout(8_000) { while (frames.get() < 10) delay(40) }
                    client.microphone(false)
                    val stoppedAt = frames.get()
                    delay(350)
                    assertEquals(stoppedAt, frames.get())
                    assertTrue(client.send("continue planning"))
                    assertEquals("echo:continue planning", withTimeout(5_000) { client.events.receive() })
                } finally {
                    client.close()
                    remote?.close()
                }
            }
        }
    }

    @Test
    fun closingDuringConnectReleasesTheWaiter() = runBlocking {
        val client = AndroidRealtimePeer(ApplicationProvider.getApplicationContext())
        var remote: Loopback? = null
        try {
            // A voice-capable offer still does not turn the microphone on.
            val offer = client.offer(true)
            val other = withContext(Dispatchers.Main) { Loopback() }
            remote = other
            val answer = other.answer(offer)
            withContext(Dispatchers.Main) {
                other.close()
                val connecting = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { client.connect(answer) }
                }
                client.close()
                assertTrue(connecting.await().exceptionOrNull() is IOException)
                assertTrue(runCatching { client.connect(answer) }.exceptionOrNull() is IOException)
            }
        } finally {
            withContext(Dispatchers.Main) {
                client.close()
                remote?.close()
            }
        }
    }

    @Test
    fun bothProvidersUseTheirOwnChannelAndReturnGroundedActions() = runBlocking {
        val profiles = listOf(
            RealtimeProfile(token = "ek_fixture"),
            RealtimeProfile(Provider.CUSTOM, "https://test.invalid/rtc", "local-fixture", dataChannel = "custom-events"),
        )
        for (profile in profiles) {
            withFixture(profile) { session, remote ->
                assertNull(session.checkConnection())
                val button = Element(3, listOf("Stopwatch"), Box(1, 1, 10, 10), clickable = true)
                val request = ModelRequest("Tap Stopwatch", Screen("clock", listOf(button)), emptyList(), emptyList())
                assertEquals(Decision.Act(Action.Tap(button)), ScreenPlanner(session::propose).next(request))
                assertEquals(profile.dataChannel, remote().label)
                assertEquals(listOf("session.update", "response.create"), remote().received)
            }
        }
    }

    @Test
    fun mutedEmulatorSendsAudioThenReusesTheConnectionForText() = runBlocking {
        // Run only on a dedicated emulator started with -no-audio and an explicit developer opt-in.
        assumeTrue(InstrumentationRegistry.getArguments().getString("testMutedMicrophone") == "true")
        assumeTrue(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        ActivityScenario.launch(MainActivity::class.java).use {
            withFixture(RealtimeProfile(token = "ek_fixture")) { session, remote ->
                assertNull(session.startVoice())
                withTimeout(8_000) {
                    while (remote().receivedAudioBytes() == 0L) delay(100)
                }
                assertEquals(TextReply.Content("Open Clock"), session.finishVoice())
                assertTrue(session.complete("Test", "Tap Stopwatch") is TextReply.Content)
                assertEquals(listOf("session.update", "input_audio_buffer.clear", "input_audio_buffer.commit",
                    "response.create", "response.create"), remote().received)
            }
        }
    }

    private suspend fun withFixture(
        profile: RealtimeProfile,
        block: suspend (RealtimeSession, () -> Loopback) -> Unit,
    ) = withContext(Dispatchers.Main) {
        var remote: Loopback? = null
        val signaling = Signaling { chosen, offer ->
            assertEquals(profile, chosen)
            val fixture = Loopback(realtime = true)
            remote = fixture
            SignalResult.Answer(fixture.answer(offer))
        }
        val session = RealtimeSession(profile, signaling, {
            AndroidRealtimePeer(ApplicationProvider.getApplicationContext(), profile.dataChannel)
        })
        try {
            withTimeout(30_000) { block(session) { requireNotNull(remote) } }
        } finally {
            session.close()
            remote?.close()
        }
    }
}
