package dev.afina.core.llm

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-local circuit breaker for LLM provider profiles.
 *
 * The tracker never stores prompts, completions, tool arguments or keys. It
 * only remembers the last failure code, timestamps and a bounded cooldown so a
 * request after a network refusal does not wait for the same timeout again.
 * A successful call clears the cooldown immediately.
 */
class ProviderHealthTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val authCooldownMs: Long = 10 * 60_000,
    private val rateLimitCooldownMs: Long = 60_000,
    private val clientErrorCooldownMs: Long = 2 * 60_000,
    private val baseBackoffMs: Long = 30_000,
    private val maxBackoffMs: Long = 5 * 60_000,
) {
    data class State(
        val failures: Int = 0,
        val successes: Int = 0,
        val cooldownUntil: Long = 0,
        val lastCode: String = "",
        val lastError: String = "",
        val lastFailureAt: Long = 0,
        val lastSuccessAt: Long = 0,
        val ewmaFirstTokenMs: Double = 0.0,
    ) {
        fun cooling(now: Long = System.currentTimeMillis()): Boolean = cooldownUntil > now
        fun remainingMs(now: Long = System.currentTimeMillis()): Long =
            (cooldownUntil - now).coerceAtLeast(0)
    }

    private data class MutableState(
        var failures: Int = 0,
        var successes: Int = 0,
        var cooldownUntil: Long = 0,
        var lastCode: String = "",
        var lastError: String = "",
        var lastFailureAt: Long = 0,
        var lastSuccessAt: Long = 0,
        var ewmaFirstTokenMs: Double = 0.0,
    )

    private val states = ConcurrentHashMap<String, MutableState>()

    fun state(providerId: String): State {
        val s = states[providerId] ?: return State()
        return synchronized(s) {
            State(
                failures = s.failures,
                successes = s.successes,
                cooldownUntil = s.cooldownUntil,
                lastCode = s.lastCode,
                lastError = s.lastError,
                lastFailureAt = s.lastFailureAt,
                lastSuccessAt = s.lastSuccessAt,
                ewmaFirstTokenMs = s.ewmaFirstTokenMs,
            )
        }
    }

    fun canAttempt(providerId: String, now: Long = clock()): Boolean =
        !state(providerId).cooling(now)

    fun markSuccess(providerId: String, firstTokenMs: Double? = null, now: Long = clock()) {
        val s = states.computeIfAbsent(providerId) { MutableState() }
        synchronized(s) {
            s.failures = 0
            s.successes += 1
            s.cooldownUntil = 0
            s.lastCode = ""
            s.lastError = ""
            s.lastSuccessAt = now
            if (firstTokenMs != null && firstTokenMs > 0) {
                s.ewmaFirstTokenMs = if (s.ewmaFirstTokenMs <= 0.0) {
                    firstTokenMs
                } else {
                    s.ewmaFirstTokenMs * 0.7 + firstTokenMs * 0.3
                }
            }
        }
    }

    /** Higher is better. A cooling provider is effectively unavailable. */
    fun score(providerId: String, quality: Double, now: Long = clock()): Double {
        val s = state(providerId)
        if (s.cooling(now)) return -1_000.0
        val latencyPenalty = if (s.ewmaFirstTokenMs > 0.0) {
            (s.ewmaFirstTokenMs / 250.0).coerceAtMost(20.0)
        } else {
            0.0
        }
        return quality * 100.0 - s.failures * 8.0 - latencyPenalty
    }

    /** Records a failure and returns the state after the cooldown was applied. */
    fun markFailure(
        providerId: String,
        code: String,
        message: String = "",
        retryAfterMs: Long? = null,
        now: Long = clock(),
    ): State {
        val s = states.computeIfAbsent(providerId) { MutableState() }
        synchronized(s) {
            s.failures += 1
            s.lastCode = code.take(80)
            s.lastError = message.take(200)
            s.lastFailureAt = now
            s.cooldownUntil = now + cooldownFor(code, s.failures, retryAfterMs)
        }
        return state(providerId)
    }

    fun reset(providerId: String) {
        states.remove(providerId)
    }

    fun snapshot(): Map<String, State> =
        states.keys.associateWith { state(it) }

    private fun cooldownFor(code: String, failures: Int, retryAfterMs: Long?): Long {
        val normalized = code.lowercase()
        return when {
            normalized in AUTH_CODES -> authCooldownMs
            normalized == "http_429" || normalized.contains("rate") ->
                (retryAfterMs ?: rateLimitCooldownMs).coerceIn(1_000, 15 * 60_000)
            normalized.startsWith("http_4") -> clientErrorCooldownMs
            else -> {
                val factor = 1L shl (failures - 1).coerceIn(0, 4)
                (baseBackoffMs * factor).coerceAtMost(maxBackoffMs)
            }
        }
    }

    private companion object {
        val AUTH_CODES = setOf("http_401", "http_402", "http_403", "provider_revoked")
    }
}
