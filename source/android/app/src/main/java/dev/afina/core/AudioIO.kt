package dev.afina.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

data class WavData(val samples: FloatArray, val sampleRate: Int)

object WavReader {
    fun read(file: File): WavData = read(file.readBytes())

    fun read(bytes: ByteArray): WavData {
        require(bytes.size >= 44) { "WAV too short" }
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") { "not RIFF" }
        require(String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not WAVE" }
        var pos = 12
        var fmt = -1
        var channels = 1
        var sampleRate = 16000
        var bits = 16
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val len = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val body = pos + 8
            if (id == "fmt ") {
                fmt = ByteBuffer.wrap(bytes, body, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                channels = ByteBuffer.wrap(bytes, body + 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
                sampleRate = ByteBuffer.wrap(bytes, body + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                bits = ByteBuffer.wrap(bytes, body + 14, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
            } else if (id == "data") {
                dataOff = body
                dataLen = len.coerceAtMost(bytes.size - body)
            }
            pos = body + len + (len and 1)
        }
        require(fmt == 1 || fmt == 3) { "unsupported WAV format $fmt" }
        require(dataOff >= 0) { "no data chunk" }
        val bytesPerSample = bits / 8
        val n = dataLen / (bytesPerSample * channels)
        val out = FloatArray(n)
        val bb = ByteBuffer.wrap(bytes, dataOff, dataLen).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += when (bits) {
                    16 -> bb.short.toInt() / 32768f
                    32 -> if (fmt == 3) bb.float else bb.int / 2147483648f
                    8 -> ((bb.get().toInt() and 0xff) - 128) / 128f
                    else -> error("unsupported bits=$bits")
                }
            }
            out[i] = sum / channels
        }
        return WavData(out, sampleRate)
    }
}

object Resampler {
    fun to16k(samples: FloatArray, sampleRate: Int): FloatArray {
        if (sampleRate == 16000) return samples
        val ratio = 16000.0 / sampleRate
        val n = (samples.size * ratio).roundToInt().coerceAtLeast(1)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val x = i / ratio
            val i0 = x.toInt().coerceIn(0, samples.lastIndex)
            val i1 = (i0 + 1).coerceAtMost(samples.lastIndex)
            val f = (x - i0).toFloat()
            out[i] = samples[i0] * (1 - f) + samples[i1] * f
        }
        return out
    }

    fun to16kMono(samples: FloatArray, sampleRate: Int, channels: Int): FloatArray {
        val mono = if (channels <= 1) samples else FloatArray(samples.size / channels) { i ->
            var s = 0f
            for (c in 0 until channels) s += samples[i * channels + c]
            s / channels
        }
        return to16k(mono, sampleRate)
    }
}

fun FloatArray.wavBytes(sampleRate: Int): ByteArray {
    val data = ByteArray(size * 2)
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    for (s in this) bb.putShort((s.coerceIn(-1f, 1f) * 32767).roundToInt().toShort())
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray(Charsets.US_ASCII))
    header.putInt(36 + data.size)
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
    header.putInt(data.size)
    return header.array() + data
}
