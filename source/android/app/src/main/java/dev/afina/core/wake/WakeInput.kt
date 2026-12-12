package dev.afina.core.wake

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dev.afina.core.StreamingVadSession
import dev.afina.core.storage.SettingsRegistry

/** One capture lifetime. Stop interrupts read, only the reader closes native resources. */
internal interface WakeInput : AutoCloseable {
    val loadMs: Double
    fun read(buffer: ShortArray): Int
    fun accept(window: FloatArray): List<StreamingVadSession.Segment>
    fun reset()
    fun stop()
}

internal class AndroidWakeInput(context: Context, settings: SettingsRegistry) : WakeInput {
    private val vad = StreamingVadSession(
        context, threshold = settings.getFloat("wake_sensitivity"),
        maxSpeech = settings.getInt("wake_max_segment_ms") / 1000f,
    )
    private val record: AudioRecord
    override val loadMs: Double

    init {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) { "record_permission_denied" }
        var opened: AudioRecord? = null
        try {
            loadMs = vad.load()
            val source = when (settings.getEnum("wake_source")) {
                "MIC" -> MediaRecorder.AudioSource.MIC
                "UNPROCESSED" -> MediaRecorder.AudioSource.UNPROCESSED
                "VOICE_COMMUNICATION" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            }
            val min = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            record = AudioRecord(source, 16_000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, 16_000))
            opened = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "audio_record_not_initialized" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "audio_record_not_recording" }
        } catch (e: Throwable) {
            opened?.release()
            vad.release()
            throw e
        }
    }

    override fun read(buffer: ShortArray) = record.read(buffer, 0, buffer.size)
    override fun accept(window: FloatArray) = vad.accept(window)
    override fun reset() = vad.reset()
    override fun stop() = record.stop()
    override fun close() {
        runCatching { stop() }
        try { record.release() } finally { vad.release() }
    }
}
