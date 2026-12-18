package dev.afina.core.scheduler

import dev.afina.core.events.EventBus
import dev.afina.core.integrations.ModuleCallCodec
import dev.afina.core.integrations.ModuleCallOutcome
import dev.afina.core.integrations.ModuleScheduledCall
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.TaskRecord
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent background task scheduler. It is a bounded, sequential poller,
 * not an unbounded agent loop. Diagnostics and maintenance are the only task
 * types in CORE-001. Emergency stop cancels everything and pauses the loop.
 */
class TaskScheduler(
    private val store: CoreStore,
    private val events: EventBus,
    private val metrics: MetricsRegistry,
    private val diagnostics: () -> Map<String, Any?>,
    private val moduleCallHandler: suspend (ModuleScheduledCall) -> ModuleCallOutcome = {
        ModuleCallOutcome(false, error = "module_scheduler_unavailable")
    },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val stopped = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val json = Json { ignoreUnknownKeys = true }

    fun start() {
        if (running.getAndSet(true)) return
        store.recoverStaleTasks()
        ensureRecurringTasks()
        job = scope.launch {
            while (isActive && running.get()) {
                if (stopped.get()) {
                    delay(1000)
                    continue
                }
                try {
                    tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    metrics.inc("scheduler.errors")
                    delay(1000)
                }
                delay(1000)
            }
        }
    }

    fun wake() { /* the poller runs every second; this is an explicit no-op hook */ }

    fun stop() {
        running.set(false)
        job?.cancel()
        job = null
    }

    fun emergencyStop(): Int {
        stopped.set(true)
        store.setSetting("background_stopped", "1")
        val n = store.cancelAllTasks()
        events.publish("BackgroundStopped", mapOf("cancelledTasks" to n.toString()), persistent = true)
        metrics.inc("scheduler.emergency_stop")
        return n
    }

    fun resume() {
        stopped.set(false)
        store.setSetting("background_stopped", "0")
        ensureRecurringTasks()
    }

    fun isStopped(): Boolean = stopped.get()

    fun queueDepth(): Int = store.taskCounts().entries
        .filter { it.key == "scheduled" || it.key == "running" }
        .sumOf { it.value }

    private suspend fun tick() {
        val now = System.currentTimeMillis()
        val due = store.dueTasks(now, 20)
        for (task in due) {
            if (stopped.get()) break
            store.markTaskRunning(task.taskId)
            val t0 = System.nanoTime()
            try {
                if (task.type == ModuleCallCodec.taskType()) {
                    val outcome = runModuleCall(task)
                    if (outcome.done) {
                        store.markTaskDone(task.taskId)
                        metrics.inc("scheduler.completed")
                        metrics.inc("scheduler.module_calls_done")
                        metrics.observe("scheduler.task_ms", (System.nanoTime() - t0) / 1e6)
                        events.publish("ModuleCallDone", mapOf("taskId" to task.taskId), persistent = true)
                    } else {
                        metrics.inc("scheduler.failed")
                        metrics.inc("scheduler.module_calls_failed")
                        val error = outcome.error ?: "module_call_not_done"
                        val retryAt = outcome.retryAt
                        store.markTaskFailed(task.taskId, error, retryAt != null, retryAt ?: now)
                        events.publish("ModuleCallFailed", mapOf("taskId" to task.taskId, "error" to error), persistent = true)
                    }
                } else {
                    when (task.type) {
                        "maintenance.cleanup" -> runCleanup()
                        "diagnostic.metrics" -> runDiagnostics()
                        else -> throw IllegalStateException("unknown task type: ${task.type}")
                    }
                    store.markTaskDone(task.taskId)
                    metrics.inc("scheduler.completed")
                    metrics.observe("scheduler.task_ms", (System.nanoTime() - t0) / 1e6)
                    events.publish("TaskCompleted", mapOf("taskId" to task.taskId, "type" to task.type), persistent = true)
                    scheduleNext(task.type)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                metrics.inc("scheduler.failed")
                val retry = task.attempts + 1 < task.maxAttempts
                store.markTaskFailed(task.taskId, e.message ?: e.javaClass.simpleName, retry,
                    System.currentTimeMillis() + 30_000)
                events.publish("SkillFailed", mapOf("taskId" to task.taskId, "error" to (e.message ?: "error")), persistent = true)
            }
        }
    }

    private suspend fun runModuleCall(task: TaskRecord): ModuleCallOutcome {
        val call = ModuleCallCodec.decode(task.payload, task.taskId, task.attempts)
            ?: return ModuleCallOutcome(false, error = "module_call_bad_payload")
        if (task.ownerUserId != null && call.userId != task.ownerUserId) {
            return ModuleCallOutcome(false, error = "module_call_owner_mismatch")
        }
        return moduleCallHandler(call)
    }

    private fun runCleanup() {
        store.cleanupExpired()
        store.cleanupReplayIds()
        metrics.gauge("db.integrity_ok", if (store.integrityCheck().equals("ok", true)) 1.0 else 0.0)
    }

    private fun runDiagnostics() {
        val data = diagnostics()
        for ((k, v) in data) {
            when (v) {
                is Number -> metrics.gauge("diag.$k", v.toDouble())
                is Boolean -> metrics.gauge("diag.$k", if (v) 1.0 else 0.0)
            }
        }
        store.setSetting("diag.last", buildJsonObject {
            for ((k, v) in data) if (v is Number || v is Boolean || v is String) {
                when (v) {
                    is Number -> put(k, v.toDouble())
                    is Boolean -> put(k, v)
                    is String -> put(k, v)
                    else -> {}
                }
            }
        }.toString())
        metrics.gauge("scheduler.queue_depth", queueDepth())
    }

    private fun ensureRecurringTasks() {
        val now = System.currentTimeMillis()
        val existing = store.listTasks(null, null).map { it.type }.toSet()
        if ("maintenance.cleanup" !in existing) {
            store.scheduleTask(null, "maintenance.cleanup", "{}", priority = 9,
                scheduledAt = now + 60_000, maxAttempts = 3)
        }
        if ("diagnostic.metrics" !in existing) {
            store.scheduleTask(null, "diagnostic.metrics", "{}", priority = 8,
                scheduledAt = now + 30_000, maxAttempts = 3)
        }
    }

    private fun scheduleNext(type: String) {
        val delay = when (type) {
            "maintenance.cleanup" -> 3600_000L
            "diagnostic.metrics" -> 300_000L
            else -> return
        }
        store.scheduleTask(null, type, "{}", priority = if (type == "maintenance.cleanup") 9 else 8,
            scheduledAt = System.currentTimeMillis() + delay, maxAttempts = 3)
    }
}
