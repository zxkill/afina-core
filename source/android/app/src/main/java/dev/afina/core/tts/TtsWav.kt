package dev.afina.core.tts

import dev.afina.core.WavReader
import dev.afina.core.wavBytes
import kotlin.math.roundToInt

/**
 * Output-rate adapter for the TTS gateway. Silero itself renders at 48 kHz and
 * RuVoice's own setting is process-global, so the server offers 24 kHz as a
 * deterministic downsampled output without changing the installed TTS engine's
 * preferences behind the owner's back.
 */
object TtsWav {
    fun convert(wav: ByteArray, targetRate: Int): Pair<ByteArray, Int> {
        val source = try {
            WavReader.read(wav)
        } catch (_: Throwable) {
            return wav to 48_000
        }
        if (source.sampleRate == targetRate) return wav to targetRate
        val samples = resample(source.samples, source.sampleRate, targetRate)
        return samples.wavBytes(targetRate) to targetRate
    }

    fun resample(samples: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || samples.isEmpty()) return samples
        val ratio = to.toDouble() / from
        val count = (samples.size * ratio).roundToInt().coerceAtLeast(1)
        val out = FloatArray(count)
        for (i in 0 until count) {
            val x = i / ratio
            val i0 = x.toInt().coerceIn(0, samples.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(samples.lastIndex)
            val f = (x - i0).toFloat()
            out[i] = samples[i0] * (1 - f) + samples[i1] * f
        }
        return out
    }

    fun audioMs(wav: ByteArray): Double = try {
        val data = WavReader.read(wav)
        data.samples.size * 1000.0 / data.sampleRate
    } catch (_: Throwable) {
        0.0
    }
}
