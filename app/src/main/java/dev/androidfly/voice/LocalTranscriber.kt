package dev.androidfly.voice

/** Mono PCM at 16 kHz. The capture session owns the buffer until transcription completes. */
internal fun interface LocalTranscriber {
    suspend fun transcribe(samples: FloatArray, languageTag: String?): String
}
