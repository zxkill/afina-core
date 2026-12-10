package dev.afina.core.events

import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong

data class CoreEvent(
    val type: String,
    val payload: Map<String, String> = emptyMap(),
    val timestamp: Long = System.currentTimeMillis(),
    val requestId: String? = null,
    val persistent: Boolean = false,
)

/**
 * Event infrastructure for the future cognitive cycle. Technical events are
 * ephemeral; events needed for audit/recovery are also written to SQLite.
 * The buffer is bounded: a slow consumer loses the oldest event and the loss
 * is counted instead of growing memory without limit.
 */
class EventBus(
    private val store: CoreStore,
    private val metrics: MetricsRegistry,
) {
    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<CoreEvent> = _events
    private val dropped = AtomicLong()
    private val json = Json { encodeDefaults = true }

    fun publish(
        type: String,
        payload: Map<String, String> = emptyMap(),
        persistent: Boolean = type in PERSISTENT_TYPES,
        requestId: String? = null,
    ) {
        val event = CoreEvent(type, payload, System.currentTimeMillis(), requestId, persistent)
        val accepted = _events.tryEmit(event)
        if (!accepted) {
            dropped.incrementAndGet()
            metrics.inc("events.dropped")
        }
        metrics.inc("events.total")
        metrics.inc("events.${type.lowercase()}")
        if (persistent) {
            try {
                store.event(type, buildJsonObject { for ((k, v) in payload) put(k, v) }.toString(), true, requestId)
            } catch (_: Throwable) {
                metrics.inc("events.persist_failed")
            }
        }
    }

    fun droppedCount(): Long = dropped.get()

    companion object {
        val PERSISTENT_TYPES = setOf(
            "UserIdentified", "IdentityUncertain", "PermissionDenied", "ToolExecuted",
            "MemoryUpdated", "DeviceConnected", "DeviceDisconnected", "TaskScheduled",
            "TaskCompleted", "LlmBudgetExceeded", "ThermalWarning", "SkillFailed",
            "AuthFailed", "DeviceRevoked",
        )

        const val REQUEST_RECEIVED = "RequestReceived"
        const val USER_IDENTIFIED = "UserIdentified"
        const val IDENTITY_UNCERTAIN = "IdentityUncertain"
        const val INTENT_RESOLVED = "IntentResolved"
        const val SKILL_STARTED = "SkillStarted"
        const val SKILL_COMPLETED = "SkillCompleted"
        const val SKILL_FAILED = "SkillFailed"
        const val TOOL_REQUESTED = "ToolRequested"
        const val TOOL_EXECUTED = "ToolExecuted"
        const val PERMISSION_DENIED = "PermissionDenied"
        const val MEMORY_UPDATED = "MemoryUpdated"
        const val DEVICE_CONNECTED = "DeviceConnected"
        const val DEVICE_DISCONNECTED = "DeviceDisconnected"
        const val TASK_SCHEDULED = "TaskScheduled"
        const val TASK_COMPLETED = "TaskCompleted"
        const val LLM_BUDGET_EXCEEDED = "LlmBudgetExceeded"
        const val THERMAL_WARNING = "ThermalWarning"
    }
}
