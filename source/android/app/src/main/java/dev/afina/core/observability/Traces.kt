package dev.afina.core.observability

import kotlinx.serialization.Serializable
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class TraceStage(
    val name: String,
    val ms: Long,
    val detail: String = "",
)

@Serializable
data class RequestTrace(
    val requestId: String,
    val createdAt: Long,
    val userId: String? = null,
    val deviceId: String? = null,
    /** http / http_stream / http_voice / wake. Stable for client-side grouping. */
    val origin: String = "",
    val route: String = "",
    val model: String = "",
    /** Provider that actually answered; empty when no LLM call was made. */
    val provider: String = "",
    /** Bounded, human-readable provider attempts (no prompts or keys). */
    val attempts: List<String> = emptyList(),
    val reasoning: String = "",
    val conversationId: String? = null,
    val toolsAllowed: List<String> = emptyList(),
    val toolsCalled: List<String> = emptyList(),
    val refusals: List<String> = emptyList(),
    val stages: List<TraceStage> = emptyList(),
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val status: String = "running",
    val error: String? = null,
    val totalMs: Long = 0,
)

/**
 * Bounded, privacy-conscious request traces for the server diagnostics screen.
 * Only routing/model/tool metadata and timings are stored; user text, prompts,
 * tool arguments and secrets are deliberately excluded.
 */
class RequestTraceStore(private val capacity: Int = 200) {
    private data class MutableTrace(
        val requestId: String,
        val createdAt: Long,
        val userId: String?,
        val deviceId: String?,
        val conversationId: String?,
        val origin: String,
        val startedNs: Long,
        var route: String = "",
        var model: String = "",
        var provider: String = "",
        val attempts: MutableList<String> = mutableListOf(),
        var reasoning: String = "",
        var toolsAllowed: List<String> = emptyList(),
        val toolsCalled: MutableList<String> = mutableListOf(),
        val refusals: MutableList<String> = mutableListOf(),
        val stages: MutableList<TraceStage> = mutableListOf(),
        var tokensIn: Int = 0,
        var tokensOut: Int = 0,
        var status: String = "running",
        var error: String? = null,
    )

    private val current = ConcurrentHashMap<String, MutableTrace>()
    private val completed = ArrayDeque<RequestTrace>()

    fun begin(
        requestId: String,
        userId: String?,
        deviceId: String?,
        conversationId: String?,
        toolsAllowed: List<String>,
        model: String = "",
        origin: String = "",
    ): RequestTrace {
        val m = MutableTrace(
            requestId = requestId,
            createdAt = System.currentTimeMillis(),
            userId = userId,
            deviceId = deviceId,
            conversationId = conversationId,
            origin = origin.take(40),
            startedNs = System.nanoTime(),
            toolsAllowed = toolsAllowed.distinct().sorted(),
            model = model,
        )
        m.stages += TraceStage("accepted", 0)
        current[requestId] = m
        return snapshot(m)
    }

    fun stage(requestId: String, name: String, detail: String = "") {
        val m = current[requestId] ?: return
        synchronized(m) {
            m.stages += TraceStage(name, (System.nanoTime() - m.startedNs) / 1_000_000, detail.take(120))
        }
    }

    fun tool(requestId: String, name: String) {
        val m = current[requestId] ?: return
        synchronized(m) {
            if (name !in m.toolsCalled) m.toolsCalled += name.take(80)
        }
        stage(requestId, "tool", name)
    }

    fun refusal(requestId: String, code: String) {
        val m = current[requestId] ?: return
        synchronized(m) {
            if (code !in m.refusals) m.refusals += code.take(120)
        }
    }

    fun tokens(requestId: String, tokensIn: Int, tokensOut: Int) {
        val m = current[requestId] ?: return
        synchronized(m) {
            m.tokensIn += tokensIn
            m.tokensOut += tokensOut
        }
    }

    fun finish(
        requestId: String,
        route: String = "",
        model: String = "",
        provider: String = "",
        attempts: List<String> = emptyList(),
        reasoning: String = "",
        toolsCalled: List<String> = emptyList(),
        refusals: List<String> = emptyList(),
        tokensIn: Int = 0,
        tokensOut: Int = 0,
        status: String = "ok",
        error: String? = null,
    ) {
        val m = current.remove(requestId) ?: return
        val done = synchronized(m) {
            if (route.isNotBlank()) m.route = route.take(120)
            if (model.isNotBlank()) m.model = model.take(160)
            if (provider.isNotBlank()) m.provider = provider.take(80)
            for (a in attempts.take(8)) if (a !in m.attempts) m.attempts += a.take(160)
            if (reasoning.isNotBlank()) m.reasoning = reasoning.take(40)
            for (t in toolsCalled) if (t !in m.toolsCalled) m.toolsCalled += t.take(80)
            for (r in refusals) if (r !in m.refusals) m.refusals += r.take(120)
            m.tokensIn += tokensIn
            m.tokensOut += tokensOut
            m.status = status.take(40)
            m.error = error?.take(300)
            if (m.stages.none { it.name == "done" }) {
                m.stages += TraceStage("done", (System.nanoTime() - m.startedNs) / 1_000_000)
            }
            snapshot(m, totalMs = (System.nanoTime() - m.startedNs) / 1_000_000)
        }
        synchronized(completed) {
            completed.addFirst(done)
            while (completed.size > capacity) completed.removeLast()
        }
    }

    fun listForUser(userId: String?, limit: Int = 30): List<RequestTrace> {
        if (userId == null) return emptyList()
        val n = limit.coerceIn(1, 100)
        val out = mutableListOf<RequestTrace>()
        synchronized(completed) {
            for (t in completed) {
                if (t.userId == userId) {
                    out += t
                    if (out.size >= n) break
                }
            }
            for (m in current.values) {
                if (m.userId == userId) {
                    out += snapshot(m, totalMs = (System.nanoTime() - m.startedNs) / 1_000_000)
                    if (out.size >= n) break
                }
            }
        }
        return out
    }

    fun listAll(limit: Int = 100): List<RequestTrace> {
        val n = limit.coerceIn(1, 200)
        val out = mutableListOf<RequestTrace>()
        synchronized(completed) {
            for (t in completed) {
                out += t
                if (out.size >= n) break
            }
        }
        return out
    }

    private fun snapshot(m: MutableTrace, totalMs: Long = 0): RequestTrace = synchronized(m) {
        RequestTrace(
            requestId = m.requestId,
            createdAt = m.createdAt,
            userId = m.userId,
            deviceId = m.deviceId,
            origin = m.origin,
            route = m.route,
            model = m.model,
            provider = m.provider,
            attempts = m.attempts.toList(),
            reasoning = m.reasoning,
            conversationId = m.conversationId,
            toolsAllowed = m.toolsAllowed,
            toolsCalled = m.toolsCalled.toList(),
            refusals = m.refusals.toList(),
            stages = m.stages.toList(),
            tokensIn = m.tokensIn,
            tokensOut = m.tokensOut,
            status = m.status,
            error = m.error,
            totalMs = totalMs,
        )
    }
}
