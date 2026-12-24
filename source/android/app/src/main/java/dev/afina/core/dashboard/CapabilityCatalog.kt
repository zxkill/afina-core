package dev.afina.core.dashboard

import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.integrations.ToolManifest
import dev.afina.core.integrations.toolTitle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import java.util.Locale

/**
 * Core-level destinations that are always available without knowing any
 * module ids or subject commands. They are the direct paths promised by the
 * "Все возможности" screen and can also be pinned on the "Сейчас" page.
 */
enum class CoreCapability(
    val pinId: String,
    val title: String,
    val subtitle: String,
    val searchKeywords: String = "",
) {
    JOURNAL(
        "core:journal",
        "Журнал",
        "Команды и ответы Афины",
        "история лог",
    ),
    WIDGETS(
        "core:widgets",
        "Виджеты",
        "Экраны и карточки на дашборде",
        "панель экран",
    ),
    SETTINGS(
        "core:settings",
        "Настройки",
        "Речь, модели, экран и доступ",
        "конфигурация параметры",
    ),
    PHONE(
        "core:phone",
        "Функции телефона",
        "Разрешения Android и системные функции",
        "android разрешения",
    ),
}

/** One action available to the current user, derived from a manifest tool. */
data class CapabilityAction(
    val id: String,
    val moduleId: String,
    val toolName: String,
    val title: String,
    val description: String,
)

/** An installed and enabled module as seen by the current user. */
data class CapabilityModule(
    val moduleId: String,
    val name: String,
    val description: String,
    val version: String,
    val category: String,
    val panels: List<PanelEntry> = emptyList(),
    val actions: List<CapabilityAction> = emptyList(),
    val examples: List<String> = emptyList(),
) {
    val hasPanel: Boolean get() = panels.isNotEmpty()
    val pinId: String get() = CapabilityPins.modulePinId(moduleId)
}

data class CapabilityActionMatch(
    val module: CapabilityModule,
    val action: CapabilityAction,
)

data class CapabilitySearchResult(
    val modules: List<CapabilityModule>,
    val actions: List<CapabilityActionMatch>,
)

/** One resolved pin in the user's saved order. */
data class ResolvedPin(
    val pinId: String,
    val title: String,
    val subtitle: String = "",
    val core: CoreCapability? = null,
    val module: CapabilityModule? = null,
)

/** Stable identity of a panel entry, including the panel id and not just its module. */
fun panelKey(entry: PanelEntry): String = entry.moduleId + "/" + entry.panelId

/**
 * Picks the requested panel for a module. When [moduleId] is supplied, never
 * falls back to a panel of another module: a stale/disabled module must not
 * leave an active foreign panel.
 */
fun selectPanelEntry(
    entries: List<PanelEntry>,
    moduleId: String?,
    panelId: String?,
): PanelEntry? {
    if (moduleId.isNullOrBlank()) return entries.firstOrNull()
    val inModule = entries.filter { it.moduleId == moduleId }
    if (inModule.isEmpty()) return null
    return inModule.firstOrNull { it.panelId == panelId } ?: inModule.first()
}

/**
 * Builds the capability catalog only from manifests, installed/enabled ids,
 * panel metadata and ToolRuntime's available tools. No module names or subject
 * commands are hardcoded here.
 */
object CapabilityCatalog {
    private val EXCLUDED_TYPES = setOf("builtin", "device")

    fun build(
        manifests: List<ModuleManifest>,
        installedEnabled: Set<String>,
        panelsByModule: Map<String, List<PanelEntry>> = emptyMap(),
        availableToolsByModule: Map<String, List<ToolManifest>> = emptyMap(),
    ): List<CapabilityModule> =
        manifests.asSequence()
            .filter { it.type !in EXCLUDED_TYPES && it.id in installedEnabled }
            .distinctBy { it.id }
            .map { manifest ->
                val actions = availableToolsByModule[manifest.id].orEmpty()
                    .distinctBy { it.name }
                    .map { tool ->
                        CapabilityAction(
                            id = manifest.id + ":" + tool.name,
                            moduleId = manifest.id,
                            toolName = tool.name,
                            title = toolTitle(manifest, tool).ifBlank { manifest.name.ifBlank { tool.name } },
                            description = tool.description,
                        )
                    }
                val examples = manifest.triggers.asSequence()
                    .flatMap { it.phrases.asSequence() }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .take(8)
                    .toList()
                CapabilityModule(
                    moduleId = manifest.id,
                    name = manifest.name.ifBlank { manifest.id },
                    description = manifest.description,
                    version = manifest.version,
                    category = manifest.category,
                    panels = panelsByModule[manifest.id].orEmpty().distinctBy { it.panelId },
                    actions = actions,
                    examples = examples,
                )
            }
            .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.moduleId }))
            .toList()

    fun topicDraftForAction(title: String): String =
        title.trim().takeIf { it.isNotEmpty() }
            ?.let { "Помоги разобраться с темой «$it»" }
            .orEmpty()

    fun topicDraftForModule(moduleName: String): String =
        moduleName.trim().takeIf { it.isNotEmpty() }
            ?.let { "Расскажи, что умеет «$it»" }
            .orEmpty()
}

/** Pure search over the current catalog; no tool is executed to build results. */
object CapabilitySearch {
    fun normalize(text: String): String =
        text.lowercase(Locale.ROOT).replace('ё', 'е')

    fun matches(text: String, query: String): Boolean {
        val tokens = normalize(query).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val haystack = normalize(text)
        return tokens.all { haystack.contains(it) }
    }

    fun moduleHaystack(module: CapabilityModule): String = buildString {
        append(module.name).append(' ').append(module.description).append(' ').append(module.category)
        module.panels.forEach { append(' ').append(it.title).append(' ').append(it.subtitle) }
        module.actions.forEach { append(' ').append(it.title).append(' ').append(it.description) }
        module.examples.forEach { append(' ').append(it) }
    }

    fun actionHaystack(action: CapabilityAction): String =
        action.title + " " + action.description

    fun search(modules: List<CapabilityModule>, query: String): CapabilitySearchResult {
        val q = query.trim()
        if (q.isEmpty()) return CapabilitySearchResult(modules, emptyList())
        val matchedModules = modules.filter { matches(moduleHaystack(it), q) }
        val matchedActions = matchedModules.flatMap { module ->
            module.actions
                .filter { matches(actionHaystack(it), q) }
                .map { CapabilityActionMatch(module, it) }
        }
        return CapabilitySearchResult(matchedModules, matchedActions)
    }

    fun searchCore(core: List<CoreCapability>, query: String): List<CoreCapability> {
        val q = query.trim()
        if (q.isEmpty()) return core
        return core.filter {
            matches(it.title + " " + it.subtitle + " " + it.searchKeywords, q)
        }
    }
}

/**
 * Access policy for the quick-access surface. The main app only uses the
 * signed-in user. The local desk dashboard may use AssistantRuntime's
 * standard [localOwnerPrincipal] context only while the access lock is open
 * and only for local manifest/panel/widget metadata; API-backed pages still
 * require a real login session.
 */
object QuickAccessPolicy {
    fun userId(
        sessionUserId: String?,
        localOwnerUserId: String?,
        allowLocalOwnerContext: Boolean,
        locked: Boolean,
    ): String? {
        if (!sessionUserId.isNullOrBlank()) return sessionUserId
        if (!allowLocalOwnerContext || locked) return null
        return localOwnerUserId?.takeIf { it.isNotBlank() }
    }
}

/**
 * Pins are stored as opaque ids per user. Resolution follows the saved pin
 * order, never module registration order; ids of disabled/removed modules
 * simply produce no button until the module returns.
 */
object CapabilityPins {
    private const val KEY_PREFIX = "dashboard_pins_v1:"
    private const val MODULE_PREFIX = "module:"
    private const val MAX_PINS = 32

    fun key(userId: String): String = KEY_PREFIX + userId

    fun modulePinId(moduleId: String): String = MODULE_PREFIX + moduleId

    /** True when resolving these pins actually needs module metadata. */
    fun hasModulePins(ids: List<String>): Boolean =
        normalize(ids).any { it.startsWith(MODULE_PREFIX) }

    fun normalize(ids: List<String>): List<String> =
        ids.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 160 }
            .distinct()
            .take(MAX_PINS)
            .toList()

    fun encode(ids: List<String>): String =
        buildJsonArray {
            normalize(ids).forEach { add(JsonPrimitive(it)) }
        }.toString()

    fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(raw) as? JsonArray }
            .getOrNull() ?: return emptyList()
        return normalize(
            array.mapNotNull { element ->
                (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            },
        )
    }

    fun toggle(current: List<String>, pinId: String): List<String> {
        val id = pinId.trim()
        if (id.isEmpty() || id.length > 160) return normalize(current)
        val base = normalize(current)
        return if (id in base) base.filterNot { it == id } else normalize(base + id)
    }

    fun resolve(
        pinnedIds: List<String>,
        modules: List<CapabilityModule>,
    ): List<ResolvedPin> {
        val modulesByPin = modules.associateBy { modulePinId(it.moduleId) }
        val coreByPin = CoreCapability.entries.associateBy { it.pinId }
        return normalize(pinnedIds).mapNotNull { id ->
            modulesByPin[id]?.let { module ->
                ResolvedPin(
                    pinId = id,
                    title = module.name,
                    subtitle = module.description.lineSequence().firstOrNull()?.trim().orEmpty(),
                    module = module,
                )
            } ?: coreByPin[id]?.let { core ->
                ResolvedPin(
                    pinId = id,
                    title = core.title,
                    subtitle = core.subtitle,
                    core = core,
                )
            }
        }
    }
}
