package dev.afina.core.transport

import dev.afina.core.events.EventBus
import dev.afina.core.model.RequestedAction
import dev.afina.core.model.ServerState
import dev.afina.core.observability.MetricsRegistry
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DeviceHub(
    private val events: EventBus,
    private val metrics: MetricsRegistry,
) {
    private class Client(
        val session: DefaultWebSocketServerSession,
        val admin: Boolean = false,
        val lock: Mutex = Mutex(),
    )

    private val clients = ConcurrentHashMap<String, Client>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val json = Json { encodeDefaults = true }

    fun attach(deviceId: String, session: DefaultWebSocketServerSession, admin: Boolean = false) {
        clients[deviceId] = Client(session, admin)
        events.publish(EventBus.DEVICE_CONNECTED, mapOf("deviceId" to deviceId), persistent = true)
        metrics.gauge("devices.connected", clients.size)
    }

    /**
     * Sends the device state to authenticated ADMIN clients. Regular users do
     * not receive the personal phrase/reply fields.
     */
    suspend fun broadcastServerState(state: ServerState) {
        val payload = buildJsonObject {
            put("type", "server_state")
            put("state", json.encodeToJsonElement(ServerState.serializer(), state))
        }
        val text = json.encodeToString(JsonObject.serializer(), payload)
        for ((deviceId, client) in clients) {
            if (!client.admin) continue
            try {
                client.lock.withLock { client.session.send(Frame.Text(text)) }
                metrics.inc("server_state.sent")
            } catch (_: Throwable) {
                clients.remove(deviceId, client)
                metrics.gauge("devices.connected", clients.size)
            }
        }
    }

    fun detach(deviceId: String, session: DefaultWebSocketServerSession) {
        val c = clients[deviceId]
        if (c != null && c.session === session) {
            clients.remove(deviceId)
            events.publish(EventBus.DEVICE_DISCONNECTED, mapOf("deviceId" to deviceId), persistent = true)
            metrics.gauge("devices.connected", clients.size)
        }
    }

    fun isConnected(deviceId: String): Boolean = clients.containsKey(deviceId)

    /**
     * Closes an active socket after the device is revoked. The HTTP token is
     * already invalid, but the WebSocket would otherwise keep receiving
     * actions until the client reconnects.
     */
    suspend fun close(deviceId: String, reason: String) {
        val client = clients.remove(deviceId) ?: return
        events.publish(EventBus.DEVICE_DISCONNECTED, mapOf("deviceId" to deviceId), persistent = true)
        metrics.gauge("devices.connected", clients.size)
        runCatching {
            client.session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason.take(100)))
        }
    }

    suspend fun sendAndAwait(deviceId: String, action: RequestedAction, timeoutMs: Long = 3000): Boolean {
        val client = clients[deviceId] ?: return false
        val actionId = "act_" + UUID.randomUUID().toString().replace("-", "").take(20)
        val deferred = CompletableDeferred<Boolean>()
        pending[actionId] = deferred
        try {
            val payload = buildJsonObject {
                put("type", "action")
                put("actionId", actionId)
                put("action", buildJsonObject {
                    put("type", action.type)
                    put("targetDeviceId", action.targetDeviceId)
                    put("params", buildJsonObject { for ((k, v) in action.params) put(k, v) })
                    put("risk", action.risk.name)
                })
            }
            client.lock.withLock { client.session.send(Frame.Text(json.encodeToString(JsonObject.serializer(), payload))) }
            metrics.inc("device.actions_sent")
            return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        } catch (_: Throwable) {
            return false
        } finally {
            pending.remove(actionId)
        }
    }

    fun acknowledge(actionId: String, success: Boolean) {
        pending[actionId]?.complete(success)
        metrics.inc("device.actions_ack")
    }

    fun connectionCount(): Int = clients.size
    fun connectedDevices(): Set<String> = clients.keys.toSet()
}
