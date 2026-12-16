package dev.androidfly.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.sqrt

/** Captures one utterance in memory and sends it to a local recognizer. */
internal class PcmVoiceBackend(
    private val transcriber: LocalTranscriber,
    private val recorderFactory: () -> PcmRecorder? = ::createPcmRecorder,
    private val dispatcher: VoiceDispatcher = AndroidVoiceDispatcher(),
) : VoiceBackend {
    override fun isOnDeviceAvailable(): Boolean = true
    override fun isDefaultAvailable(): Boolean = false

    override fun create(onDevice: Boolean, listener: VoiceListener): VoiceSession {
        if (!onDevice) throw UnsupportedOperationException("This backend supports on-device input only")
        return PcmVoiceSession(transcriber, recorderFactory, dispatcher, listener)
    }
}

/** The backend owns each recorder and may close it while a read is blocked. */
internal interface PcmRecorder {
    fun start(): Boolean
    fun read(buffer: ShortArray, length: Int): Int
    fun close()
}

@SuppressLint("MissingPermission") // Permission is requested before the voice session is started.
private fun createPcmRecorder(): PcmRecorder? {
    val minimum = AudioRecord.getMinBufferSize(
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    )
    if (minimum <= 0) return null
    val record = AudioRecord(
        MediaRecorder.AudioSource.MIC,
        SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        maxOf(minimum, FRAME_SAMPLES * Short.SIZE_BYTES),
    )
    if (record.state != AudioRecord.STATE_INITIALIZED) {
        record.release()
        return null
    }
    return object : PcmRecorder {
        override fun start(): Boolean {
            record.startRecording()
            return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }

        override fun read(buffer: ShortArray, length: Int): Int =
            record.read(buffer, 0, length, AudioRecord.READ_BLOCKING)

        override fun close() = record.release()
    }
}

private class PcmVoiceSession(
    private val transcriber: LocalTranscriber,
    private val recorderFactory: () -> PcmRecorder?,
    private val dispatcher: VoiceDispatcher,
    private val listener: VoiceListener,
) : VoiceSession {
    private enum class Phase { NEW, CAPTURING, STOPPING, TRANSCRIBING, FINISHED, CANCELLED }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var phase = Phase.NEW
    private var recorder: PcmRecorder? = null
    private var cancelDeadline: (() -> Unit)? = null

    override fun start(languageTag: String?) {
        synchronized(lock) {
            if (phase != Phase.NEW) return
            phase = Phase.CAPTURING
        }
        // Also bound wall-clock time if the audio source cannot supply samples normally.
        val cancel = dispatcher.schedule(MAX_DURATION_MS) { stop() }
        synchronized(lock) {
            if (phase == Phase.CAPTURING) cancelDeadline = cancel else cancel()
        }
        scope.launch { capture(languageTag) }
    }

    override fun stop() {
        synchronized(lock) {
            if (phase != Phase.CAPTURING) return
            phase = Phase.STOPPING
            clearDeadlineLocked()
            closeRecorderLocked()
        }
    }

    override fun cancel() {
        synchronized(lock) {
            if (phase == Phase.CANCELLED || phase == Phase.FINISHED) return
            phase = Phase.CANCELLED
            clearDeadlineLocked()
            closeRecorderLocked()
        }
        scope.cancel()
    }

    override fun destroy() = cancel()

    private suspend fun capture(languageTag: String?) {
        val samples = FloatArray(MAX_SAMPLES)
        // Small reads keep the final portion of an utterance when Finish stops a blocked read.
        val frame = ShortArray(READ_SAMPLES)
        var count = 0
        var frameCount = 0
        var frameEnergy = 0.0
        var voicedSamples = 0
        var speechStarted = false
        var failure: Int? = null

        fun finishFrame() {
            if (frameCount == 0) return
            val rms = sqrt(frameEnergy / frameCount).toFloat()
            if (rms >= SPEECH_THRESHOLD_RMS) {
                voicedSamples += frameCount
                if (!speechStarted && voicedSamples >= MIN_SPEECH_SAMPLES) {
                    speechStarted = true
                    postWhileCapturing { onSpeechStart() }
                }
            }
            // VoiceInput expects SpeechRecognizer-style levels from about -2 to 10.
            val level = ((20f * log10(rms.coerceAtLeast(0.000001f)) + 55f) / 4.5f - 2f)
                .coerceIn(-2f, 10f)
            postWhileCapturing { onLevel(level) }
            frameCount = 0
            frameEnergy = 0.0
        }

        try {
            if (isCapturing()) {
                val candidate = recorderFactory()
                if (candidate == null) {
                    if (isCapturing()) failure = SpeechRecognizer.ERROR_AUDIO
                } else {
                    val started = synchronized(lock) {
                        if (phase == Phase.CAPTURING) {
                            recorder = candidate
                            candidate.start()
                        } else {
                            candidate.close()
                            false
                        }
                    }
                    if (started) {
                        postWhileCapturing { onReady() }
                        var emptyReads = 0
                        while (count < MAX_SAMPLES && isCapturing()) {
                            val read = candidate.read(frame, minOf(frame.size, MAX_SAMPLES - count))
                            if (read < 0) {
                                if (isCapturing()) failure = SpeechRecognizer.ERROR_AUDIO
                                break
                            }
                            if (read == 0) {
                                if (++emptyReads >= MAX_EMPTY_READS) {
                                    if (isCapturing()) failure = SpeechRecognizer.ERROR_AUDIO
                                    break
                                }
                                continue
                            }
                            emptyReads = 0
                            for (index in 0 until read) {
                                val sample = frame[index] / 32768f
                                samples[count++] = sample
                                frameEnergy += sample * sample
                                frameCount++
                                if (frameCount == FRAME_SAMPLES) finishFrame()
                            }
                        }
                        finishFrame()
                    } else if (isCapturing()) {
                        failure = SpeechRecognizer.ERROR_AUDIO
                    }
                }
            }
        } catch (_: SecurityException) {
            failure = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
        } catch (_: IllegalArgumentException) {
            if (isCapturing()) failure = SpeechRecognizer.ERROR_AUDIO
        } catch (_: IllegalStateException) {
            if (isCapturing()) failure = SpeechRecognizer.ERROR_AUDIO
        } finally {
            synchronized(lock) {
                clearDeadlineLocked()
                closeRecorderLocked()
            }
            frame.fill(0)
        }

        synchronized(lock) {
            if (phase == Phase.CANCELLED) {
                samples.fill(0f)
                return
            }
            phase = Phase.TRANSCRIBING
        }
        val captureFailure = failure
        if (captureFailure != null) {
            samples.fill(0f)
            postTerminal { onError(captureFailure) }
            return
        }

        postIfActive { onSpeechEnd() }
        if (!speechStarted) {
            samples.fill(0f)
            postTerminal { onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }
            return
        }

        val utterance = if (count == samples.size) samples else samples.copyOf(count).also { samples.fill(0f) }
        val transcript = try {
            currentCoroutineContext().ensureActive()
            transcriber.transcribe(utterance, languageTag)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            postTerminal { onError(SpeechRecognizer.ERROR_CLIENT) }
            return
        } finally {
            utterance.fill(0f)
        }
        postTerminal { onResult(transcript.trim()) }
    }

    private fun isCapturing(): Boolean = synchronized(lock) { phase == Phase.CAPTURING }

    private fun clearDeadlineLocked() {
        cancelDeadline?.invoke()
        cancelDeadline = null
    }

    private fun closeRecorderLocked() {
        recorder?.let {
            recorder = null
            it.close()
        }
    }

    private fun postWhileCapturing(callback: VoiceListener.() -> Unit) {
        dispatcher.dispatch {
            synchronized(lock) {
                if (phase == Phase.CAPTURING) listener.callback()
            }
        }
    }

    private fun postIfActive(callback: VoiceListener.() -> Unit) {
        dispatcher.dispatch {
            synchronized(lock) {
                if (phase != Phase.CANCELLED && phase != Phase.FINISHED) listener.callback()
            }
        }
    }

    private fun postTerminal(callback: VoiceListener.() -> Unit) {
        dispatcher.dispatch {
            synchronized(lock) {
                if (phase == Phase.CANCELLED || phase == Phase.FINISHED) return@dispatch
                phase = Phase.FINISHED
                callback(listener)
            }
        }
    }
}

private const val SAMPLE_RATE = 16_000
private const val FRAME_SAMPLES = SAMPLE_RATE / 10
private const val READ_SAMPLES = SAMPLE_RATE / 50
private const val MAX_DURATION_MS = 20_000L
private const val MAX_SAMPLES = SAMPLE_RATE * 20
private const val MAX_EMPTY_READS = 3
private const val SPEECH_THRESHOLD_RMS = 0.008f
private const val MIN_SPEECH_SAMPLES = SAMPLE_RATE * 120 / 1_000
