package dev.afina.core.transport

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server side of the "client tool call" bridge (ТЗ §11.5).
 *
 * A device tool is executed on the connected Android client, not on the server.
 * The streaming response carries `client_tool_call`; the client answers through
 * `POST /v1/client-tool/result`. The server waits with a bounded timeout and
 * treats a repeated callId as a no-op.
 */
class ClientToolHub {

    private data class Pending(
        val callId: String,
        val deviceId: String,
        val requestId: String,
        val tool: String,
        val deferred: CompletableDeferred<JsonObject>,
        val createdAt: Long,
    )

    private val pending = ConcurrentHashMap<String, Pending>()
    private val byRequest = ConcurrentHashMap<String, MutableSet<String>>()
    private val completed = ConcurrentHashMap<String, JsonObject>()
    private val onlineDevices = ConcurrentHashMap<String, Int>()

    fun streamStarted(deviceId: String) {
        onlineDevices.compute(deviceId) { _, current -> (current ?: 0) + 1 }
    }

    fun streamStopped(deviceId: String) {
        onlineDevices.compute(deviceId) { _, current ->
            val next = (current ?: 1) - 1
            if (next <= 0) null else next
        }
    }

    fun isOnline(deviceId: String): Boolean = (onlineDevices[deviceId] ?: 0) > 0

    /**
     * Sends one call and waits for the client. Returns null on timeout or when
     * the stream is already closed.
     */
    suspend fun call(
        deviceId: String,
        requestId: String,
        tool: String,
        args: JsonObject,
        timeoutMs: Long,
        send: suspend (JsonObject) -> Unit,
    ): JsonObject? {
        completed.remove(overloadKey(deviceId, requestId, tool))
        val callId = "ct_" + UUID.randomUUID().toString().replace("-", "").take(20)
        val deferred = CompletableDeferred<JsonObject>()
        val entry = Pending(callId, deviceId, requestId, tool, deferred, System.currentTimeMillis())
        pending[callId] = entry
        byRequest.computeIfAbsent(requestId) { ConcurrentHashMap.newKeySet() }.add(callId)
        val event = buildJsonObject {
            put("type", "client_tool_call")
            put("callId", callId)
            put("tool", tool)
            put("args", args)
            put("timeoutMs", timeoutMs.coerceIn(1_000, 30_000))
        }
        return try {
            send(event)
            withTimeoutOrNull(timeoutMs.coerceIn(1_000, 30_000)) { deferred.await() }
        } catch (_: Throwable) {
            null
        } finally {
            pending.remove(callId)
            byRequest[requestId]?.remove(callId)
        }
    }

    /** Returns true for the first accepted result; a repeat is a no-op. */
    fun complete(callId: String, deviceId: String, result: JsonObject): Boolean {
        val entry = pending[callId] ?: return completed.values.any { it == result }
        if (entry.deviceId != deviceId) return false
        completed[callId] = result
        if (completed.size > 200) {
            val cutoff = System.currentTimeMillis() - 10 * 60_000
            pending.entries.removeIf { it.value.createdAt < cutoff }
            while (completed.size > 200) completed.keys.firstOrNull()?.let { completed.remove(it) }
        }
        return entry.deferred.complete(result)
    }

    fun cancelRequest(requestId: String) {
        val ids = byRequest.remove(requestId) ?: return
        for (id in ids) {
            pending.remove(id)?.deferred?.cancel()
        }
    }

    /** Drops every pending device-tool call after the device is revoked. */
    fun cancelDevice(deviceId: String) {
        pending.entries.removeIf { entry ->
            if (entry.value.deviceId == deviceId) {
                entry.value.deferred.cancel()
                true
            } else {
                false
            }
        }
        onlineDevices.remove(deviceId)
    }

    fun pendingCount(): Int = pending.size

    private fun overloadKey(deviceId: String, requestId: String, tool: String) = "$deviceId|$requestId|$tool"
}
