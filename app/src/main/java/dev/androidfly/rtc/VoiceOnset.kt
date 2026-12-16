package dev.androidfly.rtc

import kotlin.math.max
import kotlin.math.sqrt

/**
 * A small local interruption hint. It never stores audio and makes no transcription.
 *
 * WebRTC normally delivers 10 ms of 16-bit PCM per callback. Requiring several
 * consecutive speech-like windows rejects clicks and short bumps. The measured
 * background rises slowly while quiet, so a fan or room noise doesn't repeatedly
 * restart the task. A turn must end in silence before another onset is reported.
 */
internal class VoiceOnset {
    private var noise = INITIAL_NOISE
    private var voicedMs = 0.0
    private var silentMs = 0.0
    private var active = false

    /** Called by the microphone thread with little-endian PCM. */
    @Synchronized
    fun accept(bytes: ByteArray, sampleRate: Int, channels: Int): Boolean {
        if (sampleRate !in 8_000..192_000 || channels !in 1..2) return false
        val frames = bytes.size / (2 * channels)
        if (frames < 1 || frames > sampleRate / 4) return false

        var sum = 0.0
        var squares = 0.0
        var crossings = 0
        var previous = 0
        var offset = 0
        repeat(frames) { frame ->
            var mixed = 0
            repeat(channels) {
                val low = bytes[offset].toInt() and 0xff
                val high = bytes[offset + 1].toInt()
                mixed += ((high shl 8) or low).toShort().toInt()
                offset += 2
            }
            val sample = mixed / channels
            sum += sample
            squares += sample.toDouble() * sample
            if (frame > 0 && (sample < 0) != (previous < 0)) crossings++
            previous = sample
        }

        val mean = sum / frames
        val rms = sqrt(max(0.0, squares / frames - mean * mean))
        val duration = 1_000.0 * frames / sampleRate
        val voiced = rms >= max(MIN_VOICED_RMS, noise * START_RATIO) &&
            crossings.toDouble() / frames in MIN_CROSSING_RATE..MAX_CROSSING_RATE

        if (active) {
            if (rms < max(MIN_RELEASE_RMS, noise * RELEASE_RATIO)) silentMs += duration
            else silentMs = 0.0
            if (silentMs >= SILENCE_TO_REARM_MS) {
                active = false
                silentMs = 0.0
                voicedMs = 0.0
            }
            return false
        }

        if (voiced) voicedMs += duration
        else {
            voicedMs = max(0.0, voicedMs - duration * 2)
            // Ignore isolated loud transients when estimating the ambient level.
            if (rms < max(MIN_VOICED_RMS, noise * START_RATIO)) {
                val weight = minOf(1.0, duration / NOISE_ADAPT_MS)
                noise = max(INITIAL_NOISE, noise + (rms - noise) * weight)
            }
        }
        if (voicedMs < VOICE_TO_START_MS) return false
        active = true
        voicedMs = 0.0
        silentMs = 0.0
        return true
    }

    /** Reset when recording stops, so no partial speech survives a mute or restart. */
    @Synchronized
    fun reset() {
        noise = INITIAL_NOISE
        voicedMs = 0.0
        silentMs = 0.0
        active = false
    }

    private companion object {
        const val INITIAL_NOISE = 45.0
        const val MIN_VOICED_RMS = 450.0
        const val MIN_RELEASE_RMS = 120.0
        const val START_RATIO = 2.8
        const val RELEASE_RATIO = 1.6
        const val MIN_CROSSING_RATE = 0.006
        const val MAX_CROSSING_RATE = 0.30
        const val VOICE_TO_START_MS = 140.0
        const val SILENCE_TO_REARM_MS = 450.0
        const val NOISE_ADAPT_MS = 800.0
    }
}
