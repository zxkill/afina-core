package dev.afina.core.wake

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import androidx.core.content.ContextCompat
import dev.afina.core.StreamingVadSession
import dev.afina.core.storage.SettingsRegistry
import dev.afina.core.ui.wakeAudioSource

/** One capture lifetime. Stop interrupts read, only the reader closes native resources. */
internal interface WakeInput : AutoCloseable {
    val loadMs: Double
    val echoCancel: Boolean get() = false
    val gainControl: Boolean get() = false
    fun read(buffer: ShortArray): Int
    fun accept(window: FloatArray): List<StreamingVadSession.Segment>
    fun reset()
    /** Separate short-segment VAD for barge-in; never used by the wake path. */
    fun acceptStop(window: FloatArray): List<StreamingVadSession.Segment> = accept(window)
    fun resetStop() = reset()
    fun stop()
}

internal class AndroidWakeInput(context: Context, settings: SettingsRegistry) : WakeInput {
    private val vad = StreamingVadSession(
        context, threshold = settings.getFloat("wake_sensitivity"),
        minSilence = settings.getInt("wake_end_silence_ms") / 1000f,
        maxSpeech = settings.getInt("wake_max_segment_ms") / 1000f,
    )
    private val stopVad = StreamingVadSession(
        context,
        threshold = (settings.getFloat("wake_sensitivity") - 0.1f).coerceAtLeast(0.3f),
        minSilence = 0.30f,
        minSpeech = 0.15f,
        maxSpeech = 2.0f,
    )
    private val record: AudioRecord
    private var aec: AcousticEchoCanceler? = null
    private var agc: AutomaticGainControl? = null
    override val loadMs: Double
    override val echoCancel: Boolean get() = aec != null
    override val gainControl: Boolean get() = agc != null

    init {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) { "record_permission_denied" }
        var opened: AudioRecord? = null
        try {
            loadMs = vad.load() + stopVad.load()
            val min = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            record = AudioRecord(wakeAudioSource(settings.getEnum("wake_source")),
                16_000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, 16_000))
            opened = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "audio_record_not_initialized" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "audio_record_not_recording" }
            if (settings.getBool("wake_aec")) runCatching { enableAec() }
            if (settings.getBool("wake_agc")) runCatching { enableAgc() }
        } catch (e: Throwable) {
            runCatching { aec?.release() }
            runCatching { agc?.release() }
            aec = null
            agc = null
            opened?.release()
            vad.release()
            stopVad.release()
            throw e
        }
    }

    /**
     * The playback speaker is the far end of the echo path; AEC keeps Afina's
     * own TTS out of the stop-word transcript. Devices without the effect keep
     * working, just with less robust barge-in.
     */
    private fun enableAec() {
        if (!AcousticEchoCanceler.isAvailable()) return
        val effect = runCatching { AcousticEchoCanceler.create(record.audioSessionId) }
            .getOrNull() ?: return
        val enabled = runCatching {
            effect.enabled = true
            effect.enabled
        }.getOrDefault(false)
        if (enabled) {
            aec = effect
        } else {
            runCatching { effect.release() }
        }
    }

    /** Lifts quiet far-field speech so the stop VAD still sees a normal level. */
    private fun enableAgc() {
        if (!AutomaticGainControl.isAvailable()) return
        val effect = runCatching { AutomaticGainControl.create(record.audioSessionId) }
            .getOrNull() ?: return
        val enabled = runCatching {
            effect.enabled = true
            effect.enabled
        }.getOrDefault(false)
        if (enabled) {
            agc = effect
        } else {
            runCatching { effect.release() }
        }
    }

    override fun read(buffer: ShortArray) = record.read(buffer, 0, buffer.size)
    override fun accept(window: FloatArray) = vad.accept(window)
    override fun acceptStop(window: FloatArray) = stopVad.accept(window)
    override fun reset() = vad.reset()
    override fun resetStop() = stopVad.reset()
    override fun stop() = record.stop()
    override fun close() {
        runCatching { aec?.release() }
        runCatching { agc?.release() }
        aec = null
        agc = null
        runCatching { stop() }
        try {
            record.release()
        } finally {
            vad.release()
            stopVad.release()
        }
    }
}
