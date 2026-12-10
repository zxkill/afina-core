package dev.afina.core.tts

import kotlinx.serialization.Serializable

@Serializable
data class TtsVoiceProfile(
    val id: String,
    val label: String,
    val locale: String,
    val engine: String,
    val sampleRate: Int = 48_000,
    val gender: String = "",
    val networkRequired: Boolean = false,
)

@Serializable
data class TtsCapabilities(
    val engine: String,
    val model: String,
    val available: Boolean,
    val nativeNormalization: Boolean,
    val stress: Boolean,
    val yo: Boolean,
    val expressive: Boolean,
    val ssml: Boolean,
    val pauses: Boolean,
    val prosody: Boolean,
    val streaming: Boolean,
    val voices: List<TtsVoiceProfile> = emptyList(),
    val sampleRate: Int = 48_000,
    val sampleRates: List<Int> = listOf(48_000),
    val error: String? = null,
)

@Serializable
data class TtsConfig(
    val engine: String = "silero-local",
    val voice: String = "",
    val speed: Float = 1.0f,
    val sampleRate: Int = 48_000,
    val autoStress: Boolean = true,
    val restoreYo: Boolean = true,
    val expressive: Boolean = true,
    val pauses: Boolean = true,
    val dictionary: Map<String, String> = emptyMap(),
)

data class TtsRequest(
    val text: String,
    val voice: String? = null,
    val speed: Float? = null,
    val sampleRate: Int? = null,
)

data class TtsChunk(
    val wav: ByteArray,
    val sampleRate: Int,
    val text: String,
    val firstChunkMs: Double,
    val totalMs: Double,
    val audioMs: Double,
    val engine: String,
    val voice: String,
)

// Product-facing aliases: the gateway is speech-oriented even though the
// concrete implementation uses TTS engines internally.
typealias SpeechRequest = TtsRequest
typealias SpeechChunk = TtsChunk
typealias SpeechConfig = TtsConfig
typealias SpeechCapabilities = TtsCapabilities
typealias VoiceProfile = TtsVoiceProfile
typealias TtsProvider = TtsEngine

data class SpeechMetrics(
    val firstChunkMs: Double,
    val totalMs: Double,
    val audioMs: Double,
    val rtf: Double,
    val sampleRate: Int,
    val engine: String,
    val voice: String,
)

interface TtsEngine {
    val id: String
    val displayName: String
    fun isInstalled(): Boolean
    suspend fun load(config: TtsConfig): TtsCapabilities
    fun release()
    fun stop()
    fun capabilities(): TtsCapabilities?
    fun voices(): List<TtsVoiceProfile>
    fun currentVoice(): String
    suspend fun synthesize(text: String, voice: String?, speed: Float): TtsChunk
}
