package dev.afina.core.speech

import android.content.Context
import android.os.SystemClock
import dev.afina.core.*
import dev.afina.core.model.IdentityStatus
import dev.afina.core.model.SpeakerIdentity
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import dev.afina.core.tts.TtsGateway
import dev.afina.core.tts.TtsRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

data class VoiceResult(
    val transcript: String,
    val identity: SpeakerIdentity,
    val speechMs: Double,
    val timings: Map<String, Double>,
)

data class SpeechStatus(
    val asrLoaded: Boolean,
    val streamingAsrLoaded: Boolean,
    val speakerLoaded: Boolean,
    val vadLoaded: Boolean,
    val ttsLoaded: Boolean,
    val loadMs: Map<String, Double>,
    val error: String?,
    val voice: String = "",
    val ttsEngine: String = "",
    val ttsModel: String = "",
    val ttsVoices: Int = 0,
)

/**
 * Replaceable speech facade over the Phase 2 native engines. Push-to-talk is
 * the supported mode. Identity requires every enrolled model; a missing model
 * result can never produce RECOGNIZED.
 */
class SpeechService(
    private val context: Context,
    private val store: CoreStore,
    private val metrics: MetricsRegistry,
) {
    private val asr = NativeAsr(context)
    private val streamingAsr = NativeStreamingAsr(context)
    private val speaker = NativeSpeaker(context)
    private val vad = NativeVad(context)
    val ttsGateway = TtsGateway(context, store, metrics)

    private val loadLock = Mutex()
    private val asrLock = Mutex()
    private val ttsLock = Mutex()
    private val identityLock = Mutex()
    private val loadTimes = linkedMapOf<String, Double>()
    private val initialized = AtomicBoolean(false)
    @Volatile private var lastError: String? = null

    suspend fun initialize(retry: Boolean = false): SpeechStatus = loadLock.withLock {
        if (initialized.get() && !retry) return status()
        lastError = null
        withContext(Dispatchers.IO) {
            try {
                if (!vadLoaded()) loadTimes["vad"] = vad.load()
            } catch (e: Throwable) { lastError = "vad: ${e.message}" }
            try {
                if (!asr.isLoaded()) loadTimes["asr"] = asr.load(4).loadMs
            } catch (e: Throwable) { lastError = "asr: ${e.message}" }
            try {
                if (!speaker.isLoaded()) loadTimes["speaker"] = speaker.load(2)
            } catch (e: Throwable) { lastError = "speaker: ${e.message}" }
            try {
                if (!ttsGateway.isLoaded() ||
                    retry && ttsGateway.currentEngine() != ttsGateway.currentConfig().engine
                ) {
                    val t0 = System.nanoTime()
                    ttsGateway.load()
                    loadTimes["tts"] = (System.nanoTime() - t0) / 1e6
                }
            } catch (e: Throwable) { lastError = "tts: ${e.message}" }
            try {
                if (!streamingAsr.isLoaded()) loadTimes["streaming_asr"] = streamingAsr.load(4)
            } catch (e: Throwable) { lastError = "streaming_asr: ${e.message}" }
        }
        initialized.set(true)
        status()
    }

    fun status(): SpeechStatus = SpeechStatus(
        asrLoaded = asr.isLoaded(),
        streamingAsrLoaded = streamingAsr.isLoaded(),
        speakerLoaded = speaker.isLoaded(),
        vadLoaded = vadLoaded(),
        ttsLoaded = ttsGateway.isLoaded(),
        loadMs = loadTimes.toMap(),
        error = lastError,
        voice = ttsGateway.currentVoice(),
        ttsEngine = ttsGateway.currentEngine(),
        ttsModel = ttsGateway.capabilities()?.model ?: "",
        ttsVoices = ttsGateway.voices().size,
    )

    fun isReady(): Boolean = asr.isLoaded() && speaker.isLoaded() && ttsGateway.isLoaded()

    /** Dictation needs only CTC; speaker models and TTS are not required. */
    fun isAsrReady(): Boolean = asr.isLoaded()

    /** CTC on an already VAD-trimmed segment (wake path, no second VAD pass). */
    suspend fun transcribeSamples(samples: FloatArray): AsrResult = withContext(Dispatchers.Default) {
        asrLock.withLock { asr.transcribe(samples, 16000) }
    }

    suspend fun transcribeWav(bytes: ByteArray, identify: Boolean = true): VoiceResult = withContext(Dispatchers.Default) {
        val wav = WavReader.read(bytes)
        val pcm = Resampler.to16k(wav.samples, wav.sampleRate)
        if (pcm.size < 1600) error("audio too short")
        val tVad = System.nanoTime()
        val speech = try { vad.speech(pcm) } catch (_: Throwable) { null } ?: pcm
        val vadMs = (System.nanoTime() - tVad) / 1e6
        val tAsr = System.nanoTime()
        val asrResult = asrLock.withLock { asr.transcribe(speech, 16000) }
        val asrMs = (System.nanoTime() - tAsr) / 1e6
        val tSpk = System.nanoTime()
        val identity = if (identify) identifySamples(speech) else unknownIdentity(speech)
        val spkMs = (System.nanoTime() - tSpk) / 1e6
        metrics.observe("speech.vad_ms", vadMs)
        metrics.observe("speech.asr_ms", asrMs)
        metrics.observe("speech.speaker_ms", spkMs)
        VoiceResult(
            transcript = asrResult.text,
            identity = identity,
            speechMs = speech.size * 1000.0 / 16000,
            timings = mapOf("vad" to vadMs, "asr" to asrMs, "speaker" to spkMs,
                "finalDecode" to asrResult.decodeMs),
        )
    }

    suspend fun enroll(userId: String, bytes: ByteArray): Map<String, Int> = withContext(Dispatchers.Default) {
        val wav = WavReader.read(bytes)
        val pcm0 = Resampler.to16k(wav.samples, wav.sampleRate)
        val pcm = try { vad.speech(pcm0, longestOnly = true) } catch (_: Throwable) { null } ?: pcm0
        if (pcm.size < 16000) error("enrollment audio must contain at least 1 s of speech")
        var energy = 0.0
        for (x in pcm) energy += x * x
        val rms = sqrt(energy / pcm.size)
        if (rms < 0.004) error("enrollment audio is too quiet; check the microphone")
        val counts = linkedMapOf<String, Int>()
        for (model in speaker.modelIds()) {
            val emb = SpeakerMath.normalize(speaker.embed(pcm, 16000, model))
            store.addSpeakerTemplate(userId, model, emb)
            counts[model] = store.speakerTemplates(userId).count { it.second == model }
        }
        counts
    }

    suspend fun identifyWav(bytes: ByteArray): SpeakerIdentity = withContext(Dispatchers.Default) {
        val wav = WavReader.read(bytes)
        val pcm = Resampler.to16k(wav.samples, wav.sampleRate)
        identifySamples(pcm)
    }

    suspend fun identifySamples(pcm: FloatArray): SpeakerIdentity = identityLock.withLock {
        val templates = store.speakerTemplates()
        val modelIds = speaker.modelIds()
        var peak = 0f
        var sum = 0.0
        for (x in pcm) { peak = maxOf(peak, abs(x)); sum += x * x }
        val rms = sqrt(sum / pcm.size.coerceAtLeast(1)).toFloat()
        val clipped = if (pcm.isEmpty()) 0f else pcm.count { abs(it) >= 0.999f }.toFloat() / pcm.size
        val duration = pcm.size / 16000f
        val scores = linkedMapOf<String, Map<String, Float>>()
        val used = mutableListOf<String>()

        if (templates.isEmpty()) {
            return@withLock SpeakerIdentity(IdentityStatus.UNKNOWN, null, -99f, -99f, 0f,
                emptyMap(), duration, rms, clipped, null, emptyList(), modelIds)
        }

        for (model in modelIds) {
            val mine = templates.filter { it.second == model }
            if (mine.isEmpty()) continue
            val emb = SpeakerMath.normalize(speaker.embed(pcm, 16000, model))
            val grouped = mine.groupBy { it.first }
            val userScores = linkedMapOf<String, Float>()
            for ((user, list) in grouped) {
                // Nearest template is more robust than a centroid when only a
                // few enrollment samples exist and the room/position changes.
                userScores[user] = list.maxOf { SpeakerMath.cosine(emb, it.third) }
            }
            scores[model] = userScores
            used += model
        }

        val users = scores.values.flatMap { it.keys }.toSet()
        val fused = linkedMapOf<String, Float>()
        for (u in users) {
            val zs = mutableListOf<Float>()
            for ((model, params) in SpeakerCalibration.stats) {
                val raw = scores[model]?.get(u) ?: continue
                zs += ((raw - params.first) / params.second)
            }
            if (zs.isNotEmpty()) fused[u] = zs.average().toFloat()
        }
        val sorted = fused.entries.sortedByDescending { it.value }
        val best = sorted.firstOrNull()
        val second = sorted.getOrNull(1)
        val bestScore = best?.value ?: -99f
        val secondScore = second?.value ?: -99f
        val margin = bestScore - secondScore
        val shortThreshold = store.getSetting("wake_id_threshold_short")?.toFloatOrNull() ?: -0.05f
        val longThreshold = store.getSetting("wake_id_threshold_long")?.toFloatOrNull() ?: -0.15f
        val threshold = if (duration < 1.5f) shortThreshold else longThreshold

        // Audit issue 3: if any required model has no templates or no result,
        // the system must not pretend it has a complete decision.
        val allModelsPresent = used.size == modelIds.size && modelIds.isNotEmpty()
        val status = when {
            duration < 0.8f -> IdentityStatus.UNCERTAIN
            clipped > 0.02f || rms < 0.004f -> IdentityStatus.UNCERTAIN
            !allModelsPresent -> IdentityStatus.UNCERTAIN
            bestScore >= threshold && margin >= 0.10f -> IdentityStatus.RECOGNIZED
            bestScore >= threshold - 0.20f -> IdentityStatus.UNCERTAIN
            else -> IdentityStatus.UNKNOWN
        }
        SpeakerIdentity(
            status = status,
            userId = if (status == IdentityStatus.RECOGNIZED) best?.key else null,
            bestScore = bestScore,
            secondScore = secondScore,
            margin = margin,
            modelScores = scores,
            durationS = duration,
            rms = rms,
            clipping = clipped,
            spoofScore = null,
            modelsUsed = used,
            modelsRequired = modelIds,
        )
    }

    suspend fun synthesize(text: String): ByteArray = ttsLock.withLock {
        ttsGateway.synthesize(TtsRequest(text)).wav
    }

    /** Diagnostic/test-only synthesis with an explicit installed voice. */
    suspend fun synthesizeAs(
        text: String,
        voice: String,
        engine: String? = null,
        speed: Float? = null,
        sampleRate: Int? = null,
    ): ByteArray = ttsLock.withLock {
        val provider = "silero"
        ttsGateway.sample(text, provider, voice, speed ?: ttsGateway.currentConfig().speed, sampleRate).wav
    }

    fun stopTts() = ttsGateway.stop()

    suspend fun streamStart(): StreamingSession {
        if (!streamingAsr.isLoaded()) error("streaming ASR is not loaded")
        val session = StreamingSession(this, streamingAsr)
        session.start()
        return session
    }

    fun release() {
        ttsGateway.release(); asr.release(); streamingAsr.release(); speaker.release(); vad.release()
        initialized.set(false)
    }

    private fun vadLoaded(): Boolean = try {
        // NativeVad does not expose state; a loaded flag is kept via loadTimes.
        loadTimes.containsKey("vad")
    } catch (_: Throwable) { false }

    private fun unknownIdentity(pcm: FloatArray): SpeakerIdentity = SpeakerIdentity(
        IdentityStatus.UNKNOWN, null, -99f, -99f, 0f, emptyMap(),
        pcm.size / 16000f, 0f, 0f, null, emptyList(), speaker.modelIds(),
    )
}

class StreamingSession(
    private val service: SpeechService,
    private val engine: NativeStreamingAsr,
) {
    private val lock = Mutex()
    private val pcm = ArrayList<Float>(16000 * 30)
    private var active = false
    private var startedAt = 0L
    private var firstPartialAudio = -1.0
    private var firstPartialWall = -1.0

    suspend fun start() = lock.withLock {
        engine.newUtterance()
        pcm.clear()
        startedAt = SystemClock.elapsedRealtimeNanos()
        firstPartialAudio = -1.0
        firstPartialWall = -1.0
        active = true
    }

    suspend fun feed(samples: FloatArray, sampleRate: Int = 16000): String = lock.withLock {
        if (!active) return ""
        val pcm16 = Resampler.to16k(samples, sampleRate)
        pcm.addAll(pcm16.toList())
        val r = engine.accept(pcm16, 16000)
        if (r.text.isNotBlank() && firstPartialAudio < 0) {
            firstPartialAudio = r.audioMs
            firstPartialWall = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1e6
        }
        r.text
    }

    suspend fun finish(): VoiceResult = lock.withLock {
        if (!active) error("streaming session is not active")
        active = false
        val fin = engine.finish()
        val all = pcm.toFloatArray()
        val identity = service.identifySamples(all)
        VoiceResult(
            transcript = fin.text,
            identity = identity,
            speechMs = all.size * 1000.0 / 16000,
            timings = mapOf("finalDecode" to fin.wallMs,
                "firstPartialAudioMs" to firstPartialAudio,
                "firstPartialWallMs" to firstPartialWall),
        )
    }

    suspend fun cancel() = lock.withLock {
        active = false
        pcm.clear()
    }
}
