package dev.afina.core.tools

import dev.afina.core.memory.CloudTransferPolicy
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryOrigin
import dev.afina.core.memory.MemoryPrivacyFilter
import dev.afina.core.memory.MemorySensitivity
import dev.afina.core.model.*
import dev.afina.core.router.Calculator
import dev.afina.core.router.TimeFormatting
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId
import java.util.UUID
import java.time.ZonedDateTime
import kotlin.math.roundToInt

class CalculatorTool : Tool {
    override val metadata = ToolMetadata(
        id = "calculator", name = "Calculator", version = "1.0",
        description = "Safe arithmetic parser; no code execution.",
        parameters = listOf(SkillParameter("expression", "string", true, "Expression")),
        permissions = listOf("public"), risk = Risk.LOW, timeoutMs = 2000,
    )
    override suspend fun execute(context: ToolContext): ToolResult {
        val expression = context.params["expression"] ?: return ToolResult(false, "expression_required")
        val value = Calculator.eval(expression) ?: return ToolResult(false, "expression_not_understood")
        return ToolResult(true, Calculator.format(value))
    }
}

class ShoppingListTool : Tool {
    override val metadata = ToolMetadata(
        id = "shopping_list", name = "Shopping list", version = "1.0",
        description = "Read or modify the current user's personal shopping list. Family list is not exposed without confirmation.",
        parameters = listOf(
            SkillParameter("action", "string", true, "list|add|delete|check", listOf("list", "add", "delete", "check")),
            SkillParameter("item", "string", false, "Item name"),
            SkillParameter("quantity", "string", false, "Quantity"),
        ),
        permissions = listOf("memory.shopping.read", "memory.shopping.write"), risk = Risk.MEDIUM, timeoutMs = 3000,
        sideEffects = true,
    )
    override suspend fun execute(context: ToolContext): ToolResult {
        val userId = context.request.effectiveUserId ?: return ToolResult(false, "user_required")
        val action = context.params["action"] ?: "list"
        val decision = context.check(
            if (action == "list") Operation.READ else Operation.WRITE,
            ResourceRef("shopping_personal", ownerUserId = userId, risk = Risk.LOW))
        context.denyOrConfirm(decision, "Изменить личный список покупок?")?.let { return it }
        val item = context.params["item"]?.trim()?.trim('"', '«', '»', '.', ',', '!')
        return when (action) {
            "list" -> {
                val items = context.store.listShopping("personal", userId)
                val visible = if (context.cloudTarget) items.filter {
                    MemoryPrivacyFilter.safeForCloud(if (it.quantity.isNullOrBlank()) it.name else "${it.name} (${it.quantity})")
                } else items
                ToolResult(true, if (visible.isEmpty()) "empty" else visible.joinToString(", ") {
                    if (it.quantity.isNullOrBlank()) it.name else "${it.name} (${it.quantity})"
                })
            }
            "add" -> {
                if (item.isNullOrBlank()) ToolResult(false, "item_required")
                else { context.store.addShoppingItem("personal", userId, item, context.params["quantity"]); ToolResult(true, "added") }
            }
            "delete" -> {
                if (item.isNullOrBlank()) ToolResult(false, "item_required")
                else ToolResult(context.store.deleteShoppingItem("personal", userId, item), "delete_requested")
            }
            "check" -> {
                if (item.isNullOrBlank()) ToolResult(false, "item_required")
                else ToolResult(context.store.markShoppingItem("personal", userId, item, true), "checked")
            }
            else -> ToolResult(false, "unknown_action")
        }
    }
}

class TaskScheduleTool : Tool {
    override val metadata = ToolMetadata(
        id = "task_schedule", name = "Schedule reminder", version = "1.0",
        description = "Creates a local reminder for the current user.",
        parameters = listOf(
            SkillParameter("text", "string", true, "Reminder text"),
            SkillParameter("dueAt", "string", true, "Epoch milliseconds"),
        ),
        permissions = listOf("memory.reminder.write"), risk = Risk.MEDIUM, timeoutMs = 3000, sideEffects = true,
    )
    override suspend fun execute(context: ToolContext): ToolResult {
        val userId = context.request.effectiveUserId ?: return ToolResult(false, "user_required")
        val decision = context.check(Operation.WRITE,
            ResourceRef("reminder", ownerUserId = userId, risk = Risk.MEDIUM))
        context.denyOrConfirm(decision, "Создать напоминание?")?.let { return it }
        val text = context.params["text"]?.trim().orEmpty()
        val dueAt = context.params["dueAt"]?.toLongOrNull() ?: return ToolResult(false, "dueAt_required")
        if (text.isBlank() || dueAt <= System.currentTimeMillis() + 1000) return ToolResult(false, "bad_reminder")
        val payload = buildJsonObject {
            put("text", text); put("userId", userId); put("deviceId", context.request.deviceId)
            put("createdAt", System.currentTimeMillis())
        }.toString()
        val task = context.store.scheduleTask(userId, "reminder", payload, 3, dueAt, dueAt + 3600_000, 3)
        context.scheduler?.wake()
        return ToolResult(true, "scheduled:${task.taskId}")
    }
}

class DeviceStatusTool : Tool {
    override val metadata = ToolMetadata(
        id = "device_status", name = "Device status", version = "1.0",
        description = "Returns non-secret core/device diagnostics: speech, schema, queue, RAM and temperature.",
        parameters = emptyList(), permissions = listOf("public"), risk = Risk.LOW, timeoutMs = 2000,
    )
    override suspend fun execute(context: ToolContext): ToolResult {
        val d = context.diagnostics?.invoke().orEmpty()
        val safe = listOf("schemaVersion", "embeddingModel", "queueDepth", "processRamMb", "batteryTempC",
            "thermalStatus", "ttsLoaded", "asrLoaded", "speakerLoaded", "streamingAsrLoaded", "backgroundStopped")
            .mapNotNull { k -> d[k]?.let { "$k=$it" } }
        return ToolResult(true, if (safe.isEmpty()) "unavailable" else safe.joinToString(", "))
    }
}

class DeviceControlTool(private val volume: VolumeTool = VolumeTool()) : Tool {
    override val metadata = ToolMetadata(
        id = "device_control", name = "Device control", version = "1.0",
        description = "Changes media volume on an explicitly targeted registered device.",
        parameters = volume.metadata.parameters,
        permissions = volume.metadata.permissions, risk = Risk.MEDIUM, timeoutMs = 5000,
        sideEffects = true,
    )
    override suspend fun execute(context: ToolContext): ToolResult = volume.execute(context)
}

class SkillDiscoveryTool : Tool {
    override val metadata = ToolMetadata(
        id = "skill_discovery", name = "Discover skills", version = "1.0",
        description = "Lists registered assistant skills and their descriptions.",
        parameters = listOf(SkillParameter("query", "string", false, "Optional filter")),
        permissions = listOf("public"), risk = Risk.LOW, timeoutMs = 2000,
    )
    override suspend fun execute(context: ToolContext): ToolResult {
        val query = context.params["query"]?.lowercase().orEmpty()
        val skills = context.skills?.list().orEmpty().filter {
            query.isBlank() || it.id.lowercase().contains(query) || it.description.lowercase().contains(query)
        }
        return ToolResult(true, skills.take(30).joinToString("\n") { "${it.id}: ${it.description.take(140)}" })
    }
}
