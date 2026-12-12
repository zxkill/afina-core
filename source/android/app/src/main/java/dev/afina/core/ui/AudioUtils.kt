package dev.afina.core.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import dev.afina.core.WavReader
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Small push-to-talk recorder used by the Compose UI and voice onboarding. */
class VoiceCapture(
    private val context: Context,
    private val source: Int = MediaRecorder.AudioSource.MIC,
) {
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()
    @Volatile var recording = false
        private set
    @Volatile var level = 0f
        private set

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start(): Boolean {
        if (recording || !hasPermission()) return false
        val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); return false
        }
        pcm.reset(); recorder = rec; recording = true; rec.startRecording()
        thread = Thread {
            val buf = ShortArray(800)
            while (recording) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    var sum = 0.0
                    val bytes = ByteArray(n * 2)
                    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) {
                        bb.putShort(buf[i]); sum += buf[i].toDouble() * buf[i]
                    }
                    level = (Math.sqrt(sum / n) / 32768.0).toFloat().coerceIn(0f, 1f)
                    synchronized(pcm) { pcm.write(bytes) }
                }
            }
        }.also { it.start() }
        return true
    }

    fun stop(): ByteArray? {
        if (!recording) return null
        recording = false
        try { recorder?.stop() } catch (_: Throwable) {}
        try { thread?.join(800) } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null; thread = null; level = 0f
        val data = synchronized(pcm) { pcm.toByteArray() }
        return if (data.size < 16000) null else pcm16Wav(data, 16000)
    }

    fun cancel() {
        recording = false
        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null; thread = null; level = 0f; pcm.reset()
    }
}

fun wakeAudioSource(name: String): Int = when (name) {
    "MIC" -> MediaRecorder.AudioSource.MIC
    "UNPROCESSED" -> MediaRecorder.AudioSource.UNPROCESSED
    "VOICE_COMMUNICATION" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
    else -> MediaRecorder.AudioSource.VOICE_RECOGNITION
}

fun pcm16Wav(pcm: ByteArray, sampleRate: Int): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray(Charsets.US_ASCII))
    header.putInt(36 + pcm.size)
    header.put("WAVE".toByteArray(Charsets.US_ASCII))
    header.put("fmt ".toByteArray(Charsets.US_ASCII))
    header.putInt(16)
    header.putShort(1)
    header.putShort(1)
    header.putInt(sampleRate)
    header.putInt(sampleRate * 2)
    header.putShort(2)
    header.putShort(16)
    header.put("data".toByteArray(Charsets.US_ASCII))
    header.putInt(pcm.size)
    return header.array() + pcm
}

private val playbackLock = Object()
@Volatile private var playbackTrack: AudioTrack? = null
@Volatile private var playbackPaused = false
@Volatile private var playbackStopped = false
private var playbackGeneration = 0L

fun playWavAsync(bytes: ByteArray) {
    Thread { playWavBlocking(bytes) }.start()
}

fun playWavBlocking(bytes: ByteArray, onLevel: ((Float) -> Unit)? = null) {
    val generation = synchronized(playbackLock) {
        playbackGeneration++
        playbackPaused = false
        playbackStopped = false
        playbackGeneration
    }
    var track: AudioTrack? = null
    try {
        val wav = WavReader.read(bytes)
        val pcm = ShortArray(wav.samples.size) {
            (wav.samples[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val min = AudioTrack.getMinBufferSize(wav.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        track = AudioTrack(
            AudioManager.STREAM_MUSIC, wav.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT, min, AudioTrack.MODE_STREAM,
        )
        playbackTrack = track
        track.play()
        val chunk = 1024
        var offset = 0
        while (offset < pcm.size) {
            synchronized(playbackLock) {
                while (playbackPaused && !playbackStopped && generation == playbackGeneration) {
                    playbackLock.wait(50)
                }
                if (playbackStopped || generation != playbackGeneration) {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                    if (playbackTrack === track) playbackTrack = null
                    onLevel?.invoke(0f)
                    return
                }
            }
            val count = minOf(chunk, pcm.size - offset)
            if (onLevel != null) {
                var sum = 0.0
                for (i in offset until offset + count) sum += pcm[i].toDouble() * pcm[i]
                onLevel((Math.sqrt(sum / count) / 32768.0).toFloat().coerceIn(0f, 1f))
            }
            track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING)
            offset += count
        }
        track.stop(); track.release()
        if (playbackTrack === track) playbackTrack = null
        onLevel?.invoke(0f)
        android.util.Log.i("AudioUtils", "played ${pcm.size} frames at ${wav.sampleRate} Hz")
    } catch (e: Throwable) {
        runCatching { track?.release() }
        if (playbackTrack === track) playbackTrack = null
        onLevel?.invoke(0f)
        val cancelled = synchronized(playbackLock) {
            playbackStopped || generation != playbackGeneration
        }
        if (!cancelled) {
            android.util.Log.e("AudioUtils", "playback failed: ${e.message}", e)
        }
    }
}

/** Holds the current TTS chunk so the microphone can listen without echo. */
fun pausePlayback() {
    synchronized(playbackLock) {
        if (playbackTrack != null && !playbackStopped) playbackPaused = true
    }
}

fun resumePlayback() {
    synchronized(playbackLock) {
        playbackPaused = false
        playbackLock.notifyAll()
    }
}

fun stopPlayback() {
    val track: AudioTrack?
    synchronized(playbackLock) {
        playbackStopped = true
        playbackPaused = false
        playbackGeneration++
        playbackLock.notifyAll()
        track = playbackTrack
        playbackTrack = null
    }
    try { track?.pause(); track?.flush(); track?.release() } catch (_: Throwable) {}
}
