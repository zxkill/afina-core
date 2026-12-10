package dev.afina.core

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

data class SpeakerModel(val id: String, val file: String, val dim: Int, val extractor: SpeakerEmbeddingExtractor)

class NativeSpeaker(private val context: Context) {
    private val models = linkedMapOf<String, SpeakerModel>()
    private var loadMs = 0.0

    fun isLoaded(): Boolean = models.size == 2
    fun modelIds(): List<String> = models.keys.toList()
    fun loadTimeMs(): Double = loadMs

    suspend fun load(threads: Int = 2): Double = withContext(Dispatchers.IO) {
        val dir = ModelStore.speakerDir(context)
        val defs = listOf(
            Triple("campplus", "campplus.onnx", 192),
            Triple("nemo", "nemo_speakernet.onnx", 256),
        )
        val t0 = SystemClock.elapsedRealtimeNanos()
        for ((id, name, dim) in defs) {
            if (id in models) continue
            val f = File(dir, name)
            require(f.isFile) { "speaker model not found: ${f.absolutePath}" }
            val ex = SpeakerEmbeddingExtractor(
                config = SpeakerEmbeddingExtractorConfig(
                    model = f.absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    debug = false,
                )
            )
            models[id] = SpeakerModel(id, f.absolutePath, dim, ex)
        }
        loadMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        loadMs
    }

    suspend fun embed(samples: FloatArray, sampleRate: Int, modelId: String = "campplus"): FloatArray =
        withContext(Dispatchers.Default) {
            val m = models[modelId] ?: error("speaker model $modelId not loaded")
            val pcm = Resampler.to16k(samples, sampleRate)
            val stream = m.extractor.createStream()
            try {
                stream.acceptWaveform(pcm, 16000)
                m.extractor.compute(stream)
            } finally {
                stream.release()
            }
        }

    fun release() {
        for (m in models.values) m.extractor.release()
        models.clear()
    }
}

object SpeakerCalibration {
    // (mean, std) of cosine scores on the RuLS calibration split, 2-3 s cuts.
    // These are conservative cohort statistics, not thresholds fitted on test.
    val stats = mapOf(
        "campplus" to (0.614f to 0.215f),
        "nemo" to (0.609f to 0.186f),
    )
}

object SpeakerMath {
    fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x
        n = sqrt(n)
        if (n <= 1e-9) return v
        return FloatArray(v.size) { v[it] / n.toFloat() }
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return -1f
        var dot = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]
        }
        return (dot / (sqrt(na) * sqrt(nb) + 1e-9)).toFloat()
    }

    fun mean(vectors: List<FloatArray>): FloatArray {
        require(vectors.isNotEmpty())
        val out = FloatArray(vectors[0].size)
        for (v in vectors) for (i in out.indices) out[i] += v[i]
        for (i in out.indices) out[i] = out[i] / vectors.size
        return normalize(out)
    }
}
