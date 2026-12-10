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

    @Synchronized
    fun clear() {
        write = 0
        size = 0
    }
}
