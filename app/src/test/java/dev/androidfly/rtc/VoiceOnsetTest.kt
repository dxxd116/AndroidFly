package dev.androidfly.rtc

import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOnsetTest {
    private fun pcm(
        sampleRate: Int = 16_000,
        channels: Int = 1,
        frameMs: Int = 10,
        signal: (Int) -> Int,
    ): ByteArray {
        val frames = sampleRate * frameMs / 1_000
        val result = ByteArray(frames * channels * 2)
        repeat(frames) { frame ->
            val value = signal(frame).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            repeat(channels) { channel ->
                val offset = (frame * channels + channel) * 2
                result[offset] = value.toByte()
                result[offset + 1] = (value shr 8).toByte()
            }
        }
        return result
    }

    private fun voice(sampleRate: Int = 16_000, channels: Int = 1): ByteArray =
        pcm(sampleRate, channels) { (900 * sin(2 * PI * 300 * it / sampleRate)).toInt() }

    private fun silence(sampleRate: Int = 16_000): ByteArray = pcm(sampleRate) { 0 }

    @Test fun speechIsReportedAfterSustainedVoicingAndRearmsAfterSilence() {
        val detector = VoiceOnset()
        val speech = voice()
        repeat(13) { assertFalse(detector.accept(speech, 16_000, 1)) }
        assertTrue(detector.accept(speech, 16_000, 1))
        repeat(100) { assertFalse(detector.accept(speech, 16_000, 1)) }
        repeat(44) { assertFalse(detector.accept(silence(), 16_000, 1)) }
        repeat(10) { assertFalse(detector.accept(speech, 16_000, 1)) }
        repeat(45) { assertFalse(detector.accept(silence(), 16_000, 1)) }
        repeat(13) { assertFalse(detector.accept(speech, 16_000, 1)) }
        assertTrue(detector.accept(speech, 16_000, 1))
    }

    @Test fun silenceRoomNoiseBriefImpactsAndLowHumDoNotTrigger() {
        val detector = VoiceOnset()
        val random = Random(187)
        val quietTone = pcm { (385 * sin(2 * PI * 300 * it / 16_000)).toInt() }
        repeat(12) { assertFalse(detector.accept(quietTone, 16_000, 1)) }
        repeat(80) {
            assertFalse(detector.accept(pcm { random.nextInt(160) - 80 }, 16_000, 1))
        }
        repeat(13) { assertFalse(detector.accept(voice(), 16_000, 1)) }
        repeat(20) { assertFalse(detector.accept(silence(), 16_000, 1)) }
        val hum = pcm { (2_000 * sin(2 * PI * 50 * it / 16_000)).toInt() }
        repeat(120) { assertFalse(detector.accept(hum, 16_000, 1)) }
        // Broadband noise alone does not look like a voiced sound.
        repeat(100) {
            assertFalse(detector.accept(pcm { random.nextInt(3_200) - 1_600 }, 16_000, 1))
        }
    }

    @Test fun mutedOrReplacedCaptureCannotReusePartialOrActiveTurns() {
        val detector = VoiceOnset()
        repeat(13) { assertFalse(detector.accept(voice(), 16_000, 1)) }
        detector.reset()
        repeat(13) { assertFalse(detector.accept(voice(), 16_000, 1)) }
        assertTrue(detector.accept(voice(), 16_000, 1))
        detector.reset()
        repeat(13) { assertFalse(detector.accept(voice(), 16_000, 1)) }
        assertTrue(detector.accept(voice(), 16_000, 1))
    }

    @Test fun handlesStereoAndDifferentFrameLengthsByDuration() {
        val detector = VoiceOnset()
        val speech = voice(48_000, 2)
        repeat(13) { assertFalse(detector.accept(speech, 48_000, 2)) }
        assertTrue(detector.accept(speech, 48_000, 2))
        detector.reset()
        val longer = pcm(frameMs = 20) { (900 * sin(2 * PI * 300 * it / 16_000)).toInt() }
        repeat(6) { assertFalse(detector.accept(longer, 16_000, 1)) }
        assertTrue(detector.accept(longer, 16_000, 1))
    }

    @Test fun rejectsInvalidOrUnexpectedAudioBlocks() {
        val detector = VoiceOnset()
        assertFalse(detector.accept(ByteArray(0), 16_000, 1))
        assertFalse(detector.accept(voice(), 0, 1))
        assertFalse(detector.accept(voice(), 16_000, 0))
        assertFalse(detector.accept(voice(), 16_000, 3))
        assertFalse(detector.accept(ByteArray(16_000), 16_000, 1))
        repeat(13) { assertFalse(detector.accept(voice(), 16_000, 1)) }
        assertTrue(detector.accept(voice(), 16_000, 1))
    }
}
