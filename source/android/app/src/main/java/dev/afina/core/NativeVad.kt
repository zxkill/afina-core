package dev.afina.core

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

class NativeVad(private val context: Context) {
    private var vad: Vad? = null

    @Synchronized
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

    /** Enrollment uses a single speaker sample. Dictation keeps pauses between speech regions. */
    @Synchronized
    fun speech(samples: FloatArray, longestOnly: Boolean = false): FloatArray? {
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
        var first = samples.size
        var end = 0
        while (!v.empty()) {
            val seg = v.front()
            first = minOf(first, seg.start.toInt())
            end = maxOf(end, seg.start.toInt() + seg.samples.size)
            if (best == null || seg.samples.size > best.size) best = seg.samples
            v.pop()
        }
        return if (longestOnly) best else speechRange(samples, first, end)
    }

    @Synchronized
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

    @Synchronized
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

    private var fed = 0L

    @Synchronized
    fun accept(window: FloatArray): List<Segment> {
        val v = vad ?: return emptyList()
        require(window.size == 512) { "VAD window must be 512 samples, got ${window.size}" }
        v.acceptWaveform(window)
        fed += window.size
        val out = ArrayList<Segment>(1)
        while (!v.empty()) {
            val segment = v.front()
            out += Segment(segment.samples, (fed - segment.start).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
            v.pop()
        }
        return out
    }

    data class Segment(val samples: FloatArray, val samplesSinceStart: Int)

    @Synchronized
    fun reset() {
        fed = 0
        vad?.reset()
    }

    @Synchronized
    fun release() {
        vad?.release(); vad = null
    }
}

internal fun speechRange(samples: FloatArray, first: Int, end: Int): FloatArray? {
    val start = first.coerceAtLeast(0)
    val stop = end.coerceAtMost(samples.size)
    return if (start < stop) samples.copyOfRange(start, stop) else null
}
