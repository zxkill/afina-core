package dev.afina.core

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

class NativeVad(private val context: Context) {
    private var vad: Vad? = null

    fun load(): Double {
        val model = File(ModelStore.speakerDir(context), "silero_vad_v5.onnx")
        require(model.isFile) { "VAD model not found: ${model.absolutePath}" }
        val t0 = System.nanoTime()
        vad = Vad(
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = model.absolutePath,
                    threshold = 0.5f,
                    minSilenceDuration = 0.35f,
                    minSpeechDuration = 0.25f,
                    windowSize = 512,
                    maxSpeechDuration = 30f,
                ),
                sampleRate = 16000,
                numThreads = 1,
                provider = "cpu",
            )
        )
        return (System.nanoTime() - t0) / 1e6
    }

    /** Returns the longest speech segment, or null when no speech is found. */
    fun longestSpeech(samples: FloatArray): FloatArray? {
        val v = vad ?: return null
        v.reset()
        var pos = 0
        while (pos < samples.size) {
            val n = minOf(512, samples.size - pos)
            v.acceptWaveform(samples.copyOfRange(pos, pos + n))
            pos += n
        }
        v.flush()
        var best: FloatArray? = null
        while (!v.empty()) {
            val seg = v.front()
            if (best == null || seg.samples.size > best.size) best = seg.samples
            v.pop()
        }
        return best
    }

    fun release() {
        vad?.release(); vad = null
    }
}

/**
 * Streaming wrapper around sherpa's VAD. Feed exactly [windowSize] samples
 * (512 at 16 kHz); completed speech segments are returned by [accept].
 */
class StreamingVadSession(
    private val context: Context,
    private val threshold: Float = 0.5f,
    private val minSilence: Float = 0.35f,
    private val minSpeech: Float = 0.25f,
    private val maxSpeech: Float = 15f,
) {
    private var vad: Vad? = null

    fun load(): Double {
        val model = File(ModelStore.speakerDir(context), "silero_vad_v5.onnx")
        require(model.isFile) { "VAD model not found: ${model.absolutePath}" }
        val t0 = System.nanoTime()
        vad = Vad(
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = model.absolutePath,
                    threshold = threshold,
                    minSilenceDuration = minSilence,
                    minSpeechDuration = minSpeech,
                    windowSize = 512,
                    maxSpeechDuration = maxSpeech,
                ),
                sampleRate = 16000,
                numThreads = 1,
                provider = "cpu",
            ),
        )
        return (System.nanoTime() - t0) / 1e6
    }

    fun accept(window: FloatArray): List<FloatArray> {
        val v = vad ?: return emptyList()
        require(window.size == 512) { "VAD window must be 512 samples, got ${window.size}" }
        v.acceptWaveform(window)
        val out = ArrayList<FloatArray>(1)
        while (!v.empty()) {
            out += v.front().samples
            v.pop()
        }
        return out
    }

    fun isSpeech(): Boolean = vad?.isSpeechDetected() ?: false

    fun reset() {
        vad?.reset()
    }

    fun release() {
        vad?.release(); vad = null
    }
}
