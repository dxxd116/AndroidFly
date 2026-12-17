package dev.androidfly.live

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.androidfly.engine.live.LiveDecision
import dev.androidfly.engine.live.LiveModel
import dev.androidfly.engine.live.LiveAppChoice
import dev.androidfly.engine.live.LiveAppRequest
import dev.androidfly.engine.live.LiveObservation
import dev.androidfly.engine.live.SpeechSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveMediaThreadsTest {
    @Test fun blockedVideoDoesNotDelaySpeechAndShutdownDrainsThePeerClose() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val media = LiveMediaThreads()
        val speech = media.speech.looper.thread
        val video = media.video.looper.thread
        val main = Looper.getMainLooper().thread
        val entered = CompletableDeferred<Thread>()
        val release = CountDownLatch(1)
        val delivered = CompletableDeferred<Thread>()
        val interrupted = CompletableDeferred<Thread>()
        val closed = CompletableDeferred<Thread>()
        val model = media.model(owner) {
            assertSame(speech, Thread.currentThread())
            object : LiveModel {
                lateinit var forward: (SpeechSignal) -> Unit
                override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) { forward = onSpeech }
                override fun listen(enabled: Boolean) {
                    assertSame(speech, Thread.currentThread())
                    if (enabled) forward(SpeechSignal.Started)
                }
                override fun interrupt() { interrupted.complete(Thread.currentThread()) }
                override suspend fun transcribe(itemId: String): String {
                    assertSame(speech, Thread.currentThread())
                    return itemId
                }
                override suspend fun chooseApp(input: LiveAppRequest): LiveAppChoice {
                    assertSame(speech, Thread.currentThread())
                    return LiveAppChoice.Ask(input.goal)
                }
                override suspend fun decide(input: LiveObservation): LiveDecision = error("No screen expected")
                override suspend fun speak(message: String) = error("No reply expected")
                override fun close() { closed.complete(Thread.currentThread()) }
            }
        }
        try {
            assertNotSame(speech, video)
            assertNotSame(speech, main)
            assertNotSame(video, main)
            media.video.post {
                entered.complete(Thread.currentThread())
                release.await(10, TimeUnit.SECONDS)
            }
            withTimeout(4_000) {
                assertSame(video, entered.await())
                withContext(Dispatchers.Main) {
                    model.connect { if (it == SpeechSignal.Started) delivered.complete(Thread.currentThread()) }
                    model.listen(true)
                    assertSame(main, delivered.await())
                    model.interrupt()
                    assertSame(speech, interrupted.await())
                    assertEquals("next-turn", model.transcribe("next-turn"))
                    assertEquals(LiveAppChoice.Ask("Which one?"), model.chooseApp(LiveAppRequest("Which one?", emptyList())))
                }
                assertEquals(1L, release.count)
            }
        } finally {
            withContext(Dispatchers.Main) {
                model.close()
                owner.cancel()
                media.close()
            }
            release.countDown()
            speech.join(3_000)
            video.join(3_000)
        }
        assertTrue(closed.isCompleted)
        assertSame(speech, closed.await())
        assertFalse(speech.isAlive)
        assertFalse(video.isAlive)
    }
}
