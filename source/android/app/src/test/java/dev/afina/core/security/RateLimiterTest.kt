package dev.afina.core.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RateLimiterTest {
    @Test fun bucketStopsBurstAndRefills() {
        val rl = TokenBucketRateLimiter(capacity = 3.0, refillPerSecond = 1.0)
        val t = 1_000_000L
        assertTrue(rl.allow("k", t))
        assertTrue(rl.allow("k", t))
        assertTrue(rl.allow("k", t))
        assertFalse(rl.allow("k", t))
        assertTrue(rl.allow("k", t + 1000))
        assertFalse(rl.allow("k", t + 1000))
    }
}
