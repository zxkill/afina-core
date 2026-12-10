package dev.afina.core.observability

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

/**
 * Small dependency-free metrics registry: counters, gauges and bounded timing
 * samples. Percentiles are computed over the retained window and are intended
 * for diagnostics, not for billing.
 */
class MetricsRegistry(private val maxSamples: Int = 2048) {
    private val counters = ConcurrentHashMap<String, LongAdder>()
    private val gauges = ConcurrentHashMap<String, Double>()
    private val timings = ConcurrentHashMap<String, ConcurrentLinkedQueue<Double>>()
    private val startedAt = System.currentTimeMillis()

    fun inc(name: String, delta: Long = 1) {
        counters.computeIfAbsent(name) { LongAdder() }.add(delta)
    }

    fun gauge(name: String, value: Double) {
        gauges[name] = value
    }

    fun gauge(name: String, value: Long) = gauge(name, value.toDouble())
    fun gauge(name: String, value: Int) = gauge(name, value.toDouble())

    fun observe(name: String, ms: Double) {
        val q = timings.computeIfAbsent(name) { ConcurrentLinkedQueue() }
        q.add(ms)
        while (q.size > maxSamples) q.poll()
    }

    fun counter(name: String): Long = counters[name]?.sum() ?: 0

    fun timing(name: String): Map<String, Double> {
        val values = timings[name]?.toList()?.sorted() ?: return emptyMap()
        if (values.isEmpty()) return emptyMap()
        fun p(q: Double): Double {
            val idx = ((values.size - 1) * q).toInt().coerceIn(0, values.lastIndex)
            return values[idx]
        }
        return mapOf(
            "count" to values.size.toDouble(),
            "p50" to p(0.50), "p95" to p(0.95), "p99" to p(0.99),
            "max" to values.last(), "mean" to values.average(),
        )
    }

    fun snapshot(): Map<String, Any> = mapOf(
        "uptimeMs" to (System.currentTimeMillis() - startedAt),
        "counters" to counters.mapValues { it.value.sum() },
        "gauges" to gauges.toMap(),
        "timings" to timings.keys.associateWith { timing(it) },
    )
}

class ErrorRing(private val capacity: Int = 100) {
    private val items = ArrayDeque<String>()

    @Synchronized
    fun add(message: String) {
        items.addLast(message.take(1000))
        while (items.size > capacity) items.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<String> = items.toList()
}

class TraceTimer {
    private val start = System.nanoTime()
    private val marks = LinkedHashMap<String, Double>()
    private var last = start

    fun mark(name: String) {
        val now = System.nanoTime()
        marks[name] = (now - last) / 1e6
        last = now
    }

    fun totalMs(): Double = (System.nanoTime() - start) / 1e6
    fun marks(): Map<String, Double> = marks.toMap()
}

class Counters {
    val requests = AtomicLong()
    val errors = AtomicLong()
}
