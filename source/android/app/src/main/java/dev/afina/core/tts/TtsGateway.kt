package dev.afina.core.tts

import android.content.Context
import android.os.Debug
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import dev.afina.core.tts.local.SileroLocalEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
/**
 * Universal TTS facade. Engines are independent of the agent runtime and of
 * clients; the server owns model loading, voice selection and synthesis.
 */
class TtsGateway(
    context: Context,
    private val store: CoreStore,
    private val metrics: MetricsRegistry,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val silero = SileroAndroidEngine(context)
    private val local = SileroLocalEngine(context)
    private val lock = Mutex()

    @Volatile private var config: TtsConfig = loadConfig()
    @Volatile private var active: TtsEngine? = null
    @Volatile private var fallbackReason: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastChunk: TtsChunk? = null
    private val sampleCache = object : LinkedHashMap<String, TtsChunk>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TtsChunk>?): Boolean = size > 24
    }

    fun currentConfig(): TtsConfig = config
    fun capabilities(): TtsCapabilities? = active?.capabilities()
    fun isLoaded(): Boolean = active?.capabilities()?.available == true
    fun currentEngine(): String = active?.id ?: ""
    fun currentVoice(): String {
        val engineVoice = active?.currentVoice().orEmpty()
        return if (active?.id != null && active?.id == config.engine) {
            config.voice.takeIf { it.isNotBlank() } ?: engineVoice
        } else {
            engineVoice
        }
    }
    fun voices(): List<TtsVoiceProfile> = active?.voices() ?: emptyList()

    private fun loadConfig(): TtsConfig {
        val raw = store.getSetting("tts_config")
        return try {
            if (raw.isNullOrBlank()) TtsConfig() else json.decodeFromString<TtsConfig>(raw)
        } catch (_: Throwable) {
            TtsConfig()
        }
    }

    private fun engineFor(id: String): TtsEngine = if (id == "silero-local") local else silero

    suspend fun load(): TtsCapabilities = lock.withLock {
        fallbackReason = null
        lastError = null
        val requested = engineFor(config.engine)
        try {
            val caps = requested.load(config.copy(engine = requested.id))
            active = requested
            if (requested.id == "silero-local") runCatching { silero.release() }
            caps
        } catch (e: Throwable) {
            lastError = "${requested.displayName}: ${e.message ?: e.javaClass.simpleName}"
            if (requested.id == "silero-local") {
                fallbackReason = "Silero Local: ${e.message ?: e.javaClass.simpleName}"
                val caps = silero.load(config.copy(engine = "silero"))
                active = silero
                runCatching { local.release() }
                caps
            } else {
                throw e
            }
        }
    }

    suspend fun updateConfig(incoming: TtsConfig): TtsCapabilities = lock.withLock {
        val normalized = incoming.copy(
            engine = if (incoming.engine == "silero-local") "silero-local" else "silero",
            speed = incoming.speed.coerceIn(0.5f, 2.0f),
            sampleRate = if (incoming.sampleRate == 24_000) 24_000 else 48_000,
        )
        config = normalized
        store.setSetting("tts_config", json.encodeToString(normalized))
        fallbackReason = null
        lastError = null
        val engine = engineFor(normalized.engine)
        val loaded = active?.capabilities()
        val caps = if (active?.id == engine.id && loaded?.available == true) {
            // Voice, speed, dictionary and output rate are request-time
            // settings. Reloading the Android TTS binding for every slider
            // move would be slow and can make the UI unresponsive.
            loaded
        } else {
            try {
                engine.load(normalized)
            } catch (e: Throwable) {
                lastError = "${engine.displayName}: ${e.message ?: e.javaClass.simpleName}"
                if (engine.id == "silero-local") {
                    fallbackReason = "Silero Local: ${e.message ?: e.javaClass.simpleName}"
                    val fallback = silero.load(normalized.copy(engine = "silero"))
                    active = silero
                    runCatching { local.release() }
                    return@withLock fallback
                }
                throw e
            }
        }
        active = engine
        if (engine.id == "silero-local") runCatching { silero.release() }
        else runCatching { local.release() }
        caps
    }

    suspend fun synthesize(request: TtsRequest): TtsChunk = lock.withLock {
        try {
            val engine = active ?: throw IllegalStateException("TTS не загружен")
            val caps = engine.capabilities()
            val normalized = SpeechNormalizer.prepare(request.text, caps, config)
            if (normalized.isBlank()) throw IllegalArgumentException("Текст для синтеза пуст")
            val voice = request.voice?.takeIf { it.isNotBlank() }
                ?: config.voice.takeIf { it.isNotBlank() }
                ?: engine.currentVoice()
            val speed = request.speed ?: config.speed
            val targetRate = if ((request.sampleRate ?: config.sampleRate) == 24_000) 24_000 else 48_000
            val key = audioCacheKey(engine.id, voice, speed, targetRate, normalized)
            sampleCache[key]?.let {
                metrics.inc("tts.cache.hits")
                lastChunk = it
                return it
            }
            val raw = try {
                engine.synthesize(normalized, voice, speed)
            } catch (e: Throwable) {
                if (engine.id == "silero-local") {
                    fallbackReason = "Silero Local: ${e.message ?: e.javaClass.simpleName}"
                    val fallbackVoice = "kseniya-ru"
                    silero.load(config.copy(engine = "silero", voice = fallbackVoice))
                    active = silero
                    runCatching { local.release() }
                    silero.synthesize(normalized.replace("+", ""), fallbackVoice, speed)
                } else {
                    throw e
                }
            }
            lastError = null
            record(applyOutputRate(raw, targetRate)).also { sampleCache[key] = it }
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            throw e
        }
    }

    /** Warm the engine and cache the fixed client phrases before the first turn. */
    suspend fun prewarm() {
        val engineId = currentEngine().ifBlank { config.engine }
        val voice = currentVoice()
        for (text in listOf(
            "Привет!",
            "Здравствуйте!",
            "Добрый день!",
            "Сейчас",
            "Готово",
        )) {
            runCatching { sample(text, engineId, voice, 1f, config.sampleRate) }
        }
    }

    suspend fun sample(
        text: String,
        engineId: String,
        voice: String,
        speed: Float = 1f,
        sampleRate: Int? = null,
    ): TtsChunk = lock.withLock {
        try {
            var engine = engineFor(engineId)
            var effectiveVoice = voice.takeIf { it.isNotBlank() }
                ?: config.voice.takeIf { engine.id == config.engine }
                ?: ""
            if (engine.capabilities() == null) {
                try {
                    engine.load(config.copy(engine = engine.id, voice = effectiveVoice, speed = speed))
                } catch (e: Throwable) {
                    if (engine.id == "silero-local") {
                        fallbackReason = "Silero Local: ${e.message ?: e.javaClass.simpleName}"
                        engine = silero
                        // The request may still carry the local voice id
                        // ("kseniya-local"), which the Android TTS engine does
                        // not know. Fall back to a real RuVoice voice.
                        effectiveVoice = "kseniya-ru"
                        engine.load(config.copy(engine = "silero", voice = effectiveVoice, speed = speed))
                    } else throw e
                }
            }
            effectiveVoice = effectiveVoice.ifBlank { engine.currentVoice() }
            val caps = engine.capabilities()
            val normalized = SpeechNormalizer.prepare(text, caps, config)
            if (normalized.isBlank()) throw IllegalArgumentException("Текст для синтеза пуст")
            val targetRate = if ((sampleRate ?: config.sampleRate) == 24_000) 24_000 else 48_000
            val key = audioCacheKey(engine.id, effectiveVoice, speed, targetRate, normalized)
            sampleCache[key]?.let {
                metrics.inc("tts.cache.hits")
                return it
            }
            val raw = engine.synthesize(normalized, effectiveVoice, speed)
            lastError = null
            record(applyOutputRate(raw, targetRate)).also {
                sampleCache[key] = it
            }
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            throw e
        }
    }

    private fun audioCacheKey(
        engineId: String,
        voice: String,
        speed: Float,
        sampleRate: Int,
        text: String,
    ): String = "$engineId|$voice|$speed|$sampleRate|$text"

    private fun applyOutputRate(chunk: TtsChunk, target: Int): TtsChunk {
        val wanted = if (target == 24_000) 24_000 else 48_000
        if (chunk.sampleRate == wanted) return chunk
        val (wav, rate) = TtsWav.convert(chunk.wav, wanted)
        return chunk.copy(wav = wav, sampleRate = rate, audioMs = TtsWav.audioMs(wav))
    }

    private fun record(chunk: TtsChunk): TtsChunk {
        lastChunk = chunk
        metrics.observe("tts.total_ms", chunk.totalMs)
        metrics.observe("tts.first_chunk_ms", chunk.firstChunkMs)
        metrics.observe("tts.audio_ms", chunk.audioMs)
        metrics.observe("tts.rtf", if (chunk.audioMs > 0) chunk.totalMs / chunk.audioMs else 0.0)
        metrics.inc("tts.requests")
        metrics.inc("tts.engine.${chunk.engine}")
        return chunk
    }

    fun stop() {
        try { active?.stop() } catch (_: Throwable) {}
    }

    fun release() {
        sampleCache.clear()
        try { silero.release() } catch (_: Throwable) {}
        try { local.release() } catch (_: Throwable) {}
        active = null
    }

    fun statusJson(): JsonObject = buildJsonObject {
        val caps = capabilities()
        put("engine", currentEngine())
        put("model", caps?.model ?: "")
        put("voice", currentVoice())
        put("loaded", isLoaded())
        put("outputSampleRate", config.sampleRate)
        put("fallbackReason", fallbackReason ?: "")
        put("error", lastError ?: fallbackReason ?: "")
        put("config", buildJsonObject {
            put("engine", config.engine)
            put("voice", config.voice)
            put("speed", config.speed)
            put("sampleRate", config.sampleRate)
            put("autoStress", config.autoStress)
            put("restoreYo", config.restoreYo)
            put("expressive", config.expressive)
            put("pauses", config.pauses)
            put("dictionaryEntries", config.dictionary.size)
        })
        put("capabilities", buildJsonObject {
            put("nativeNormalization", caps?.nativeNormalization ?: false)
            put("stress", caps?.stress ?: false)
            put("yo", caps?.yo ?: false)
            put("expressive", caps?.expressive ?: false)
            put("ssml", caps?.ssml ?: false)
            put("pauses", caps?.pauses ?: false)
            put("prosody", caps?.prosody ?: false)
            put("streaming", caps?.streaming ?: false)
            put("sampleRate", caps?.sampleRate ?: config.sampleRate)
            put("supportedSampleRates", buildJsonArray {
                for (rate in (caps?.sampleRates ?: listOf(48_000))) add(kotlinx.serialization.json.JsonPrimitive(rate))
            })
        })
        put("voices", buildJsonArray {
            for (v in voices()) add(buildJsonObject {
                put("id", v.id); put("label", v.label); put("locale", v.locale)
                put("engine", v.engine); put("sampleRate", v.sampleRate)
                put("gender", v.gender); put("networkRequired", v.networkRequired)
            })
        })
        val chunk = lastChunk
        put("lastSynthesis", if (chunk == null) JsonNull else buildJsonObject {
            put("engine", chunk.engine); put("voice", chunk.voice)
            put("firstChunkMs", chunk.firstChunkMs); put("totalMs", chunk.totalMs)
            put("audioMs", chunk.audioMs)
            put("rtf", if (chunk.audioMs > 0) chunk.totalMs / chunk.audioMs else 0.0)
            put("sampleRate", chunk.sampleRate)
        })
        put("ramMb", try { Debug.getPss() / 1024 } catch (_: Throwable) {
            Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1024 / 1024 }
        })
    }
}
