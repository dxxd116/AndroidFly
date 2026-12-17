package dev.androidfly.live

import android.os.Handler
import android.os.HandlerThread
import dev.androidfly.engine.live.LiveAppRequest
import dev.androidfly.engine.live.LiveModel
import dev.androidfly.engine.live.LiveObservation
import dev.androidfly.engine.live.SpeechSignal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One pair per Live session. WebRTC keeps its native audio capture and playback threads. */
internal class LiveMediaThreads : AutoCloseable {
    private val speechThread = HandlerThread("FlySpeech").apply { start() }
    private val videoThread = HandlerThread("FlyVideo").apply { start() }
    val speech = Handler(speechThread.looper)
    val video = Handler(videoThread.looper)
    val videoDispatcher = video.asCoroutineDispatcher().immediate
    private val speechDispatcher = speech.asCoroutineDispatcher().immediate

    /**
     * The runner owns phone state on main. The adapter is created, read and released only
     * on FlySpeech. Suspending calls carry cancellation back to their original caller.
     */
    fun model(owner: CoroutineScope, create: (CoroutineScope) -> LiveModel): LiveModel = object : LiveModel {
        private var adapter: LiveModel? = null
        private var notify: ((SpeechSignal) -> Unit)? = null

        override suspend fun connect(onSpeech: (SpeechSignal) -> Unit) = withContext(speechDispatcher) {
            val forward: (SpeechSignal) -> Unit = { event -> owner.launch { onSpeech(event) } }
            notify = forward
            val model = create(CoroutineScope(owner.coroutineContext + speechDispatcher))
            adapter = model
            model.connect(forward)
        }

        override suspend fun transcribe(itemId: String) =
            withContext(speechDispatcher) { requireNotNull(adapter).transcribe(itemId) }

        override suspend fun confirmStop(itemId: String) =
            withContext(speechDispatcher) { requireNotNull(adapter).confirmStop(itemId) }

        override suspend fun reviewReply(itemId: String, transcript: String, sending: Boolean) =
            withContext(speechDispatcher) { requireNotNull(adapter).reviewReply(itemId, transcript, sending) }

        override suspend fun chooseApp(input: LiveAppRequest) =
            withContext(speechDispatcher) { requireNotNull(adapter).chooseApp(input) }

        override suspend fun decide(input: LiveObservation) =
            withContext(speechDispatcher) { requireNotNull(adapter).decide(input) }

        override suspend fun speak(message: String) =
            withContext(speechDispatcher) { requireNotNull(adapter).speak(message) }

        override fun listen(enabled: Boolean) = control { listen(enabled) }
        override fun interrupt() = control { interrupt() }

        private fun control(action: LiveModel.() -> Unit) {
            speech.post {
                val model = adapter ?: return@post
                try {
                    model.action()
                } catch (_: Exception) {
                    notify?.invoke(SpeechSignal.Failed("Live audio control failed."))
                }
            }
        }

        override fun close() {
            // The owner cancels its scope immediately after this call. Queue disposal
            // directly so that cancellation cannot skip a microphone or peer close.
            speech.post {
                notify = null
                adapter?.close()
                adapter = null
            }
        }
    }

    override fun close() {
        // Drain the immediate peer and projection cleanup already queued by the service.
        speechThread.quitSafely()
        videoThread.quitSafely()
    }
}
