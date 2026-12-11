package dev.afina.core.tools

import dev.afina.core.memory.MemoryPrivacyFilter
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
