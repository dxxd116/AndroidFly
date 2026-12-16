package dev.androidfly.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

internal class AndroidVoiceBackend(private val context: Context) : VoiceBackend {
    override fun isOnDeviceAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    override fun isDefaultAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    override fun create(onDevice: Boolean, listener: VoiceListener): VoiceSession {
        val recognizer = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = listener.onReady()
            override fun onBeginningOfSpeech() = listener.onSpeechStart()
            override fun onEndOfSpeech() = listener.onSpeechEnd()
            override fun onRmsChanged(rmsdB: Float) = listener.onLevel(rmsdB)
            override fun onPartialResults(partialResults: Bundle?) = listener.onPartial(partialResults.transcript())
            override fun onResults(results: Bundle?) = listener.onResult(results.transcript())
            override fun onError(error: Int) = listener.onError(error)
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        return object : VoiceSession {
            override fun start(languageTag: String?) {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (languageTag != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                }
                recognizer.startListening(intent)
            }

            override fun stop() = recognizer.stopListening()
            override fun cancel() = recognizer.cancel()
            override fun destroy() = recognizer.destroy()
        }
    }

    private fun Bundle?.transcript(): String? = this
        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
}

internal class AndroidVoiceDispatcher : VoiceDispatcher {
    private val handler = Handler(Looper.getMainLooper())

    override fun dispatch(block: () -> Unit) {
        if (Looper.myLooper() == handler.looper) block() else handler.post(block)
    }

    override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
        val runnable = Runnable(block)
        handler.postDelayed(runnable, delayMs)
        return { handler.removeCallbacks(runnable) }
    }
}
