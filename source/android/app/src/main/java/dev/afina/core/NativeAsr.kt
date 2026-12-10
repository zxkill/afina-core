package dev.afina.core

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class AsrResult(
    val text: String,
    val loadMs: Double,
    val decodeMs: Double,
    val audioMs: Double,
    val rtf: Double,
    val sampleRate: Int,
    val samples: Int,
)

/**
 * Persistent GigaAM-v4 CTC (NeMo CTC graph) via sherpa-onnx.  The same class
 * can load GigaAM-v3 or any other NeMo CTC graph by changing the paths.
 */
class NativeAsr(private val context: Context) {
    private var recognizer: OfflineRecognizer? = null
    private var loadMs = 0.0
    private var modelPath = ""

    fun isLoaded(): Boolean = recognizer != null
    fun loadedModel(): String = modelPath
    fun loadTimeMs(): Double = loadMs

    suspend fun load(threads: Int = 4): AsrResult = withContext(Dispatchers.IO) {
        val dir = File(ModelStore.asrDir(context), "gigaam_v4_ctc")
        val model = File(dir, "model.int8.onnx")
        val tokens = File(dir, "tokens.txt")
        require(model.isFile) { "ASR model not found: ${model.absolutePath}" }
        require(tokens.isFile) { "ASR tokens not found: ${tokens.absolutePath}" }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val cfg = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 64),
            modelConfig = OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(model = model.absolutePath),
                tokens = tokens.absolutePath,
                numThreads = threads,
                provider = "cpu",
                debug = false,
            ),
            decodingMethod = "greedy_search",
        )
        recognizer?.release()
        recognizer = OfflineRecognizer(config = cfg)
        loadMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        modelPath = model.absolutePath
        AsrResult("", loadMs, 0.0, 0.0, 0.0, 16000, 0)
    }

    suspend fun transcribe(samples: FloatArray, sampleRate: Int): AsrResult = withContext(Dispatchers.Default) {
        val engine = recognizer ?: error("ASR is not loaded")
        val pcm = Resampler.to16k(samples, sampleRate)
        val t0 = SystemClock.elapsedRealtimeNanos()
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(pcm, 16000)
            engine.decode(stream)
            val r = engine.getResult(stream)
            val dt = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            val audioMs = pcm.size * 1000.0 / 16000
            AsrResult(r.text.trim(), loadMs, dt, audioMs, if (audioMs > 0) dt / audioMs else 0.0, 16000, pcm.size)
        } finally {
            stream.release()
        }
    }

    fun release() {
        recognizer?.release()
        recognizer = null
    }
}
