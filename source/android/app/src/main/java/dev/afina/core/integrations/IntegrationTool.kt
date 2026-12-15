package dev.afina.core.integrations

import dev.afina.core.model.SkillParameter
import dev.afina.core.model.ToolMetadata
import dev.afina.core.tools.Tool
import dev.afina.core.tools.ToolContext
import dev.afina.core.tools.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Exposes a module tool to the existing LLM tool registry. The registry keeps
 * the legacy function names (get_time, memory_search, ...), so prompts and
 * evaluations keep working while execution goes through ToolRuntime.
 */
class IntegrationToolAdapter(
    private val runtime: ToolRuntime,
    private val descriptor: ToolDescriptor,
    private val registryId: String = descriptor.tool.name,
) : Tool {
    /** Stable module:tool id; lets the agent reuse one visibility snapshot. */
    val toolId: String get() = descriptor.id

    fun visibleTo(request: dev.afina.core.model.CoreRequest): Boolean =
        runtime.available(request.principal, request.principal.userId, request.deviceId).any { it.id == descriptor.id }

    override val metadata = ToolMetadata(
        id = registryId,
        name = descriptor.tool.title.ifBlank { "${descriptor.manifest.name}: ${descriptor.tool.name}" },
        version = descriptor.manifest.version,
        description = descriptor.tool.description.ifBlank { descriptor.manifest.description },
        parameters = parametersOf(descriptor.tool.args),
        permissions = descriptor.permissions,
        risk = descriptor.risk,
        timeoutMs = descriptor.timeoutMs,
        resultSchema = "text",
        sideEffects = descriptor.sideEffects,
        jsonSchema = descriptor.tool.args?.toString().takeIf { it != "null" }.orEmpty(),
    )

    override suspend fun execute(context: ToolContext): ToolResult {
        // The agent passes every argument as a string. Array/object arguments
        // declared in the module schema are parsed back so tools receive real
        // JSON lists (mail ids, filters) instead of a quoted string.
        val properties = (descriptor.tool.args as? JsonObject)?.get("properties") as? JsonObject
        val args = buildJsonObject {
            for ((key, value) in context.params) {
                if (key.startsWith("_")) continue
                val type = ((properties?.get(key) as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
                val parsed = if (type == "array" || type == "object") {
                    runCatching { ModuleManifests.json.parseToJsonElement(value) }.getOrNull()
                } else null
                put(key, parsed ?: JsonPrimitive(value))
            }
        }
        val result = runtime.execute(
            principal = context.request.principal,
            toolId = descriptor.id,
            args = args,
            requestId = context.request.requestId,
            request = context.request,
            sessionId = context.sessionId,
            confirmed = context.confirmed,
            cloudTarget = context.cloudTarget,
            clientTool = context.clientTool,
        )
        if (result.needsConfirmation) {
            return ToolResult(
                success = false,
                detail = result.text,
                needsConfirmation = true,
                modelText = result.modelText,
                confirmationPrompt = result.confirmationPrompt,
            )
        }
        return ToolResult(
            result.ok, result.text, displayText = result.displayText, modelText = result.modelText,
            speech = result.text.takeIf { result.ok },
        )
    }

    private fun parametersOf(schema: kotlinx.serialization.json.JsonElement?): List<SkillParameter> {
        val obj = schema as? JsonObject ?: return emptyList()
        val properties = obj["properties"] as? JsonObject ?: return emptyList()
        val required = (obj["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()
        return properties.map { (name, element) ->
            val spec = element as? JsonObject
            val enumValues = (spec?.get("enum") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            SkillParameter(
                name = name,
                type = (spec?.get("type") as? JsonPrimitive)?.content ?: "string",
                required = name in required,
                description = (spec?.get("description") as? JsonPrimitive)?.content ?: "",
                enumValues = enumValues,
            )
        }
    }
}

/** Builds adapters for every builtin tool; called once at startup. */
fun ToolRuntime.toolAdapters(): List<IntegrationToolAdapter> =
    descriptors().filterNot { "client.direct" in it.permissions }.map { IntegrationToolAdapter(this, it) }
