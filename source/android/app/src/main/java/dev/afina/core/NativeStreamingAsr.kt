package dev.afina.core

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

data class StreamChunkResult(
    val text: String,
    val audioMs: Double,
    val wallMs: Double,
    val rtf: Double,
)

/**
 * True incremental GigaAM-v4 RNN-T.  This class requires a sherpa-onnx build
 * with model_type=gigaam_v4 (the Phase 2 preview JNI), not the stock 2.0.3
 * Android AAR.
 */
class NativeStreamingAsr(private val context: Context) {
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null
    private var audioSamples = 0L
    private var loadMs = 0.0

    fun isLoaded(): Boolean = recognizer != null
    fun loadTimeMs(): Double = loadMs

    fun load(threads: Int = 4): Double {
        val dir = File(ModelStore.asrDir(context), "streaming")
        val encoder = File(dir, "v4_rnnt_640ms_stream_step.int8.onnx")
        val decoder = File(dir, "v4_rnnt_640ms_e2e_decoder.onnx")
        val joiner = File(dir, "v4_rnnt_640ms_e2e_joint.onnx")
        val tokens = File(dir, "tokens.e2e.txt")
        for (f in listOf(encoder, decoder, joiner, tokens)) {
            require(f.isFile) { "streaming model not found: ${f.absolutePath}" }
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        recognizer = OnlineRecognizer(
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 64),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = decoder.absolutePath,
                        joiner = joiner.absolutePath,
                    ),
                    tokens = tokens.absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    modelType = "gigaam_v4",
                    debug = false,
                ),
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            )
        )
        loadMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        newUtterance()
        return loadMs
    }

    fun newUtterance() {
        val r = recognizer ?: error("streaming ASR not loaded")
        stream?.release()
        stream = r.createStream()
        audioSamples = 0
    }

    fun accept(samples: FloatArray, sampleRate: Int = 16000): StreamChunkResult {
        val r = recognizer ?: error("streaming ASR not loaded")
        val s = stream ?: error("stream not created")
        val pcm = Resampler.to16k(samples, sampleRate)
        val t0 = SystemClock.elapsedRealtimeNanos()
        s.acceptWaveform(pcm, 16000)
        audioSamples += pcm.size
        while (r.isReady(s)) r.decode(s)
        val text = r.getResult(s).text.trim()
        val wall = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        val audioMs = audioSamples * 1000.0 / 16000
        return StreamChunkResult(text, audioMs, wall, if (audioMs > 0) wall / audioMs else 0.0)
    }

    fun finish(): StreamChunkResult {
        val r = recognizer ?: error("streaming ASR not loaded")
        val s = stream ?: error("stream not created")
        val t0 = SystemClock.elapsedRealtimeNanos()
        s.inputFinished()
        while (r.isReady(s)) r.decode(s)
        val text = r.getResult(s).text.trim()
        val wall = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        val audioMs = audioSamples * 1000.0 / 16000
        return StreamChunkResult(text, audioMs, wall, if (audioMs > 0) wall / audioMs else 0.0)
    }

    fun release() {
        stream?.release(); stream = null
        recognizer?.release(); recognizer = null
    }
}
