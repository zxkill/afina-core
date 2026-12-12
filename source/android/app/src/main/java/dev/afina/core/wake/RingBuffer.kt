package dev.afina.core.wake

/** Fixed-size ring of 16 kHz mono samples. */
class RingBuffer(private val capacity: Int) {
    private val data = FloatArray(capacity)
    private var write = 0
    private var size = 0

    @Synchronized
    fun append(frame: FloatArray) {
        for (value in frame) {
            data[write] = value
            write = (write + 1) % capacity
            if (size < capacity) size++
        }
    }

    /** Returns up to [count] newest samples in chronological order. */
    @Synchronized
    fun last(count: Int): FloatArray {
        val n = count.coerceIn(0, size)
        val out = FloatArray(n)
        val start = (write - n + capacity) % capacity
        for (i in 0 until n) out[i] = data[(start + i) % capacity]
        return out
    }

    /** Keep pre-roll, excluding the silence that made VAD emit this segment. */
    @Synchronized
    fun withPreRoll(segment: FloatArray, samplesSinceStart: Int, preRoll: Int): FloatArray {
        if (preRoll <= 0 || samplesSinceStart !in segment.size until size) return segment
        val count = minOf(preRoll, size - samplesSinceStart)
        val start = (write - samplesSinceStart - count + capacity) % capacity
        val result = FloatArray(count + segment.size)
        for (i in 0 until count) result[i] = data[(start + i) % capacity]
        segment.copyInto(result, count)
        return result
    }

    @Synchronized
    fun clear() {
        write = 0
        size = 0
    }
}
