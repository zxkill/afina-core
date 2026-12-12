package dev.afina.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHealthTrackerTest {
    private var now = 1_000_000L
    private val tracker = ProviderHealthTracker(clock = { now })

    @Test fun authRefusalSkipsProviderForTenMinutes() {
        tracker.markFailure("primary", "http_403", "forbidden")
        assertFalse(tracker.canAttempt("primary"))
        now += 10 * 60_000 - 1
        assertFalse(tracker.canAttempt("primary"))
        now += 1
        assertTrue(tracker.canAttempt("primary"))
    }

    @Test fun rateLimitHonorsRetryAfter() {
        tracker.markFailure("primary", "http_429", "slow down", retryAfterMs = 5_000)
        assertFalse(tracker.canAttempt("primary"))
        now += 5_000
        assertTrue(tracker.canAttempt("primary"))
    }

    @Test fun serverErrorsBackOffAndCap() {
        val first = tracker.markFailure("primary", "http_500", "boom")
        assertEquals(30_000, first.cooldownUntil - now)
        now = first.cooldownUntil
        val second = tracker.markFailure("primary", "http_500", "boom")
        assertEquals(60_000, second.cooldownUntil - now)
        now = second.cooldownUntil
        val third = tracker.markFailure("primary", "http_500", "boom")
        assertEquals(120_000, third.cooldownUntil - now)
        now = third.cooldownUntil
        var state = tracker.markFailure("primary", "http_500", "boom")
        repeat(6) {
            now = state.cooldownUntil
            state = tracker.markFailure("primary", "http_500", "boom")
        }
        assertTrue(state.cooldownUntil - now <= 5 * 60_000)
    }

    @Test fun successClearsFailuresAndCooldown() {
        tracker.markFailure("primary", "http_500", "boom")
        tracker.markSuccess("primary")
        val state = tracker.state("primary")
        assertEquals(0, state.failures)
        assertEquals(0, state.cooldownUntil)
        assertTrue(tracker.canAttempt("primary"))
    }

    @Test fun scorePrefersQualityAndPenalizesLatencyAndFailures() {
        tracker.markSuccess("fast", 400.0)
        tracker.markSuccess("slow", 4_000.0)
        assertTrue(tracker.score("fast", 0.8) > tracker.score("slow", 0.8))
        tracker.markFailure("fast", "http_500", "boom")
        assertTrue(tracker.score("slow", 0.8) > tracker.score("fast", 0.8))
    }
}
