package dev.afina.core.observability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricsRegistryTest {
    @Test fun percentilesAreComputedOverTheRetainedWindow() {
        val metrics = MetricsRegistry(maxSamples = 10)
        (1..20).forEach { metrics.observe("stage", it.toDouble()) }
        val timing = metrics.timing("stage")
        assertEquals(10.0, timing.getValue("count"), 0.0)
        assertEquals(15.0, timing.getValue("p50"), 0.0)
        assertEquals(19.0, timing.getValue("p95"), 0.0)
        assertEquals(20.0, timing.getValue("max"), 0.0)
    }

    @Test fun emptyTimingHasNoPercentiles() {
        assertTrue(MetricsRegistry().timing("missing").isEmpty())
    }
}
