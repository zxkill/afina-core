package dev.afina.core.tools

import dev.afina.core.memory.MemoryManager
import dev.afina.core.memory.MemoryRepository
import dev.afina.core.memory.MemoryRetrieval
import dev.afina.core.model.*
import dev.afina.core.scheduler.TaskScheduler
import dev.afina.core.security.PermissionManager
import dev.afina.core.skills.SkillRegistry
import dev.afina.core.storage.CoreStore
import dev.afina.core.web.WebService
import kotlinx.coroutines.withTimeout

data class ToolContext(
    val request: CoreRequest,
    val params: Map<String, String>,
    val store: CoreStore,
    val permissions: PermissionManager,
    val actions: DeviceActions,
    val memoryRepository: MemoryRepository? = null,
    val memoryManager: MemoryManager? = null,
    val memoryRetrieval: MemoryRetrieval? = null,
    val scheduler: TaskScheduler? = null,
    val skills: SkillRegistry? = null,
    val web: WebService? = null,
    val sessionId: String? = null,
    val diagnostics: (() -> Map<String, Any?>)? = null,
    /** The result of this tool may be sent to a cloud model. */
    val cloudTarget: Boolean = false,
    /** A user has approved the exact pending call; only confirmation is waived. */
    val confirmed: Boolean = false,
    /** Sends a device tool call to the connected client (ТЗ §11.5). */
    val clientTool: (suspend (deviceId: String, tool: String, args: kotlinx.serialization.json.JsonObject, timeoutMs: Long) -> kotlinx.serialization.json.JsonObject?)? = null,
) {
    fun check(operation: Operation, resource: ResourceRef) = permissions.check(
        request.principal, request.speakerIdentity?.status, operation, resource,
    ).let { d ->
        if (d.requiresConfirmation && confirmed) PermissionDecision(true, false, "confirmed")
        else d
    }

    /** Returns a denial/confirmation ToolResult, or null when execution may proceed. */
    fun denyOrConfirm(decision: PermissionDecision, prompt: String): ToolResult? {
        if (decision.allowed) return null
        return if (decision.requiresConfirmation) {
            ToolResult(false, "confirmation_required", needsConfirmation = true, confirmationPrompt = prompt)
        } else {
            ToolResult(false, "denied:${decision.reason}")
        }
    }
}

data class ToolResult(
    val success: Boolean,
    val detail: String,
    val executed: ExecutedAction? = null,
    val needsConfirmation: Boolean = false,
    val confirmationPrompt: String? = null,
)

interface Tool {
    val metadata: ToolMetadata
    suspend fun execute(context: ToolContext): ToolResult
}

/**
 * Bridge between the server and client devices. "Delivered" is not the same as
 * "executed": only a local handler or an explicit client acknowledgement is
 * treated as success.
 */
class DeviceActions {
    @Volatile var localDeviceId: String? = null
    @Volatile var localHandler: ((RequestedAction) -> Boolean)? = null
    @Volatile var localQuery: ((String) -> String?)? = null
    @Volatile var remoteSender: (suspend (String, RequestedAction) -> Boolean)? = null

    suspend fun execute(targetDeviceId: String, action: RequestedAction): ExecutedAction {
        if (targetDeviceId == localDeviceId) {
            val handler = localHandler
            if (handler != null) {
                val ok = try { handler(action) } catch (_: Throwable) { false }
                return ExecutedAction(action.type, targetDeviceId, ok,
                    if (ok) "applied_locally" else "local_apply_failed")
            }
        }
        val sender = remoteSender
        if (sender != null) {
            val delivered = try { sender(targetDeviceId, action) } catch (_: Throwable) { false }
            return ExecutedAction(action.type, targetDeviceId, delivered,
                if (delivered) "client_acknowledged" else "device_not_connected_or_no_ack")
        }
        return ExecutedAction(action.type, targetDeviceId, false, "device_not_connected")
    }

    fun queryLocal(query: String): String? = try { localQuery?.invoke(query) } catch (_: Throwable) { null }

    fun resolveTarget(request: CoreRequest, targetHint: String, store: CoreStore): DeviceAccount? {
        if (targetHint == "request" || targetHint.isBlank()) return store.getDevice(request.deviceId)
        val all = store.listDevices()
        val exact = all.firstOrNull { it.deviceId == targetHint }
        if (exact != null) return exact
        val byName = all.filter { it.name.lowercase().contains(targetHint.lowercase()) }
        return if (byName.size == 1) byName.first() else null
    }
}

class VolumeTool : Tool {
    override val metadata = ToolMetadata(
        id = "device.volume",
        name = "Volume control",
        version = "1.0",
        description = "Sets the media volume on one explicitly targeted registered device.",
        parameters = listOf(
            SkillParameter("level", "integer", false, "Volume level 0..100"),
            SkillParameter("delta", "integer", false, "Relative volume change"),
            SkillParameter("targetDeviceId", "string", true, "Registered device id"),
        ),
        permissions = listOf("device.volume.execute"),
        risk = Risk.LOW,
        timeoutMs = 4000,
        sideEffects = true,
    )

    override suspend fun execute(context: ToolContext): ToolResult {
        val target = context.params["targetDeviceId"] ?: return ToolResult(false, "target_missing")
        val device = context.store.getDevice(target) ?: return ToolResult(false, "device_not_found")
        val level = context.params["level"]?.toIntOrNull()?.coerceIn(0, 100)
        val delta = context.params["delta"]?.toIntOrNull()?.coerceIn(-100, 100)
        if (level == null && delta == null) return ToolResult(false, "level_missing")
        val decision = context.check(
            Operation.EXECUTE,
            ResourceRef("device_volume", deviceId = target, risk = Risk.LOW, targetUserId = device.ownerUserId),
        )
        if (!decision.allowed) {
            context.denyOrConfirm(decision, "Изменить громкость устройства?")?.let { return it }
        }
        val actionType = if (level != null) "set_volume" else "adjust_volume"
        val params = if (level != null) mapOf("level" to level.toString())
        else mapOf("delta" to delta.toString())
        val action = RequestedAction(actionType, target, params, Risk.LOW)
        val executed = context.actions.execute(target, action)
        return ToolResult(
            success = executed.success,
            detail = executed.detail ?: if (executed.success) "applied" else "not_applied",
            executed = executed,
        )
    }
}

class ToolRegistry {
    private val tools = linkedMapOf<String, Tool>()
    @Volatile private var moduleTools: Map<String, Tool> = emptyMap()

    fun register(tool: Tool): ToolRegistry {
        require(tools.putIfAbsent(tool.metadata.id, tool) == null) {
            "tool already registered: ${tool.metadata.id}"
        }
        return this
    }

    fun replaceModuleTools(updated: List<Tool>) {
        moduleTools = updated.groupBy { it.metadata.id }.mapNotNull { (id, entries) ->
            entries.firstOrNull()?.let { id to it }
        }.toMap()
    }

    fun get(id: String): Tool? = tools[id] ?: moduleTools[id]
    fun list(): List<ToolMetadata> = (tools + moduleTools.filterKeys { it !in tools }).values.map { it.metadata }
    fun byFunctionName(name: String): Tool? =
        get(name) ?: (tools.values + moduleTools.values).firstOrNull { it.metadata.functionName == name }

    suspend fun execute(id: String, context: ToolContext): ToolResult {
        val tool = get(id) ?: return ToolResult(false, "tool_not_registered")
        val decision = context.check(
            Operation.EXECUTE,
            ResourceRef("tool", deviceId = context.request.deviceId, risk = tool.metadata.risk),
        )
        if (!decision.allowed) {
            return if (decision.requiresConfirmation) ToolResult(false, "confirmation_required",
                needsConfirmation = true, confirmationPrompt = "Выполнить инструмент ${tool.metadata.name}?")
            else ToolResult(false, "denied:${decision.reason}")
        }
        for (p in tool.metadata.parameters) {
            if (p.required && context.params[p.name].isNullOrBlank()) return ToolResult(false, "missing_parameter:${p.name}")
        }
        return try {
            withTimeout(tool.metadata.timeoutMs.coerceIn(1_000, 60_000)) { tool.execute(context) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            ToolResult(false, "timeout")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            ToolResult(false, (e.message ?: e.javaClass.simpleName).take(300))
        }
    }
}
