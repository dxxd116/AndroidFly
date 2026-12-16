package dev.androidfly.voice

import android.content.Context
import android.speech.SpeechRecognizer

sealed interface VoiceState {
    data object Idle : VoiceState
    data object Processing : VoiceState
    data class Listening(val partial: String = "", val level: Float = 0f) : VoiceState
    data class Result(val text: String) : VoiceState
    data class Error(val message: String) : VoiceState
}

/** One-shot, foreground speech input. Results are delivered for editing, never executed. */
class VoiceInput internal constructor(
    private val backend: VoiceBackend,
    private val dispatcher: VoiceDispatcher,
    private val onUpdate: (VoiceState) -> Unit,
) {
    constructor(context: Context, onUpdate: (VoiceState) -> Unit) : this(
        AndroidVoiceBackend(context.applicationContext),
        AndroidVoiceDispatcher(),
        onUpdate,
    )

    private class Attempt(val languageTag: String?, val onDevice: Boolean) {
        var session: VoiceSession? = null
        var partial = ""
        var level = 0f
        var hasSpoken = false
        var stopping = false
        var cancelTimeout: (() -> Unit)? = null
    }

    private var active: Attempt? = null
    private var destroyed = false
    private val retryWithDefault = mutableSetOf<String?>()

    /** A null or blank tag uses the recognition service's default language. */
    fun start(languageTag: String? = null) = dispatcher.dispatch {
        if (destroyed) return@dispatch
        active?.let { release(it, cancel = true) }
        val language = languageTag?.trim()?.takeIf { it.isNotEmpty() }
        val forceDefault = retryWithDefault.remove(language)
        val onDevice = !forceDefault && backend.isOnDeviceAvailable()
        if (!onDevice && !backend.isDefaultAvailable()) {
            onUpdate(VoiceState.Error(NO_SERVICE))
        } else {
            begin(language, onDevice)
        }
    }

    /** Stop capturing and wait for a final transcript or an error. */
    fun finish() = dispatcher.dispatch {
        val attempt = active ?: return@dispatch
        if (attempt.stopping) return@dispatch
        attempt.stopping = true
        attempt.level = 0f
        setTimeout(attempt, FINAL_TIMEOUT_MS, "Speech recognition took too long. Please try again.")
        onUpdate(VoiceState.Processing)
        if (active !== attempt) return@dispatch
        try {
            attempt.session?.stop()
        } catch (_: SecurityException) {
            fail(attempt, PERMISSION_ERROR)
        }
    }

    /** Discard the current attempt, including any partial transcript. */
    fun cancel() = dispatcher.dispatch {
        if (destroyed) return@dispatch
        active?.let { release(it, cancel = true) }
        onUpdate(VoiceState.Idle)
    }

    /** Release the recognizer when the composer leaves the foreground. */
    fun destroy() = dispatcher.dispatch {
        if (destroyed) return@dispatch
        destroyed = true
        active?.let { release(it, cancel = true) }
        retryWithDefault.clear()
    }

    private fun begin(languageTag: String?, onDevice: Boolean) {
        val attempt = Attempt(languageTag, onDevice)
        active = attempt
        val listener = object : VoiceListener {
            override fun onReady() {
                if (active === attempt && !attempt.stopping) clearTimeout(attempt)
            }

            override fun onSpeechStart() {
                if (active !== attempt) return
                attempt.hasSpoken = true
                if (!attempt.stopping) clearTimeout(attempt)
            }

            override fun onSpeechEnd() {
                if (active !== attempt) return
                attempt.stopping = true
                attempt.level = 0f
                setTimeout(attempt, FINAL_TIMEOUT_MS, "Speech recognition took too long. Please try again.")
                onUpdate(VoiceState.Processing)
            }

            override fun onLevel(rmsDb: Float) {
                if (active !== attempt || attempt.stopping) return
                clearTimeout(attempt)
                attempt.level = if (rmsDb.isFinite()) ((rmsDb + 2f) / 12f).coerceIn(0f, 1f) else 0f
                onUpdate(VoiceState.Listening(attempt.partial, attempt.level))
            }

            override fun onPartial(text: String?) {
                if (active !== attempt || attempt.stopping || text == null) return
                attempt.hasSpoken = true
                clearTimeout(attempt)
                attempt.partial = text
                onUpdate(VoiceState.Listening(attempt.partial, attempt.level))
            }

            override fun onResult(text: String?) {
                if (active !== attempt) return
                release(attempt, cancel = false)
                onUpdate(if (text.isNullOrBlank()) VoiceState.Error(NO_MATCH) else VoiceState.Result(text))
            }

            override fun onError(error: Int) {
                if (active !== attempt) return
                if (attempt.onDevice &&
                    (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) &&
                    backend.isDefaultAvailable()
                ) {
                    val retryNow = !attempt.hasSpoken && !attempt.stopping
                    release(attempt, cancel = false)
                    if (retryNow) {
                        begin(languageTag, onDevice = false)
                    } else {
                        retryWithDefault.add(languageTag)
                        onUpdate(VoiceState.Error("On-device speech recognition can't use this language. Tap the microphone to try the system service."))
                    }
                } else {
                    fail(attempt, errorMessage(error))
                }
            }
        }
        val session = try {
            backend.create(onDevice, listener)
        } catch (_: UnsupportedOperationException) {
            release(attempt, cancel = false)
            if (onDevice && backend.isDefaultAvailable()) begin(languageTag, onDevice = false)
            else onUpdate(VoiceState.Error(NO_SERVICE))
            return
        } catch (_: SecurityException) {
            fail(attempt, PERMISSION_ERROR)
            return
        }
        attempt.session = session
        setTimeout(attempt, START_TIMEOUT_MS, "Speech recognition didn't start. Please try again.")
        try {
            session.start(languageTag)
        } catch (_: SecurityException) {
            fail(attempt, PERMISSION_ERROR)
            return
        }
        if (active === attempt && !attempt.stopping) onUpdate(VoiceState.Listening(attempt.partial, attempt.level))
    }

    private fun setTimeout(attempt: Attempt, delayMs: Long, message: String) {
        clearTimeout(attempt)
        attempt.cancelTimeout = dispatcher.schedule(delayMs) {
            if (active === attempt) fail(attempt, message, cancel = true)
        }
    }

    private fun clearTimeout(attempt: Attempt) {
        attempt.cancelTimeout?.invoke()
        attempt.cancelTimeout = null
    }

    private fun fail(attempt: Attempt, message: String, cancel: Boolean = false) {
        if (active !== attempt) return
        release(attempt, cancel)
        onUpdate(VoiceState.Error(message))
    }

    private fun release(attempt: Attempt, cancel: Boolean) {
        if (active === attempt) active = null
        clearTimeout(attempt)
        if (cancel) attempt.session?.cancel()
        attempt.session?.destroy()
        attempt.session = null
        attempt.partial = ""
    }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_CLIENT -> if (backend is AndroidVoiceBackend)
            "Android couldn’t start speech recognition. Check your speech service or change speech input in Settings."
        else "Couldn’t process speech on this device. Try a shorter command or use the keyboard."
        SpeechRecognizer.ERROR_AUDIO -> "The microphone couldn't be accessed. Check whether another app is using it."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> PERMISSION_ERROR
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Speech recognition couldn't reach the network. Check your connection and try again."
        SpeechRecognizer.ERROR_NO_MATCH -> NO_MATCH
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy. Try again shortly."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was heard. Please try again."
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Speech recognition is temporarily busy. Try again shortly."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "This speech recognition service doesn't support the selected language."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "The selected speech language isn't available. Download it in system settings or try again."
        else -> "Speech recognition failed. Please try again."
    }

    private companion object {
        const val START_TIMEOUT_MS = 15_000L
        const val FINAL_TIMEOUT_MS = 15_000L
        const val NO_SERVICE = "Speech recognition isn't available. Install or enable a speech recognition service."
        const val NO_MATCH = "No speech was recognized. Please try again."
        const val PERMISSION_ERROR = "Microphone permission is required for voice input."
    }
}

internal interface VoiceBackend {
    fun isOnDeviceAvailable(): Boolean
    fun isDefaultAvailable(): Boolean
    fun create(onDevice: Boolean, listener: VoiceListener): VoiceSession
}

internal interface VoiceSession {
    fun start(languageTag: String?)
    fun stop()
    fun cancel()
    fun destroy()
}

internal interface VoiceListener {
    fun onReady()
    fun onSpeechStart()
    fun onSpeechEnd()
    fun onLevel(rmsDb: Float)
    fun onPartial(text: String?)
    fun onResult(text: String?)
    fun onError(error: Int)
}

internal interface VoiceDispatcher {
    fun dispatch(block: () -> Unit)
    fun schedule(delayMs: Long, block: () -> Unit): () -> Unit
}
