package dev.androidfly.voice

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceInputTest {
    private val backend = FakeBackend()
    private val dispatcher = FakeDispatcher()
    private val updates = mutableListOf<VoiceState>()
    private val input = VoiceInput(backend, dispatcher, updates::add)

    @Test
    fun missingServiceIsReportedWithoutStarting() {
        backend.onDeviceAvailable = false
        backend.defaultAvailable = false

        input.start()

        assertTrue((updates.last() as VoiceState.Error).message.contains("Install or enable"))
        assertTrue(backend.sessions.isEmpty())
    }

    @Test
    fun choosesOnDeviceAndPassesRequestedLanguageOrSystemDefault() {
        input.start("en-US")
        val english = backend.sessions.last()
        assertTrue(english.onDevice)
        assertEquals("en-US", english.languageTag)

        input.start("zh-CN")
        val chinese = backend.sessions.last()
        assertTrue(chinese.onDevice)
        assertEquals("zh-CN", chinese.languageTag)
        assertEquals(1, english.cancelCount)
        assertEquals(1, english.destroyCount)

        backend.onDeviceAvailable = false
        input.start()
        val system = backend.sessions.last()
        assertFalse(system.onDevice)
        assertEquals(null, system.languageTag)
        assertEquals(1, system.startCount)
    }

    @Test
    fun partialLevelsAndFinalResultAreDeliveredForReview() {
        input.start()
        val session = backend.sessions.last()

        session.listener.onReady()
        session.listener.onPartial("open settings")
        session.listener.onLevel(4f)
        assertEquals(VoiceState.Listening("open settings", 0.5f), updates.last())
        session.listener.onLevel(100f)
        assertEquals(1f, (updates.last() as VoiceState.Listening).level, 0.001f)
        session.listener.onLevel(Float.NaN)
        assertEquals(0f, (updates.last() as VoiceState.Listening).level, 0.001f)

        session.listener.onResult("Open Settings")
        assertEquals(VoiceState.Result("Open Settings"), updates.last())
        assertEquals(1, session.destroyCount)
        assertEquals(0, session.cancelCount)
        session.listener.onPartial("late partial")
        session.listener.onError(SpeechRecognizer.ERROR_NETWORK)
        assertEquals(VoiceState.Result("Open Settings"), updates.last())
    }

    @Test
    fun finishWaitsForFinalResultAndIsIdempotent() {
        input.start()
        val session = backend.sessions.last()
        session.listener.onPartial("open")

        input.finish()
        input.finish()
        assertEquals(1, session.stopCount)
        assertEquals(VoiceState.Processing, updates.last())
        session.listener.onPartial("open camera")
        assertEquals(VoiceState.Processing, updates.last())
        session.listener.onResult("Open Camera")

        assertEquals(VoiceState.Result("Open Camera"), updates.last())
        assertEquals(1, session.destroyCount)
        dispatcher.advanceBy(30_000)
        assertEquals(VoiceState.Result("Open Camera"), updates.last())
    }

    @Test
    fun automaticStopWaitsForReviewAndIgnoresLateLevels() {
        input.start()
        val session = backend.sessions.last()
        session.listener.onSpeechEnd()
        session.listener.onLevel(4f)
        session.listener.onPartial("late")
        assertEquals(VoiceState.Processing, updates.last())
        input.finish()
        assertEquals(0, session.stopCount)
        session.listener.onResult("打开时钟")
        assertEquals(VoiceState.Result("打开时钟"), updates.last())
    }

    @Test
    fun finishFromTheFirstListeningUpdateDoesNotStartAfterStop() {
        lateinit var reentrantInput: VoiceInput
        reentrantInput = VoiceInput(backend, dispatcher) { state ->
            if (state is VoiceState.Listening) reentrantInput.finish()
        }

        reentrantInput.start()

        assertEquals(listOf("start", "stop"), backend.sessions.last().events)
    }

    @Test
    fun cancelAndDestroyDiscardLateCallbacks() {
        input.start()
        val first = backend.sessions.last()
        first.listener.onPartial("private words")
        input.cancel()
        assertEquals(VoiceState.Idle, updates.last())
        assertEquals(1, first.cancelCount)
        assertEquals(1, first.destroyCount)

        input.start("zh-CN")
        val second = backend.sessions.last()
        first.listener.onResult("stale result")
        assertEquals(VoiceState.Listening(), updates.last())
        input.destroy()
        val count = updates.size
        second.listener.onResult("too late")
        input.start()
        input.cancel()
        dispatcher.advanceBy(30_000)
        assertEquals(count, updates.size)
        assertEquals(1, second.cancelCount)
        assertEquals(1, second.destroyCount)
        assertEquals(2, backend.sessions.size)
    }

    @Test
    fun unsupportedOnDeviceLanguageFallsBackBeforeSpeech() {
        input.start("zh-CN")
        val offline = backend.sessions.last()
        offline.listener.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)

        val system = backend.sessions.last()
        assertEquals(2, backend.sessions.size)
        assertEquals(1, offline.destroyCount)
        assertFalse(system.onDevice)
        assertEquals("zh-CN", system.languageTag)
        offline.listener.onResult("stale")
        assertEquals(VoiceState.Listening(), updates.last())
        system.listener.onResult("打开设置")
        assertEquals(VoiceState.Result("打开设置"), updates.last())
    }

    @Test
    fun unsupportedOnDeviceLanguageAfterSpeechAsksForAnotherAttempt() {
        input.start("en-US")
        val offline = backend.sessions.last()
        offline.listener.onSpeechStart()
        offline.listener.onError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)

        assertTrue((updates.last() as VoiceState.Error).message.contains("Tap the microphone"))
        assertEquals(1, backend.sessions.size)
        input.start("en-US")
        assertFalse(backend.sessions.last().onDevice)
    }

    @Test
    fun noSpeechAndPermissionErrorsAreActionable() {
        input.start()
        backend.sessions.last().listener.onResult("  ")
        assertTrue((updates.last() as VoiceState.Error).message.contains("No speech"))

        input.start()
        backend.sessions.last().listener.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        assertTrue((updates.last() as VoiceState.Error).message.contains("Microphone permission"))
    }

    @Test
    fun startupAndFinalTimeoutsReleaseTheServiceAndIgnoreLateResults() {
        input.start()
        val startup = backend.sessions.last()
        dispatcher.advanceBy(15_000)
        assertTrue((updates.last() as VoiceState.Error).message.contains("didn't start"))
        assertEquals(1, startup.cancelCount)
        assertEquals(1, startup.destroyCount)

        input.start()
        val finishing = backend.sessions.last()
        finishing.listener.onReady()
        dispatcher.advanceBy(30_000)
        assertEquals(VoiceState.Listening(), updates.last())
        input.finish()
        dispatcher.advanceBy(15_000)
        assertTrue((updates.last() as VoiceState.Error).message.contains("took too long"))
        assertEquals(1, finishing.cancelCount)
        assertEquals(1, finishing.destroyCount)
        finishing.listener.onResult("late")
        assertTrue(updates.last() is VoiceState.Error)
    }

    @Test
    fun unavailableOnDeviceFactoryAndSynchronousPermissionFailureAreHandled() {
        backend.onDeviceCreationUnsupported = true
        input.start()
        assertEquals(1, backend.sessions.size)
        assertFalse(backend.sessions.last().onDevice)

        backend.failStartPermission = true
        input.start()
        assertTrue((updates.last() as VoiceState.Error).message.contains("Microphone permission"))
        assertEquals(1, backend.sessions.last().destroyCount)
    }

    private class FakeBackend : VoiceBackend {
        var onDeviceAvailable = true
        var defaultAvailable = true
        var onDeviceCreationUnsupported = false
        var failStartPermission = false
        val sessions = mutableListOf<FakeSession>()

        override fun isOnDeviceAvailable() = onDeviceAvailable
        override fun isDefaultAvailable() = defaultAvailable

        override fun create(onDevice: Boolean, listener: VoiceListener): VoiceSession {
            if (onDevice && onDeviceCreationUnsupported) throw UnsupportedOperationException()
            return FakeSession(onDevice, listener, failStartPermission).also { sessions.add(it) }
        }
    }

    private class FakeSession(
        val onDevice: Boolean,
        val listener: VoiceListener,
        private val failStartPermission: Boolean,
    ) : VoiceSession {
        var languageTag: String? = null
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        var destroyCount = 0
        val events = mutableListOf<String>()

        override fun start(languageTag: String?) {
            events.add("start")
            startCount++
            this.languageTag = languageTag
            if (failStartPermission) throw SecurityException()
        }

        override fun stop() {
            events.add("stop")
            stopCount++
        }
        override fun cancel() { cancelCount++ }
        override fun destroy() { destroyCount++ }
    }

    private class FakeDispatcher : VoiceDispatcher {
        private data class Task(val due: Long, val block: () -> Unit, var cancelled: Boolean = false)
        private var now = 0L
        private val tasks = mutableListOf<Task>()

        override fun dispatch(block: () -> Unit) = block()

        override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
            val task = Task(now + delayMs, block)
            tasks.add(task)
            return { task.cancelled = true }
        }

        fun advanceBy(delayMs: Long) {
            now += delayMs
            while (true) {
                val task = tasks.filter { it.due <= now }.minByOrNull { it.due } ?: return
                tasks.remove(task)
                if (!task.cancelled) task.block()
            }
        }
    }
}
