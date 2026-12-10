package dev.afina.core.tts

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Silero through the RuVoice Android TTS service (ru.kost.ruvoice).
 *
 * This is deliberately a controlled local service, not a Python bridge and not
 * an internet API. The service owns the Silero v5_5_ru ExecuTorch runtime and
 * exposes the standard Android TextToSpeech contract, so the model and
 * pronunciation assets stay reusable without copying them into this APK.
 */
class SileroAndroidEngine(private val context: Context) : TtsEngine {
    companion object {
        const val PACKAGE = "ru.kost.ruvoice"
        const val MODEL = "Silero v5_5_ru (RuVoice)"

        /** The five voices that belong to the officially supported v5_5_ru set. */
        private val PRIMARY_VOICES = listOf("aidar", "baya", "kseniya", "xenia", "eugene")

        private fun primaryRank(name: String): Int {
            val base = name.substringBefore('-').lowercase(Locale.ROOT)
            return PRIMARY_VOICES.indexOf(base).let { if (it < 0) Int.MAX_VALUE else it }
        }
    }

    override val id: String = "silero"
    override val displayName: String = "Silero (RuVoice)"

    private var tts: TextToSpeech? = null
    private var caps: TtsCapabilities? = null
    private var voiceId: String = ""
    private val mutex = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var released = false

    override fun isInstalled(): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    override fun capabilities(): TtsCapabilities? = caps
    override fun voices(): List<TtsVoiceProfile> = caps?.voices ?: emptyList()
    override fun currentVoice(): String = voiceId

    override suspend fun load(config: TtsConfig): TtsCapabilities = mutex.withLock {
        releaseLocked()
        val engine = initialize()
        val all = engine.voices.orEmpty()
        val russian = all.filter {
            it.locale.language.equals("ru", ignoreCase = true) &&
                !it.isNetworkConnectionRequired
        }.ifEmpty {
            all.filter { it.locale.language.equals("ru", ignoreCase = true) }
        }
        val primary = russian.filter { primaryRank(it.name) != Int.MAX_VALUE }
        val supported = (primary.ifEmpty { russian }).sortedWith(
            compareBy({ primaryRank(it.name) }, { it.name }),
        )
        val profiles = supported.map { toProfile(it) }
        val selected = profiles.firstOrNull { config.voice.isNotBlank() && it.id == config.voice }
            ?: profiles.firstOrNull { config.voice.isNotBlank() && it.id.contains(config.voice, true) }
            ?: profiles.firstOrNull()
            ?: throw IllegalStateException("RuVoice не вернул русские голоса")
        val voice = supported.first { it.name == selected.id }
        engine.setSpeechRate(config.speed.coerceIn(0.5f, 2.0f))
        engine.setPitch(1.0f)
        if (engine.setVoice(voice) != TextToSpeech.SUCCESS) {
            throw IllegalStateException("Не удалось выбрать голос ${selected.id}")
        }
        tts = engine
        voiceId = selected.id
        caps = TtsCapabilities(
            engine = id,
            model = MODEL,
            available = true,
            nativeNormalization = true,
            stress = true,
            yo = true,
            expressive = true,
            ssml = false,
            pauses = true,
            prosody = true,
            streaming = true,
            voices = profiles,
            sampleRate = selected.sampleRate,
            sampleRates = listOf(24_000, 48_000),
        )
        return caps!!
    }

    private fun initialize(): TextToSpeech {
        val latch = CountDownLatch(1)
        var error: String? = null
        val engine = TextToSpeech(context.applicationContext, { status ->
            if (status != TextToSpeech.SUCCESS) error = "TTS init status=$status"
            latch.countDown()
        }, PACKAGE)
        if (!latch.await(20, TimeUnit.SECONDS)) {
            try { engine.shutdown() } catch (_: Throwable) {}
            throw IllegalStateException("RuVoice TTS не инициализировался за 20 с")
        }
        if (error != null) {
            try { engine.shutdown() } catch (_: Throwable) {}
            throw IllegalStateException(error)
        }
        val lang = engine.setLanguage(Locale("ru", "RU"))
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
            try { engine.shutdown() } catch (_: Throwable) {}
            throw IllegalStateException("RuVoice не поддерживает ru-RU (code=$lang)")
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                utteranceId?.let { pending.remove(it)?.complete(Unit) }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                utteranceId?.let { pending.remove(it)?.completeExceptionally(IllegalStateException("TTS error")) }
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                utteranceId?.let {
                    pending.remove(it)?.completeExceptionally(IllegalStateException("TTS error $errorCode"))
                }
            }
        })
        return engine
    }

    private fun toProfile(v: android.speech.tts.Voice): TtsVoiceProfile {
        val name = v.name
        val label = when {
            name.contains("aidar", true) -> "Айдар"
            name.contains("baya", true) -> "Байя"
            name.contains("kseniya", true) -> "Ксения (kseniya)"
            name.contains("xenia", true) -> "Ксения (xenia)"
            name.contains("eugene", true) -> "Евгений"
            else -> name
        }
        val gender = when {
            name.startsWith("aidar", true) || name.startsWith("eugene", true) -> "male"
            name.startsWith("baya", true) || name.startsWith("kseniya", true) ||
                name.startsWith("xenia", true) -> "female"
            else -> ""
        }
        return TtsVoiceProfile(
            id = name,
            label = label,
            locale = v.locale.toLanguageTag(),
            engine = id,
            sampleRate = if (name.contains("24", true)) 24_000 else 48_000,
            gender = gender,
            networkRequired = v.isNetworkConnectionRequired,
        )
    }

    override suspend fun synthesize(text: String, voice: String?, speed: Float): TtsChunk {
        val engine = tts ?: throw IllegalStateException("Silero не загружен")
        val selected = voice?.takeIf { it.isNotBlank() }
        if (selected != null && selected != voiceId) {
            val v = engine.voices.orEmpty().firstOrNull { it.name == selected }
                ?: engine.voices.orEmpty().firstOrNull { it.name.contains(selected, true) }
                ?: throw IllegalStateException("Голос не найден: $selected")
            // The config stores a short alias ("kseniya-ru"), while the platform
            // reports the full voice name. Re-selecting the same voice on every
            // request makes RuVoice return an empty WAV, so only switch when the
            // resolved platform voice actually differs.
            if (v.name != voiceId) {
                if (engine.setVoice(v) != TextToSpeech.SUCCESS) error("Не удалось выбрать голос")
                voiceId = v.name
            }
        }
        engine.setSpeechRate(speed.coerceIn(0.5f, 2.0f))
        val utterance = "tts_" + UUID.randomUUID()
        val done = CompletableDeferred<Unit>()
        pending[utterance] = done
        val file = File(context.cacheDir, "$utterance.wav")
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utterance)
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val started = engine.synthesizeToFile(text, params, file, utterance)
        if (started != TextToSpeech.SUCCESS) {
            pending.remove(utterance)
            throw IllegalStateException("synthesizeToFile status=$started")
        }
        try {
            withTimeout(30_000) { done.await() }
        } catch (e: Throwable) {
            pending.remove(utterance)
            try { engine.stop() } catch (_: Throwable) {}
            throw e
        }
        val total = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        file.delete()
        if (bytes.size <= 44) throw IllegalStateException("TTS вернул пустой WAV")
        val wav = normalizeWav(bytes)
        val sampleRate = wavSampleRate(wav)
        val audioMs = wavAudioMs(wav)
        return TtsChunk(
            wav = wav,
            sampleRate = sampleRate,
            text = text,
            firstChunkMs = total,
            totalMs = total,
            audioMs = audioMs,
            engine = id,
            voice = voiceId,
        )
    }

    private fun normalizeWav(bytes: ByteArray): ByteArray {
        if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()) {
            return bytes
        }
        // Some engines return raw PCM16 mono. Wrap it as a standard WAV.
        val rate = 48_000
        val out = ByteArray(44 + bytes.size)
        fun put32(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte(); out[off + 1] = (v ushr 8 and 0xff).toByte()
            out[off + 2] = (v ushr 16 and 0xff).toByte(); out[off + 3] = (v ushr 24 and 0xff).toByte()
        }
        fun put16(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte(); out[off + 1] = (v ushr 8 and 0xff).toByte()
        }
        "RIFF".toByteArray().copyInto(out, 0); put32(4, 36 + bytes.size)
        "WAVEfmt ".toByteArray().copyInto(out, 8); put32(16, 16); put16(20, 1); put16(22, 1)
        put32(24, rate); put32(28, rate * 2); put16(32, 2); put16(34, 16)
        "data".toByteArray().copyInto(out, 36); put32(40, bytes.size)
        bytes.copyInto(out, 44)
        return out
    }

    private fun wavSampleRate(wav: ByteArray): Int {
        return try {
            var i = 12
            var rate = 48_000
            while (i + 8 <= wav.size) {
                val id = String(wav, i, 4, Charsets.US_ASCII)
                val size = (wav[i + 4].toInt() and 0xff) or ((wav[i + 5].toInt() and 0xff) shl 8) or
                    ((wav[i + 6].toInt() and 0xff) shl 16) or ((wav[i + 7].toInt() and 0xff) shl 24)
                if (id == "fmt " && i + 16 <= wav.size) {
                    rate = (wav[i + 12].toInt() and 0xff) or ((wav[i + 13].toInt() and 0xff) shl 8) or
                        ((wav[i + 14].toInt() and 0xff) shl 16) or ((wav[i + 15].toInt() and 0xff) shl 24)
                    return rate
                }
                i += 8 + size + (size and 1)
            }
            rate
        } catch (_: Throwable) { 48_000 }
    }

    private fun wavAudioMs(wav: ByteArray): Double = try {
        var i = 12
        var dataSize = 0
        var rate = wavSampleRate(wav)
        var channels = 1
        var bits = 16
        while (i + 8 <= wav.size) {
            val id = String(wav, i, 4, Charsets.US_ASCII)
            val size = (wav[i + 4].toInt() and 0xff) or ((wav[i + 5].toInt() and 0xff) shl 8) or
                ((wav[i + 6].toInt() and 0xff) shl 16) or ((wav[i + 7].toInt() and 0xff) shl 24)
            if (id == "fmt " && i + 24 <= wav.size) {
                channels = (wav[i + 10].toInt() and 0xff) or ((wav[i + 11].toInt() and 0xff) shl 8)
                bits = (wav[i + 22].toInt() and 0xff) or ((wav[i + 23].toInt() and 0xff) shl 8)
            }
            if (id == "data") dataSize = size
            i += 8 + size + (size and 1)
        }
        if (dataSize <= 0 || rate <= 0) 0.0
        else dataSize * 1000.0 / (rate * channels * (bits / 8).coerceAtLeast(1))
    } catch (_: Throwable) { 0.0 }

    override fun stop() {
        try { tts?.stop() } catch (_: Throwable) {}
        pending.values.forEach { it.completeExceptionally(IllegalStateException("TTS stopped")) }
        pending.clear()
    }

    override fun release() {
        released = true
        stop()
        try { tts?.shutdown() } catch (_: Throwable) {}
        tts = null
        voiceId = ""
    }

    private fun releaseLocked() {
        stop()
        try { tts?.shutdown() } catch (_: Throwable) {}
        tts = null
        voiceId = ""
    }
}
