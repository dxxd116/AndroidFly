package dev.androidfly.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun Context.bundledTranscriber(): LocalTranscriber? = SenseVoiceTranscriber(applicationContext)

internal class SenseVoiceTranscriber(private val context: Context) : LocalTranscriber {
    // A cancelled native decode can complete after another editor has opened.
    // Serialize them to avoid loading two copies of the model.
    private val inUse = Mutex()

    override suspend fun transcribe(samples: FloatArray, languageTag: String?): String =
        withContext(Dispatchers.Default) {
            inUse.withLock {
                try {
                    decode(samples, languageTag)
                } catch (failure: LinkageError) {
                    throw IllegalStateException("Unable to load the offline speech runtime.", failure)
                }
            }
        }

    fun decode(samples: FloatArray, languageTag: String?): String {
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = "sensevoice/model.int8.onnx",
                    language = languageTag?.substringBefore('-') ?: "auto",
                    useInverseTextNormalization = true,
                ),
                tokens = "sensevoice/tokens.txt",
                numThreads = 2,
                provider = "cpu",
                debug = false,
            ),
        )
        // Keep AndroidFly small while it's running other apps. No model or audio is
        // retained after the utterance, even if native decoding fails.
        val recognizer = OfflineRecognizer(context.assets, config)
        try {
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(samples, 16000)
                recognizer.decode(stream)
                return recognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }
    }
}
