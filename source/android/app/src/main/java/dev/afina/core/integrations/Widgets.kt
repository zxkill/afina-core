package dev.afina.core.integrations

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Declarative dashboard widget descriptor from a module manifest.
 *
 * A widget either points at an existing module tool (`tool`) and is rendered by
 * the core from the tool result, or is served by module code implementing
 * [WidgetModule]. The core owns sizing, spacing, typography and lifecycle; the
 * module owns content and actions.
 */
@Serializable
data class WidgetManifest(
    val id: String,
    val name: String,
    val description: String = "",
    val sizes: List<String> = listOf("small", "medium", "large"),
    val defaultSize: String = "medium",
    /** Minimum refresh interval in seconds. The core may refresh less often. */
    val refreshSec: Int = 900,
    /** Existing tool from the same manifest. Preferred for simple data widgets. */
    val tool: String? = null,
    /** Default tool arguments, merged with the per-instance settings. */
    val args: JsonObject = JsonObject(emptyMap()),
    /** Optional per-instance settings JSON schema. Falls back to tool args. */
    val settings: JsonElement? = null,
    val permissions: List<String> = emptyList(),
    /** True when the module code implements [WidgetModule] for this id. */
    val provider: Boolean = false,
)

enum class WidgetSize(val id: String) {
    SMALL("small"),
    MEDIUM("medium"),
    LARGE("large");

    companion object {
        fun from(id: String?): WidgetSize = entries.firstOrNull { it.id == id } ?: MEDIUM
        fun valid(id: String): Boolean = entries.any { it.id == id }
    }
}

enum class WidgetAccent { NEUTRAL, MINT, BLUE, AMBER, CORAL, VIOLET }

data class WidgetAction(
    val id: String,
    val label: String,
    val tool: String? = null,
    val args: JsonObject = JsonObject(emptyMap()),
    val openPage: String? = null,
)

/** The only shapes the core knows how to render. */
sealed interface WidgetPayload {
    data class Card(
        val title: String,
        val value: String? = null,
        val subtitle: String? = null,
        val lines: List<String> = emptyList(),
        val progress: Float? = null,
        val accent: WidgetAccent = WidgetAccent.NEUTRAL,
        val actions: List<WidgetAction> = emptyList(),
        val updatedAt: Long? = null,
    ) : WidgetPayload

    data class Error(val message: String) : WidgetPayload
    data class Empty(val message: String) : WidgetPayload
}

data class WidgetContext(
    val moduleId: String,
    val widgetId: String,
    val instanceId: String,
    val userId: String,
    val size: WidgetSize,
    val settings: JsonObject,
    val moduleSettings: JsonObject,
    val secrets: JsonObject,
    val locale: String,
    val storage: ModuleStorage,
)

/** Implemented by DEX modules that draw one or more of their manifest widgets. */
interface WidgetModule {
    fun widgetProvider(widgetId: String): WidgetProvider?
}

fun interface WidgetProvider {
    suspend fun render(context: WidgetContext): WidgetPayload
}

/**
 * Namespaced storage owned by one module for one user. The core never inspects
 * keys or values. Small caches and preferences belong here; larger module data
 * should use the module's own file/database area.
 */
interface ModuleStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
    fun file(name: String): java.io.File
}

/** A widget instance chosen by the user for one dashboard screen. */
data class DashboardWidgetInstance(
    val instanceId: String,
    val userId: String,
    val screenId: String,
    val kind: String,
    val moduleId: String?,
    val widgetId: String?,
    val toolName: String?,
    val size: WidgetSize,
    val position: Int,
    val settings: JsonObject,
)

/** One addable widget: core, manifest-declared or a safe module tool. */
data class WidgetCatalogEntry(
    val key: String,
    val kind: String,
    val title: String,
    val subtitle: String,
    val moduleId: String? = null,
    val widgetId: String? = null,
    val toolName: String? = null,
    val sizes: List<WidgetSize> = WidgetSize.entries.toList(),
    val defaultSize: WidgetSize = WidgetSize.MEDIUM,
    val refreshSec: Int = 900,
    val settingsSchema: JsonElement? = null,
    /** Manifest defaults, merged under the per-instance settings. */
    val defaultArgs: JsonObject = JsonObject(emptyMap()),
    val permissions: List<String> = emptyList(),
    /**
     * False for legacy tool entries that only keep already placed widgets
     * working after the module moved the tool into a manifest widget.
     */
    val addable: Boolean = true,
)
