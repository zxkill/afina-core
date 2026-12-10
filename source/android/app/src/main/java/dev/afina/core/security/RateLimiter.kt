package dev.afina.core.security

import java.util.concurrent.ConcurrentHashMap

/**
 * Token bucket rate limiter. Separate buckets are used for unauthenticated
 * registration/login attempts and for authenticated device traffic.
 */
class TokenBucketRateLimiter(
    private val capacity: Double = 120.0,
    private val refillPerSecond: Double = 2.0,
) {
    private class Bucket(var tokens: Double, var updatedAt: Long)

    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun allow(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val b = buckets.computeIfAbsent(key) { Bucket(capacity, now) }
        synchronized(b) {
            val elapsed = (now - b.updatedAt).coerceAtLeast(0) / 1000.0
            b.tokens = (b.tokens + elapsed * refillPerSecond).coerceAtMost(capacity)
            b.updatedAt = now
            if (b.tokens < 1.0) return false
            b.tokens -= 1.0
            return true
        }
    }

    fun retryAfterSeconds(key: String): Int = 1

    fun cleanup(olderThanMs: Long = 10 * 60_000, now: Long = System.currentTimeMillis()) {
        buckets.entries.removeIf { now - it.value.updatedAt > olderThanMs }
    }
}

class ReplayGuard(private val store: dev.afina.core.storage.CoreStore) {
    sealed class Result {
        data object Ok : Result()
        data class Rejected(val code: String, val message: String) : Result()
    }

    /**
     * A request is bound to (device, requestId, nonce, timestamp). Nonces are
     * persisted so a process restart does not reopen the replay window. The
     * requestId is also checked, because a retry with a fresh nonce must not
     * execute a state-changing command twice.
     */
    fun check(deviceId: String, requestId: String, nonce: String, timestampMs: Long): Result {
        synchronized(this) {
            if (requestId.isBlank() || requestId.length > 128) {
                return Result.Rejected("bad_request_id", "X-Request-Id is required (max 128 chars)")
            }
            if (nonce.isBlank() || nonce.length > 128) {
                return Result.Rejected("bad_nonce", "X-Nonce is required (max 128 chars)")
            }
            val now = System.currentTimeMillis()
            if (kotlin.math.abs(now - timestampMs) > 120_000) {
                return Result.Rejected("stale_timestamp", "X-Timestamp is outside the 120 s window")
            }
            if (store.getSetting("rid:$deviceId:$requestId") != null) {
                return Result.Rejected("replay", "requestId was already used")
            }
            if (!store.acceptNonce(deviceId, nonce, timestampMs)) {
                return Result.Rejected("replay", "nonce reused or timestamp too old")
            }
            store.setSetting("rid:$deviceId:$requestId", now.toString())
            store.setSetting("rid_cleanup", now.toString())
            if (now / 60_000 != (now - 1) / 60_000) store.cleanupReplayIds()
            return Result.Ok
        }
    }
}
