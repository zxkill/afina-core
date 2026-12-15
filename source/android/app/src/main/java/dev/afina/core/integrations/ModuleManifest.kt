package dev.afina.core.integrations

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Module manifest contract, version 1. See docs/INTEGRATIONS.md.
 *
 * The same model describes builtin, HTTP, MCP and device modules. The core
 * never branches on "email" or "weather": it looks up a manifest, validates the
 * arguments and hands the call to the runtime.
 */
@Serializable
data class ModuleManifest(
    val manifestVersion: Int = ModuleManifests.MANIFEST_VERSION,
    val apiVersion: Int = ModuleManifests.API_VERSION,
    val id: String,
    val name: String,
    val version: String,
    val author: String = "",
    val description: String = "",
    val icon: String? = null,
    val type: String = "builtin",
    val category: String = "other",
    val minServerVersion: String? = null,
    val permissions: List<String> = emptyList(),
    val tools: List<ToolManifest> = emptyList(),
    val widgets: List<WidgetManifest> = emptyList(),
    val settings: JsonElement? = null,
    val auth: JsonElement? = null,
    val health: HealthSpec? = null,
    val endpoints: EndpointSpec? = null,
    /** Routed intent id -> tool name. */
    val intents: Map<String, String> = emptyMap(),
    /** Manifest-declared voice triggers; no domain routing lives in the core. */
    val triggers: List<TriggerManifest> = emptyList(),
    val official: Boolean = false,
    /** Optional modules can start disabled until the user enables them. */
    val defaultEnabled: Boolean = true,
    val sdkVersion: Int? = null,
    val entryPoint: String? = null,
    val dexSha256: String? = null,
    /** Personal data tools require a signed-in user; old modules use the legacy scope prefixes. */
    val requiresUser: Boolean = false,
)

@Serializable
data class TriggerManifest(
    val intent: String,
    val phrases: List<String> = emptyList(),
    val params: Map<String, String> = emptyMap(),
) {
    // Keep the SDK v1 constructor used by existing DEX modules.
    val match: String = "contains"
}

@Serializable
data class ToolManifest(
    val name: String,
    val description: String = "",
    val args: JsonElement? = null,
    val result: JsonElement? = null,
    /** never | always | sensitive */
    val confirmation: String = "never",
    val permissions: List<String> = emptyList(),
    val timeoutMs: Long? = null,
    /** HTTP extension: {"method":"POST","path":"/notes"}. */
    val http: JsonObject? = null,
    /** Human-readable tool label for the dashboard and agent prompts. */
    val title: String = "",
)

@Serializable
data class HealthSpec(val path: String = "/health", val timeoutMs: Long = 3000)

/** Human label for UI and agent prompts; old manifests fall back to the module name. */
fun toolTitle(manifest: ModuleManifest, tool: ToolManifest): String =
    tool.title.ifBlank { manifest.name.ifBlank { tool.name } }

/** New modules declare `requiresUser`; legacy modules keep their personal scopes working. */
fun toolRequiresUser(manifest: ModuleManifest, permissions: List<String>): Boolean =
    manifest.requiresUser || permissions.any {
        it.startsWith("memory.") || it.startsWith("email.") || it.startsWith("calendar.")
    }

@Serializable
data class EndpointSpec(val baseUrl: String = "", val allowedHosts: List<String> = emptyList())

data class ManifestValidation(
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    val ok: Boolean get() = errors.isEmpty()
}

object ModuleManifests {
    const val MANIFEST_VERSION = 1
    const val API_VERSION = 1

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    private val idPattern = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val versionPattern = Regex("^\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?$")
    private val toolPattern = Regex("^[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)?$")
    private val widgetPattern = Regex("^[a-z][a-z0-9_]*(?:[.-][a-z][a-z0-9_]*)*$")
    private val scopePattern = Regex("^[a-z][a-z0-9_.*-]{1,48}$")
    private val allowedTypes = setOf("builtin", "http", "mcp", "device", "host", "dex")
    private val allowedConfirmations = setOf("never", "always", "sensitive")

    fun parse(text: String): ModuleManifest {
        val root = json.parseToJsonElement(text).jsonObject
        return json.decodeFromJsonElement(ModuleManifest.serializer(), root)
    }

    fun validate(m: ModuleManifest): ManifestValidation {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (m.manifestVersion != MANIFEST_VERSION) {
            errors += "unsupported_manifest_version:${m.manifestVersion}"
        }
        if (m.apiVersion < 1 || m.apiVersion > API_VERSION) {
            errors += "unsupported_api_version:${m.apiVersion}"
        }
        if (!idPattern.matches(m.id)) errors += "bad_id:${m.id}"
        if (m.name.isBlank()) errors += "name_required"
        if (!versionPattern.matches(m.version)) errors += "bad_version:${m.version}"
        if (m.type !in allowedTypes) errors += "unsupported_type:${m.type}"
        if (m.type == "dex") {
            if (m.sdkVersion != 1) errors += "unsupported_module_sdk:${m.sdkVersion}"
            if (m.entryPoint?.matches(Regex("dev\\.afina\\.modules(?:\\.[A-Za-z][A-Za-z0-9_]*)+")) != true) {
                errors += "bad_entry_point"
            }
            if (m.dexSha256?.matches(Regex("[0-9a-f]{64}")) != true) errors += "bad_dex_sha256"
        }
        if (m.category.isBlank()) warnings += "category_empty"
        if (m.description.isBlank()) warnings += "description_empty"
        if (m.tools.isEmpty() && m.widgets.isEmpty()) errors += "tools_or_widgets_required"
        if (m.tools.map { it.name }.distinct().size != m.tools.size) errors += "duplicate_tool_name"
        if (m.widgets.map { it.id }.distinct().size != m.widgets.size) errors += "duplicate_widget_id"
        for (widget in m.widgets) {
            if (!widgetPattern.matches(widget.id)) errors += "bad_widget_id:${widget.id}"
            if (widget.name.isBlank()) errors += "widget_name_required:${widget.id}"
            if (widget.sizes.isEmpty() || widget.sizes.any { !WidgetSize.valid(it) }) {
                errors += "bad_widget_sizes:${widget.id}"
            }
            if (!WidgetSize.valid(widget.defaultSize) || widget.defaultSize !in widget.sizes) {
                errors += "bad_widget_default_size:${widget.id}"
            }
            if (widget.refreshSec !in 30..86_400) errors += "bad_widget_refresh:${widget.id}"
            if (widget.tool != null && m.tools.none { it.name == widget.tool }) {
                errors += "widget_unknown_tool:${widget.id}:${widget.tool}"
            }
            if (widget.tool == null && !widget.provider) {
                errors += "widget_source_missing:${widget.id}"
            }
            if (widget.provider && m.type != "dex" && m.type != "builtin") {
                errors += "widget_provider_requires_code:${widget.id}"
            }
            val schema = widget.settings
            if (schema != null && schema !is JsonObject) {
                errors += "bad_widget_settings_schema:${widget.id}"
            }
        }
        for (scope in m.widgets.flatMap { it.permissions }) {
            if (!scopePattern.matches(scope)) errors += "bad_widget_permission:$scope"
        }
        for (tool in m.tools) {
            if (!toolPattern.matches(tool.name)) errors += "bad_tool_name:${tool.name}"
            if (tool.title.length > 80) errors += "bad_tool_title:${tool.name}"
            if (tool.confirmation !in allowedConfirmations) {
                errors += "bad_confirmation:${tool.name}:${tool.confirmation}"
            }
            if (tool.timeoutMs != null && tool.timeoutMs !in 500..30_000) {
                errors += "bad_timeout:${tool.name}"
            }
            val schema = tool.args
            if (schema != null) {
                val obj = schema as? JsonObject
                if (obj == null) {
                    errors += "bad_args_schema:${tool.name}"
                } else {
                    val type = (obj["type"] as? JsonPrimitive)?.content
                    if (type != "object") errors += "args_schema_not_object:${tool.name}"
                }
            }
        }
        for (scope in m.permissions + m.tools.flatMap { it.permissions }) {
            if (!scopePattern.matches(scope)) errors += "bad_permission:$scope"
        }
        m.minServerVersion?.let {
            if (!versionPattern.matches(it)) errors += "bad_min_server_version:$it"
        }
        m.health?.let {
            if (it.timeoutMs !in 500..30_000) errors += "bad_health_timeout"
        }
        if (m.type == "http") {
            val base = m.endpoints?.baseUrl.orEmpty()
            if (base.isBlank()) warnings += "http_base_url_missing"
            if (base.isNotBlank() && !base.startsWith("https://")) {
                warnings += "http_base_url_not_https"
            }
            if (m.endpoints?.allowedHosts.isNullOrEmpty() && base.isNotBlank()) {
                warnings += "allowed_hosts_missing"
            }
        }
        if (m.intents.values.any { name -> m.tools.none { it.name == name } }) {
            errors += "intent_points_to_unknown_tool"
        }
        for (trigger in m.triggers) {
            if (trigger.match !in setOf("contains", "exact")) errors += "trigger_match_invalid:${trigger.intent}"
            if (trigger.intent !in m.intents) errors += "trigger_unknown_intent:${trigger.intent}"
            if (trigger.phrases.isEmpty() || trigger.phrases.any { it.isBlank() || it.length > 120 }) {
                errors += "trigger_phrases_invalid:${trigger.intent}"
            }
        }
        if (m.triggers.map { it.intent }.distinct().size != m.triggers.size) {
            errors += "duplicate_trigger_intent"
        }
        return ManifestValidation(errors.distinct(), warnings.distinct())
    }

    fun requireValid(m: ModuleManifest): ModuleManifest {
        val v = validate(m)
        require(v.ok) { "invalid module manifest ${m.id}: ${v.errors.joinToString(", ")}" }
        return m
    }

    fun toJson(m: ModuleManifest): JsonObject =
        json.encodeToJsonElement(ModuleManifest.serializer(), m).jsonObject

    fun riskOf(m: ModuleManifest): dev.afina.core.model.Risk {
        val scopes = m.permissions + m.tools.flatMap { it.permissions }
        return when {
            scopes.any { it.contains("delete") } -> dev.afina.core.model.Risk.MEDIUM
            scopes.any { it.contains("write") } -> dev.afina.core.model.Risk.MEDIUM
            scopes.any { it.contains("control") } -> dev.afina.core.model.Risk.MEDIUM
            else -> dev.afina.core.model.Risk.LOW
        }
    }
}
