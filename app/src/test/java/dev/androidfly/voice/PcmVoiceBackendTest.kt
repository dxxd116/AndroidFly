package dev.androidfly.voice

import android.speech.SpeechRecognizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmVoiceBackendTest {
    @Test
    fun finishConvertsPcmAndTranscribesAfterReleasingMicrophone() {
        val recorder = BlockingRecorder()
        val first = ShortArray(1_600) { 8_192 }.also {
            it[0] = Short.MIN_VALUE
            it[1] = Short.MAX_VALUE
        }
        recorder.offer(first)
        recorder.offer(ShortArray(1_600) { 8_192 })
        val dispatcher = TestDispatcher()
        var captured: FloatArray? = null
        var language: String? = null
        var closedDuringTranscription = false
        val listener = RecordingListener()
        val backend = PcmVoiceBackend(LocalTranscriber { samples, tag ->
            captured = samples.copyOf()
            language = tag
            closedDuringTranscription = recorder.closeCount.get() == 1
            "  Open camera  "
        }, { recorder }, dispatcher)
        val session = backend.create(true, listener)

        session.start("zh-CN")
        dispatcher.runUntil { listener.speechStarted }
        session.stop()
        dispatcher.runUntil { listener.result != null }

        assertEquals(1, recorder.closeCount.get())
        assertTrue(closedDuringTranscription)
        assertEquals("zh-CN", language)
        assertEquals(3_200, captured!!.size)
        assertEquals(-1f, captured!![0], 0f)
        assertEquals(32767f / 32768f, captured!![1], 0f)
        assertEquals(0.25f, captured!![2], 0f)
        assertTrue(listener.ready)
        assertTrue(listener.levels.any { it > -2f })
        assertTrue(listener.ended)
        assertEquals("Open camera", listener.result)
    }

    @Test
    fun silenceIsRejectedWithoutCallingRecognizer() {
        val recorder = BlockingRecorder()
        recorder.offer(ShortArray(1_600))
        val dispatcher = TestDispatcher()
        val listener = RecordingListener()
        var calls = 0
        val session = PcmVoiceBackend(LocalTranscriber { _, _ -> calls++; "unexpected" }, { recorder }, dispatcher)
            .create(true, listener)

        session.start(null)
        dispatcher.runUntil { listener.levels.isNotEmpty() }
        session.stop()
        dispatcher.runUntil { listener.error != null }

        assertTrue(listener.ended)
        assertFalse(listener.speechStarted)
        assertEquals(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, listener.error)
        assertEquals(0, calls)
        assertEquals(1, recorder.closeCount.get())
    }

    @Test
    fun cancelDiscardsQueuedCallbacksAndAllowsRetry() {
        val first = BlockingRecorder()
        first.offer(ShortArray(1_600) { 6_000 })
        first.offer(ShortArray(1_600) { 6_000 })
        val second = BlockingRecorder()
        second.offer(ShortArray(1_600) { 6_000 })
        second.offer(ShortArray(1_600) { 6_000 })
        val recorders = LinkedBlockingQueue<PcmRecorder>().apply { add(first); add(second) }
        val dispatcher = TestDispatcher()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstListener = RecordingListener()
        val backend = PcmVoiceBackend(LocalTranscriber { _, tag ->
            if (tag == "first") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                "stale"
            } else {
                "fresh"
            }
        }, { recorders.poll() }, dispatcher)
        val oldSession = backend.create(true, firstListener)
        oldSession.start("first")
        dispatcher.runUntil { firstListener.speechStarted }
        oldSession.stop()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        oldSession.cancel()
        oldSession.destroy()
        dispatcher.drain()
        release.countDown()
        dispatcher.runOne()
        assertFalse(firstListener.ended)
        assertEquals(null, firstListener.result)
        assertEquals(null, firstListener.error)
        assertEquals(1, first.closeCount.get())

        val secondListener = RecordingListener()
        val retry = backend.create(true, secondListener)
        retry.start("second")
        dispatcher.runUntil { secondListener.speechStarted }
        retry.stop()
        dispatcher.runUntil { secondListener.result != null }
        assertEquals("fresh", secondListener.result)
        assertEquals(1, second.closeCount.get())
    }

    @Test
    fun cancellationDuringRecordingClosesMicrophoneAndSuppressesEvents() {
        val recorder = BlockingRecorder()
        recorder.offer(ShortArray(1_600) { 6_000 })
        recorder.offer(ShortArray(1_600) { 6_000 })
        val dispatcher = TestDispatcher()
        val listener = RecordingListener()
        val session = PcmVoiceBackend(LocalTranscriber { _, _ -> "unexpected" }, { recorder }, dispatcher)
            .create(true, listener)

        session.start(null)
        dispatcher.runUntil { listener.ready }
        session.cancel()
        session.destroy()
        dispatcher.drain()

        assertEquals(1, recorder.closeCount.get())
        assertFalse(listener.ended)
        assertEquals(null, listener.result)
        assertEquals(null, listener.error)
    }

    @Test
    fun captureStopsAtTwentySecondsEvenIfMoreSamplesAreAvailable() {
        val recorder = RepeatingRecorder()
        val dispatcher = TestDispatcher()
        val listener = RecordingListener()
        var sampleCount = 0
        val session = PcmVoiceBackend(LocalTranscriber { samples, _ ->
            sampleCount = samples.size
            "done"
        }, { recorder }, dispatcher).create(true, listener)

        session.start(null)
        dispatcher.runUntil { listener.result != null }

        assertEquals(320_000, recorder.samplesRead)
        assertEquals(320_000, sampleCount)
        assertEquals(1, recorder.closeCount)
        assertTrue(listener.ended)
    }

    @Test
    fun deadlineStopsAStalledRecordingAndPermissionFailureIsReported() {
        val recorder = BlockingRecorder()
        val dispatcher = TestDispatcher()
        val listener = RecordingListener()
        val session = PcmVoiceBackend(LocalTranscriber { _, _ -> "unexpected" }, { recorder }, dispatcher)
            .create(true, listener)
        session.start(null)
        dispatcher.runUntil { listener.ready }
        dispatcher.fireDeadline()
        dispatcher.runUntil { listener.error != null }
        assertEquals(1, recorder.closeCount.get())
        assertEquals(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, listener.error)

        val permissionListener = RecordingListener()
        val permissionSession = PcmVoiceBackend(LocalTranscriber { _, _ -> "unexpected" }, {
            throw SecurityException()
        }, dispatcher).create(true, permissionListener)
        permissionSession.start(null)
        dispatcher.runUntil { permissionListener.error != null }
        assertEquals(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, permissionListener.error)
    }

    private class BlockingRecorder : PcmRecorder {
        private val buffers = LinkedBlockingQueue<ShortArray>()
        private var current = ShortArray(0)
        private var offset = 0
        val closeCount = AtomicInteger()

        fun offer(buffer: ShortArray) { buffers.add(buffer) }
        override fun start() = true
        override fun read(buffer: ShortArray, length: Int): Int {
            if (offset == current.size) {
                current = buffers.take()
                offset = 0
            }
            val count = minOf(current.size - offset, length)
            current.copyInto(buffer, startIndex = offset, endIndex = offset + count)
            offset += count
            return count
        }
        override fun close() {
            closeCount.incrementAndGet()
            buffers.offer(ShortArray(0))
        }
    }

    private class RepeatingRecorder : PcmRecorder {
        var samplesRead = 0
        var closeCount = 0
        override fun start() = true
        override fun read(buffer: ShortArray, length: Int): Int {
            buffer.fill(6_000, 0, length)
            samplesRead += length
            return length
        }
        override fun close() { closeCount++ }
    }

    private class RecordingListener : VoiceListener {
        var ready = false
        var speechStarted = false
        var ended = false
        val levels = mutableListOf<Float>()
        var result: String? = null
        var error: Int? = null

        override fun onReady() { ready = true }
        override fun onSpeechStart() { speechStarted = true }
        override fun onSpeechEnd() { ended = true }
        override fun onLevel(rmsDb: Float) { levels.add(rmsDb) }
        override fun onPartial(text: String?) = Unit
        override fun onResult(text: String?) { result = text }
        override fun onError(error: Int) { this.error = error }
    }

    private class TestDispatcher : VoiceDispatcher {
        private val callbacks = LinkedBlockingQueue<() -> Unit>()
        @Volatile
        private var deadline: (() -> Unit)? = null

        override fun dispatch(block: () -> Unit) {
            callbacks.add(block)
        }

        override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
            assertEquals(20_000L, delayMs)
            deadline = block
            return { deadline = null }
        }

        fun fireDeadline() { requireNotNull(deadline).invoke() }

        fun runOne() {
            val callback = callbacks.poll(5, TimeUnit.SECONDS)
            assertTrue("Timed out waiting for voice callback", callback != null)
            callback!!.invoke()
        }

        fun runUntil(done: () -> Boolean) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!done()) {
                val remaining = end - System.nanoTime()
                assertTrue("Timed out waiting for voice callback", remaining > 0)
                val callback = callbacks.poll(remaining, TimeUnit.NANOSECONDS)
                assertTrue("Timed out waiting for voice callback", callback != null)
                callback!!.invoke()
            }
        }

        fun drain() {
            while (true) (callbacks.poll() ?: return).invoke()
        }
    }
}
