package dev.afina.core.integrations

import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.TaskRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One durable call from the core scheduler into a module. */
data class ModuleScheduledCall(
    val callId: String,
    val userId: String,
    val moduleId: String,
    val key: String,
    val kind: String,
    val data: String,
    val dueAt: Long,
    val attempts: Int = 0,
    val accessLocked: Boolean = false,
)

/** Result of a scheduled module callback. Returning done=false ends the call; use retryAt for a bounded retry. */
data class ModuleCallOutcome(
    val done: Boolean,
    val retryAt: Long? = null,
    val error: String? = null,
    val detail: String = "",
)

/** Implemented by DEX modules that accept scheduled calls from the core. */
interface ScheduledModule {
    suspend fun onScheduledCall(call: ModuleScheduledCall): ModuleCallOutcome
}

/**
 * Additive SDK v1 service exposed as [ModuleHost.scheduler]. The core owns the
 * durable task row and executes the callback after restart; modules own their
 * idempotency keys and domain state.
 */
interface ModuleScheduler {
    fun schedule(
        userId: String,
        moduleId: String,
        key: String,
        kind: String,
        data: String,
        dueAt: Long,
        priority: Int = 5,
    ): String

    fun cancel(userId: String, moduleId: String, key: String): Boolean
    fun cancelAll(userId: String, moduleId: String): Int
    fun active(userId: String, moduleId: String): List<ModuleScheduledCall>
}

object ModuleCallCodec {
    private const val TASK_TYPE = "module.call"
    private val json = Json { ignoreUnknownKeys = true }

    internal fun taskType(): String = TASK_TYPE

    fun encode(call: ModuleScheduledCall): String = buildJsonObject {
        put("callId", call.callId)
        put("userId", call.userId)
        put("moduleId", call.moduleId)
        put("key", call.key)
        put("kind", call.kind)
        put("data", call.data)
        put("dueAt", call.dueAt)
    }.toString()

    fun decode(payload: String, callId: String = "", attempts: Int = 0, accessLocked: Boolean = false): ModuleScheduledCall? {
        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return null
        val userId = obj.str("userId") ?: return null
        val moduleId = obj.str("moduleId") ?: return null
        val key = obj.str("key") ?: return null
        val kind = obj.str("kind") ?: return null
        val dueAt = obj["dueAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        return ModuleScheduledCall(
            callId = callId.ifBlank { obj.str("callId").orEmpty() },
            userId = userId, moduleId = moduleId, key = key, kind = kind,
            data = obj.str("data").orEmpty(), dueAt = dueAt, attempts = attempts,
            accessLocked = accessLocked,
        )
    }

    private fun JsonObject.str(name: String): String? =
        this[name]?.jsonPrimitive?.contentOrNull
}

/** CoreStore-backed scheduler; one row per active call with in-place key deduplication. */
class CoreModuleScheduler(private val store: CoreStore) : ModuleScheduler {
    @Synchronized
    override fun schedule(
        userId: String,
        moduleId: String,
        key: String,
        kind: String,
        data: String,
        dueAt: Long,
        priority: Int,
    ): String {
        require(userId.isNotBlank() && moduleId.isNotBlank() && key.isNotBlank() && kind.isNotBlank()) {
            "invalid module scheduled call"
        }
        val existing = store.listTasks(userId, ModuleCallCodec.taskType(), activeOnly = true)
            .mapNotNull { task -> ModuleCallCodec.decode(task.payload, task.taskId, task.attempts)?.let { task to it } }
            .filter { (task, call) -> task.ownerUserId == userId && call.moduleId == moduleId && call.key == key }
        for ((task, call) in existing) {
            if (call.dueAt == dueAt && call.kind == kind && call.data == data) return task.taskId
            store.cancelTask(task.taskId, userId)
        }
        val callId = "call_" + store.random(12)
        val call = ModuleScheduledCall(callId, userId, moduleId, key, kind, data, dueAt)
        val task: TaskRecord = store.scheduleTask(
            ownerUserId = userId,
            type = ModuleCallCodec.taskType(),
            payload = ModuleCallCodec.encode(call),
            priority = priority.coerceIn(1, 9),
            scheduledAt = dueAt,
            maxAttempts = 10,
        )
        return task.taskId
    }

    @Synchronized
    override fun cancel(userId: String, moduleId: String, key: String): Boolean {
        var removed = false
        for (task in matching(userId, moduleId, key)) {
            if (store.cancelTask(task.taskId, userId)) removed = true
        }
        return removed
    }

    @Synchronized
    override fun cancelAll(userId: String, moduleId: String): Int {
        var count = 0
        for (task in matching(userId, moduleId, null)) {
            if (store.cancelTask(task.taskId, userId)) count++
        }
        return count
    }

    override fun active(userId: String, moduleId: String): List<ModuleScheduledCall> =
        store.listTasks(userId, ModuleCallCodec.taskType(), activeOnly = true)
            .filter { it.ownerUserId == userId }
            .mapNotNull { task -> ModuleCallCodec.decode(task.payload, task.taskId, task.attempts)?.takeIf { it.moduleId == moduleId } }
            .sortedBy { it.dueAt }

    private fun matching(userId: String, moduleId: String, key: String?): List<TaskRecord> =
        store.listTasks(userId, ModuleCallCodec.taskType(), activeOnly = true)
            .filter { it.ownerUserId == userId }
            .filter { task ->
                val call = ModuleCallCodec.decode(task.payload) ?: return@filter false
                call.moduleId == moduleId && (key == null || call.key == key)
            }
}

/** Safe default for tests or hosts without scheduling. */
object UnavailableModuleScheduler : ModuleScheduler {
    override fun schedule(userId: String, moduleId: String, key: String, kind: String, data: String, dueAt: Long, priority: Int): String =
        error("module scheduling is unavailable")
    override fun cancel(userId: String, moduleId: String, key: String): Boolean = false
    override fun cancelAll(userId: String, moduleId: String): Int = 0
    override fun active(userId: String, moduleId: String): List<ModuleScheduledCall> = emptyList()
}
