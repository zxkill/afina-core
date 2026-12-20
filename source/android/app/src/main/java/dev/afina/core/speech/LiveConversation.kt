package dev.afina.core.speech

import dev.afina.core.integrations.VisualSpeechState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.sqrt

/** Bounds for spoken delivery; actual audio pipeline still owns mixing/playback. */
data class LiveVoiceStyle(
    val rate: Float = 1f,
    val expressiveness: Float = 0.5f,
    val volume: Float = 1f,
) {
    fun clamped() = LiveVoiceStyle(
        rate = rate.coerceIn(0.5f, 1.8f),
        expressiveness = expressiveness.coerceIn(0f, 1f),
        volume = volume.coerceIn(0f, 1f),
    )
}

sealed interface LiveVoiceEvent {
    val at: Long

    data class Wake(override val at: Long) : LiveVoiceEvent
    data class SpeechStart(
        val utteranceId: String, override val at: Long,
        val wakeMatched: Boolean = false, val rms: Float = 0.1f, val echo: Boolean = false,
    ) : LiveVoiceEvent

    data class AudioFrame(
        val utteranceId: String, override val at: Long, val rms: Float, val echo: Boolean = false,
    ) : LiveVoiceEvent

    data class Partial(val utteranceId: String, val text: String, override val at: Long) : LiveVoiceEvent
    data class Pause(val utteranceId: String, override val at: Long) : LiveVoiceEvent
    data class Final(val utteranceId: String, val text: String, override val at: Long) : LiveVoiceEvent
    data class SideSpeech(val utteranceId: String, override val at: Long) : LiveVoiceEvent
    data class TtsStart(val sentenceId: String, val durationMs: Long, override val at: Long) : LiveVoiceEvent
    data class TtsAudioFrame(
        val sentenceId: String, override val at: Long, val playedMs: Long,
        val totalMs: Long, val rms: Float,
    ) : LiveVoiceEvent

    data class TtsEnd(val sentenceId: String, override val at: Long) : LiveVoiceEvent
    data class Interrupt(override val at: Long, val reason: String = "user_interrupt") : LiveVoiceEvent
    data class Tick(override val at: Long) : LiveVoiceEvent
}

sealed interface LiveVoiceEffect {
    data class Listen(val until: Long, val continued: Boolean) : LiveVoiceEffect
    data class SubmitRequest(
        val text: String, val at: Long, val continuedWithoutWake: Boolean, val pausedMs: Long,
    ) : LiveVoiceEffect

    data class Speak(val sentenceId: String, val durationMs: Long, val at: Long) : LiveVoiceEffect
    data class StopAudio(val at: Long, val reason: String, val stopLatencyMs: Long = 0L) : LiveVoiceEffect
    data class CancelRemaining(val at: Long) : LiveVoiceEffect
    data class IgnoreEcho(val at: Long) : LiveVoiceEffect
    data class IgnoreNoWake(val at: Long) : LiveVoiceEffect
    data class AwaitContinuation(val at: Long, val bufferedChars: Int) : LiveVoiceEffect
    data class TtsFinished(val at: Long) : LiveVoiceEffect
    data class Ended(val at: Long) : LiveVoiceEffect
    data class LipFrame(val mouthOpen: Float, val at: Long) : LiveVoiceEffect
}

data class LiveConversationState(
    val active: Boolean = false,
    val listening: Boolean = true,
    val speaking: Boolean = false,
    val sentenceId: String = "",
    val lastPartial: String = "",
    val buffer: String = "",
    val paused: Boolean = false,
    val activeUntil: Long = 0L,
    val echoTailUntil: Long = 0L,
    val continuedWithoutWake: Boolean = false,
    val interruptedCount: Int = 0,
    val echoIgnoredCount: Int = 0,
    val voiceStyle: LiveVoiceStyle = LiveVoiceStyle(),
)

object LipSync {
    /** Normalized 0..1 mouth envelope from PCM float frames; deterministic and asset-free. */
    fun mouthOpenFromPcm(samples: FloatArray, floor: Float = 0.008f, ceiling: Float = 0.18f): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s * s
        val rms = sqrt(sum / samples.size).toFloat()
        if (rms <= floor) return 0f
        return ((rms - floor) / (ceiling - floor)).coerceIn(0f, 1f)
    }

    fun mouthOpenFromPcm16(bytes: ByteArray): Float {
        if (bytes.size < 2) return 0f
        val n = bytes.size / 2
        val samples = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[i * 2].toInt() and 0xff
            val hi = bytes[i * 2 + 1].toInt()
            samples[i] = ((hi shl 8) or lo).toShort() / 32768f
        }
        return mouthOpenFromPcm(samples)
    }

    fun mouthOpenFromShorts(
        samples: ShortArray, offset: Int = 0, count: Int = samples.size - offset,
        floor: Float = 0.008f, ceiling: Float = 0.18f,
    ): Float {
        val start = offset.coerceIn(0, samples.size)
        val n = count.coerceIn(0, samples.size - start)
        if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) {
            val v = samples[start + i] / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / n).toFloat()
        if (rms <= floor) return 0f
        return ((rms - floor) / (ceiling - floor)).coerceIn(0f, 1f)
    }

    /** Envelope for a window starting at [positionMs] in a 16 kHz mono PCM16 buffer. */
    fun mouthOpenAt(wavPcm16: ByteArray, positionMs: Long, sampleRate: Int = 16_000, windowMs: Int = 40): Float {
        if (wavPcm16.isEmpty() || positionMs < 0) return 0f
        val frame = (sampleRate * windowMs / 1000).coerceAtLeast(2) * 2
        val start = ((positionMs * sampleRate / 1000).toInt() * 2).coerceIn(0, maxOf(0, wavPcm16.size - 2))
        val end = (start + frame).coerceAtMost(wavPcm16.size)
        if (end <= start) return 0f
        return mouthOpenFromPcm16(wavPcm16.copyOfRange(start, end))
    }
}

object EchoSuppressor {
    /** Normalized correlation of microphone frame with the remembered playback reference. */
    fun correlation(mic: FloatArray, reference: FloatArray): Float {
        val n = minOf(mic.size, reference.size)
        if (n < 8) return 0f
        var dot = 0.0; var a = 0.0; var b = 0.0
        for (i in 0 until n) {
            dot += mic[i] * reference[i]
            a += mic[i] * mic[i]
            b += reference[i] * reference[i]
        }
        if (a < 1e-9 || b < 1e-9) return 0f
        return (abs(dot) / sqrt(a * b)).toFloat().coerceIn(0f, 1f)
    }

    fun isEcho(mic: FloatArray, reference: FloatArray, threshold: Float = 0.65f): Boolean =
        correlation(mic, reference) >= threshold
}

/**
 * Platform state machine for a continuous conversation: wake/active window,
 * pauses/corrections without early execution, barge-in with immediate audio/lip
 * stop, echo suppression, and continuation without repeating the wake name.
 * It is transport-agnostic; Android audio/WS adapters feed events and render
 * [visualState]. No domain data or tool authorization lives here.
 */
class LiveConversationController(
    private val activeWindowMs: Long = 45_000L,
    private val echoTailMs: Long = 250L,
    private val speechThreshold: Float = 0.012f,
) {
    private val _state = MutableStateFlow(LiveConversationState())
    val state: StateFlow<LiveConversationState> = _state.asStateFlow()
    private val _visual = MutableStateFlow(VisualSpeechState())
    val visualState: StateFlow<VisualSpeechState> = _visual.asStateFlow()

    private val buffer = StringBuilder()
    private var currentUtterance = ""
    private var turnWoke = false
    private var partialText = ""
    private var pausedAt = 0L
    private var pausedTotal = 0L
    private var ttsStartAt = 0L
    private var ttsDurationMs = 0L
    private var lastUserSpeechAt = 0L
    private val ignoredUtterances = LinkedHashSet<String>()
    private var lastFrameMouthOpen = 0f
    private var ttsFramesSeen = false

    private fun ignoreUtterance(utteranceId: String) {
        if (utteranceId.isBlank()) return
        ignoredUtterances.add(utteranceId)
        while (ignoredUtterances.size > 64) ignoredUtterances.remove(ignoredUtterances.first())
    }

    private fun isIgnored(utteranceId: String): Boolean = utteranceId.isNotBlank() && utteranceId in ignoredUtterances

    fun style(): LiveVoiceStyle = _state.value.voiceStyle

    fun setVoiceStyle(style: LiveVoiceStyle): LiveVoiceStyle {
        val bounded = style.clamped()
        _state.value = _state.value.copy(voiceStyle = bounded)
        return bounded
    }

    fun handle(event: LiveVoiceEvent): List<LiveVoiceEffect> {
        val s = _state.value
        return when (event) {
            is LiveVoiceEvent.Wake -> {
                buffer.clear(); partialText = ""; currentUtterance = ""; turnWoke = true; pausedAt = 0; pausedTotal = 0
                _state.value = s.copy(
                    active = true, listening = true, lastPartial = "", buffer = "", paused = false,
                    activeUntil = event.at + activeWindowMs, continuedWithoutWake = false,
                )
                listOf(LiveVoiceEffect.Listen(event.at + activeWindowMs, continued = false))
            }
            is LiveVoiceEvent.SpeechStart -> {
                val effects = mutableListOf<LiveVoiceEffect>()
                if (event.echo || (s.speaking && event.at <= s.echoTailUntil)) {
                    ignoreUtterance(event.utteranceId)
                    _state.value = s.copy(echoIgnoredCount = s.echoIgnoredCount + 1)
                    return listOf(LiveVoiceEffect.IgnoreEcho(event.at))
                }
                if (isIgnored(event.utteranceId)) return emptyList()
                val bargeIn = s.speaking
                if (bargeIn) {
                    effects += stopTts(event.at, "barge_in", interrupted = true)
                    _state.value = _state.value.copy(echoTailUntil = event.at + echoTailMs)
                    effects += LiveVoiceEffect.CancelRemaining(event.at)
                }
                val activeNow = bargeIn || (_state.value.active && event.at <= _state.value.activeUntil)
                if (!activeNow && !event.wakeMatched) {
                    ignoreUtterance(event.utteranceId)
                    return effects + LiveVoiceEffect.IgnoreNoWake(event.at)
                }
                if (event.wakeMatched) {
                    buffer.clear(); partialText = ""; currentUtterance = ""; pausedTotal = 0; pausedAt = 0; turnWoke = true
                } else if (currentUtterance.isBlank() && buffer.isEmpty()) {
                    turnWoke = false
                }
                currentUtterance = event.utteranceId
                lastUserSpeechAt = event.at
                val cur = _state.value
                _state.value = cur.copy(
                    active = true, listening = true, activeUntil = event.at + activeWindowMs,
                    paused = false, continuedWithoutWake = !turnWoke,
                )
                effects + LiveVoiceEffect.Listen(event.at + activeWindowMs, continued = !turnWoke)
            }
            is LiveVoiceEvent.AudioFrame -> {
                if (event.echo || (s.speaking && event.at <= s.echoTailUntil)) {
                    ignoreUtterance(event.utteranceId)
                    _state.value = s.copy(echoIgnoredCount = s.echoIgnoredCount + 1)
                    return listOf(LiveVoiceEffect.IgnoreEcho(event.at))
                }
                if (s.speaking && event.rms >= speechThreshold) {
                    val stopped = stopTts(event.at, "barge_in", interrupted = true)
                    _state.value = _state.value.copy(echoTailUntil = event.at + echoTailMs)
                    return listOf(stopped, LiveVoiceEffect.CancelRemaining(event.at))
                }
                if (s.active && currentUtterance.isNotBlank() && event.utteranceId == currentUtterance && !isIgnored(event.utteranceId)) {
                    lastUserSpeechAt = event.at
                    val cur = _state.value
                    _state.value = cur.copy(activeUntil = maxOf(cur.activeUntil, event.at + activeWindowMs))
                }
                emptyList()
            }
            is LiveVoiceEvent.Partial -> {
                if (event.utteranceId != currentUtterance || currentUtterance.isBlank() || isIgnored(event.utteranceId)) return emptyList()
                partialText = event.text
                lastUserSpeechAt = event.at
                val cur = _state.value
                _state.value = cur.copy(lastPartial = event.text, activeUntil = maxOf(cur.activeUntil, event.at + activeWindowMs))
                emptyList()
            }
            is LiveVoiceEvent.Pause -> {
                if (event.utteranceId != currentUtterance || currentUtterance.isBlank() || isIgnored(event.utteranceId)) return emptyList()
                pausedAt = event.at
                lastUserSpeechAt = event.at
                val cur = _state.value
                _state.value = cur.copy(paused = true, activeUntil = maxOf(cur.activeUntil, event.at + activeWindowMs))
                return listOf(LiveVoiceEffect.AwaitContinuation(event.at, buffer.length + partialText.length))
            }
            is LiveVoiceEvent.Final -> {
                // Side speech, echo and repeated/stale finals can never submit or duplicate a request.
                if (isIgnored(event.utteranceId)) return emptyList()
                if (event.utteranceId.isBlank() || currentUtterance.isBlank() || event.utteranceId != currentUtterance) {
                    return if (!s.active) listOf(LiveVoiceEffect.IgnoreNoWake(event.at)) else emptyList()
                }
                val cur = _state.value
                if (!cur.active) return listOf(LiveVoiceEffect.IgnoreNoWake(event.at))
                val text = event.text.trim()
                if (text.isNotEmpty()) {
                    if (buffer.isNotEmpty()) buffer.append(' ')
                    buffer.append(text)
                }
                if (pausedAt > 0 && event.at >= pausedAt) {
                    pausedTotal += (event.at - pausedAt)
                    pausedAt = 0
                }
                val full = buffer.toString().trim()
                val continued = !turnWoke
                val finishedUtterance = event.utteranceId
                buffer.clear(); partialText = ""; currentUtterance = ""
                ignoreUtterance(finishedUtterance)
                _state.value = cur.copy(
                    lastPartial = "", buffer = "", paused = false, activeUntil = event.at + activeWindowMs,
                    continuedWithoutWake = false,
                )
                if (full.isBlank()) emptyList()
                else listOf(LiveVoiceEffect.SubmitRequest(full, event.at, continued, pausedTotal))
            }
            is LiveVoiceEvent.SideSpeech -> {
                ignoreUtterance(event.utteranceId)
                emptyList()
            }
            is LiveVoiceEvent.TtsStart -> {
                ttsStartAt = event.at
                ttsDurationMs = event.durationMs.coerceAtLeast(1L)
                ttsFramesSeen = false
                lastFrameMouthOpen = 0f
                lastUserSpeechAt = event.at
                _state.value = s.copy(
                    speaking = true, sentenceId = event.sentenceId, listening = true,
                    active = true, activeUntil = maxOf(s.activeUntil, event.at + event.durationMs + activeWindowMs),
                )
                _visual.value = VisualSpeechState(speaking = true, mouthOpen = 0f)
                listOf(LiveVoiceEffect.Speak(event.sentenceId, event.durationMs, event.at))
            }
            is LiveVoiceEvent.TtsAudioFrame -> {
                if (!s.speaking || s.sentenceId != event.sentenceId) return emptyList()
                val fromFrame = LipSync.mouthOpenFromPcm(FloatArray(16) { i ->
                    // The frame carries RMS, not raw samples; shape it into a light envelope.
                    val phase = ((event.playedMs + i * 4) % 160L) / 160f
                    event.rms * (0.65f + 0.35f * kotlin.math.sin(phase * Math.PI * 2).toFloat())
                })
                val mouth = lipEnvelope(event.playedMs, event.totalMs, fromFrame)
                lastFrameMouthOpen = mouth
                ttsFramesSeen = true
                _visual.value = VisualSpeechState(speaking = true, mouthOpen = mouth)
                listOf(LiveVoiceEffect.LipFrame(mouth, event.at))
            }
            is LiveVoiceEvent.TtsEnd -> {
                if (!s.speaking || (event.sentenceId.isNotBlank() && s.sentenceId != event.sentenceId)) return emptyList()
                ttsFramesSeen = false
                lastFrameMouthOpen = 0f
                _state.value = s.copy(speaking = false, sentenceId = "", echoTailUntil = event.at + echoTailMs)
                _visual.value = VisualSpeechState(speaking = false, mouthOpen = 0f)
                listOf(LiveVoiceEffect.TtsFinished(event.at))
            }
            is LiveVoiceEvent.Interrupt -> {
                val cur = _state.value
                if (!cur.speaking) return emptyList()
                val stopped = stopTts(event.at, event.reason, interrupted = true)
                _state.value = _state.value.copy(echoTailUntil = event.at + echoTailMs)
                listOf(stopped, LiveVoiceEffect.CancelRemaining(event.at))
            }
            is LiveVoiceEvent.Tick -> {
                if (s.speaking && event.at > s.echoTailUntil) {
                    val elapsed = (event.at - ttsStartAt).coerceAtLeast(0L)
                    if (ttsDurationMs > 0 && elapsed >= ttsDurationMs) {
                        ttsFramesSeen = false
                        lastFrameMouthOpen = 0f
                        _state.value = s.copy(speaking = false, sentenceId = "", echoTailUntil = event.at + echoTailMs)
                        _visual.value = VisualSpeechState(speaking = false, mouthOpen = 0f)
                        listOf(LiveVoiceEffect.TtsFinished(event.at))
                    } else if (ttsFramesSeen) {
                        emptyList()
                    } else {
                        val mouth = if (ttsDurationMs > 0) lipEnvelope(elapsed, ttsDurationMs, 0.65f) else 0f
                        _visual.value = VisualSpeechState(speaking = true, mouthOpen = mouth)
                        listOf(LiveVoiceEffect.LipFrame(mouth, event.at))
                    }
                } else if (s.active && event.at > s.activeUntil) {
                    // An open utterance is still being spoken; the continuation window must not cut it off.
                    if (currentUtterance.isNotBlank() && !isIgnored(currentUtterance)) {
                        _state.value = s.copy(activeUntil = event.at + activeWindowMs)
                        return emptyList()
                    }
                    _state.value = s.copy(active = false, continuedWithoutWake = false)
                    listOf(LiveVoiceEffect.Ended(event.at))
                } else emptyList()
            }
        }
    }

    private fun lipEnvelope(positionMs: Long, totalMs: Long, base: Float): Float {
        if (positionMs < 0 || totalMs <= 0 || positionMs > totalMs) return 0f
        // Subtle articulatory pulses; stops at 0 immediately when playback ends.
        val pulse = 0.55f + 0.45f * abs(kotlin.math.sin(positionMs / 92.0)).toFloat()
        return (base * pulse).coerceIn(0f, 1f)
    }

    private fun stopTts(at: Long, reason: String, interrupted: Boolean): LiveVoiceEffect.StopAudio {
        val cur = _state.value
        val latency = if (ttsStartAt > 0) (at - ttsStartAt).coerceAtLeast(0L) else 0L
        ttsFramesSeen = false
        lastFrameMouthOpen = 0f
        _state.value = cur.copy(
            speaking = false, sentenceId = "", echoTailUntil = at + echoTailMs,
            interruptedCount = cur.interruptedCount + if (interrupted) 1 else 0,
        )
        _visual.value = VisualSpeechState(speaking = false, mouthOpen = 0f)
        return LiveVoiceEffect.StopAudio(at, reason, latency)
    }

    /** Sampler for UI animation; follows actual TTS audio frames and is 0 on silence/stop. */
    fun visualAt(nowMs: Long): VisualSpeechState {
        val cur = _state.value
        if (!cur.speaking || ttsStartAt <= 0) return VisualSpeechState(speaking = false, mouthOpen = 0f)
        val elapsed = nowMs - ttsStartAt
        if (ttsDurationMs > 0 && elapsed > ttsDurationMs) return VisualSpeechState(speaking = false, mouthOpen = 0f)
        if (ttsFramesSeen) {
            return VisualSpeechState(speaking = true, mouthOpen = lastFrameMouthOpen.coerceIn(0f, 1f))
        }
        return VisualSpeechState(speaking = true, mouthOpen = 0f)
    }

    /** Position-independent snapshot for process/activity continuity checks. */
    fun exportSnapshot(): String = buildString {
        val s = _state.value
        append("v1|").append(s.active).append('|').append(s.activeUntil).append('|')
        append(s.continuedWithoutWake).append('|').append(s.voiceStyle.rate).append('|')
        append(s.voiceStyle.expressiveness).append('|').append(s.voiceStyle.volume).append('|')
        append(s.echoTailUntil)
    }

    fun restoreSnapshot(raw: String) {
        val p = raw.split('|')
        if (p.size < 8 || p[0] != "v1") return
        val style = LiveVoiceStyle(
            p[4].toFloatOrNull() ?: 1f,
            p[5].toFloatOrNull() ?: 0.5f,
            p[6].toFloatOrNull() ?: 1f,
        ).clamped()
        _state.value = _state.value.copy(
            active = p[1].toBooleanStrictOrNull() ?: false,
            activeUntil = p[2].toLongOrNull() ?: 0L,
            continuedWithoutWake = p[3].toBooleanStrictOrNull() ?: false,
            voiceStyle = style,
            echoTailUntil = p[7].toLongOrNull() ?: 0L,
        )
    }
}
