package dev.afina.core.dashboard

import dev.afina.core.app.AssistantRuntime
import dev.afina.core.integrations.PanelModule
import dev.afina.core.integrations.PanelPayload
import dev.afina.core.integrations.ToolCallResult
import dev.afina.core.integrations.WidgetAccent
import dev.afina.core.integrations.WidgetAction
import dev.afina.core.integrations.WidgetCatalogEntry
import dev.afina.core.integrations.WidgetContext
import dev.afina.core.integrations.WidgetManifest
import dev.afina.core.integrations.WidgetModule
import dev.afina.core.integrations.WidgetPayload
import dev.afina.core.integrations.WidgetSize
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.Role
import dev.afina.core.setup.UpdateState
import dev.afina.core.storage.DashboardWidgetRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

data class RenderedWidget(
    val payload: WidgetPayload,
    val refreshSec: Int,
)

data class PanelEntry(
    val moduleId: String,
    val panelId: String,
    val title: String,
    val subtitle: String = "",
)

/**
 * Bridges generic widget manifests to the tool runtime. It never contains
 * weather, mail or memory logic: module widgets are either declared in a
 * manifest with a tool or implemented by the module through [WidgetModule].
 */
class WidgetService(private val runtime: AssistantRuntime) {

    fun available(userId: String): List<WidgetCatalogEntry> {
        val out = mutableListOf<WidgetCatalogEntry>()
        out += CORE_WIDGETS
        val modules = runtime.toolRuntime.modules().filter { module ->
            runtime.toolRuntime.isInstalledFor(userId, module.manifest.id) &&
                runtime.toolRuntime.isModuleEnabled(userId, module.manifest.id)
        }
        for (module in modules) {
            val manifest = module.manifest
            for (widget in manifest.widgets) {
                out += catalogEntry(manifest.id, manifest.name, widget)
            }
        }
        // Only tools the signed-in user may actually run become widgets, and
        // only if their metadata reads like a query. A widget refreshes on its
        // own; it must never be a disguised write action.
        val allowed = runtime.toolRuntime.available(principal(userId), userId, "dashboard")
        for (descriptor in allowed) {
            val manifest = descriptor.manifest
            if (manifest.type != "dex") continue
            if (descriptor.tool.confirmation != "never") continue
            if (descriptor.sideEffects) continue
            if (!WidgetToolPolicy.isReadOnlyTool(descriptor.tool.name)) continue
            val scopes = descriptor.tool.permissions
            if (scopes.any { it.contains("write") || it.contains("delete") || it.contains("control") }) continue
            val required = (descriptor.tool.args as? JsonObject)
                ?.get("required") as? kotlinx.serialization.json.JsonArray
            if (!required.isNullOrEmpty()) continue
            out += WidgetCatalogEntry(
                key = "tool:${manifest.id}:${descriptor.tool.name}",
                kind = "tool",
                title = manifest.name,
                subtitle = descriptor.tool.description.ifBlank { descriptor.tool.name },
                moduleId = manifest.id,
                toolName = descriptor.tool.name,
                settingsSchema = descriptor.tool.args,
                permissions = descriptor.permissions,
                addable = manifest.widgets.none { it.tool == descriptor.tool.name },
            )
        }
        return out.distinctBy { it.key }
    }

    /** Module-owned management panels for the current user, in registration order. */
    fun panels(userId: String): List<PanelEntry> {
        val out = mutableListOf<PanelEntry>()
        for (module in runtime.toolRuntime.modules()) {
            val manifest = module.manifest
            if (!runtime.toolRuntime.isInstalledFor(userId, manifest.id) ||
                !runtime.toolRuntime.isModuleEnabled(userId, manifest.id)) continue
            val provider = module.builtin as? PanelModule ?: continue
            for (panel in provider.panels().distinctBy { it.id }) {
                if (!PANEL_ID.matches(panel.id)) continue
                out += PanelEntry(
                    moduleId = manifest.id,
                    panelId = panel.id,
                    title = panel.title.ifBlank { manifest.name },
                    subtitle = panel.subtitle,
                )
            }
        }
        return out
    }

    suspend fun renderPanel(userId: String, entry: PanelEntry): PanelPayload = withContext(Dispatchers.IO) {
        val module = runtime.toolRuntime.module(entry.moduleId)
            ?: return@withContext PanelPayload.Error("Модуль не найден")
        if (!runtime.toolRuntime.isInstalledFor(userId, entry.moduleId) ||
            !runtime.toolRuntime.isModuleEnabled(userId, entry.moduleId)) {
            return@withContext PanelPayload.Error("Модуль отключён")
        }
        val provider = module.builtin as? PanelModule
            ?: return@withContext PanelPayload.Error("Панель недоступна")
        if (provider.panels().none { it.id == entry.panelId }) {
            return@withContext PanelPayload.Error("Раздел не найден")
        }
        try {
            withTimeout(15_000) {
                provider.renderPanel(
                    WidgetContext(
                        moduleId = module.manifest.id,
                        widgetId = entry.panelId,
                        instanceId = entry.panelId,
                        userId = userId,
                        size = WidgetSize.MEDIUM,
                        settings = JsonObject(emptyMap()),
                        moduleSettings = runtime.store.getUserIntegration(userId, module.manifest.id)
                            ?.settingsJson?.let { parseObject(it) } ?: JsonObject(emptyMap()),
                        secrets = runtime.store.loadIntegrationSecrets(userId, module.manifest.id)
                            ?.let { parseObject(it) } ?: JsonObject(emptyMap()),
                        locale = dev.afina.core.i18n.AppLanguage.value.code,
                        storage = runtime.moduleStorage(module.manifest.id, userId),
                    ),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            PanelPayload.Error(e.message ?: "Ошибка панели")
        }
    }

    /** Executes a panel action through ToolRuntime; confirmation, lock and scopes are unchanged. */
    suspend fun runPanelAction(
        userId: String,
        moduleId: String,
        action: WidgetAction,
        confirmed: Boolean = false,
        requestId: String = "panel_action_" + UUID.randomUUID(),
    ): ToolCallResult {
        val module = runtime.toolRuntime.module(moduleId)
            ?: return ToolCallResult.failure("action_unavailable", "Модуль не найден.")
        val tool = action.tool?.trim().orEmpty()
        if (tool.isBlank() || module.manifest.tools.none { it.name == tool }) {
            return ToolCallResult.failure("action_unavailable", "Действие не привязано к инструменту этого модуля.")
        }
        return runtime.toolRuntime.execute(
            principal = principal(userId),
            toolId = "$moduleId:$tool",
            args = action.args,
            requestId = requestId,
            request = null,
            sessionId = null,
            intent = null,
            confirmed = confirmed,
            cloudTarget = false,
        )
    }

    private fun catalogEntry(moduleId: String, moduleName: String, widget: WidgetManifest): WidgetCatalogEntry {
        val sizes = widget.sizes.mapNotNull { runCatching { WidgetSize.valueOf(it.uppercase()) }.getOrNull() }
            .ifEmpty { WidgetSize.entries.toList() }
        val manifest = runtime.toolRuntime.module(moduleId)?.manifest
        val tool = widget.tool?.let { name -> manifest?.tools?.firstOrNull { it.name == name } }
        return WidgetCatalogEntry(
            key = "widget:$moduleId:${widget.id}",
            kind = if (widget.provider) "provider" else "manifest",
            title = widget.name.ifBlank { moduleName },
            subtitle = widget.description,
            moduleId = moduleId,
            widgetId = widget.id,
            toolName = widget.tool,
            sizes = sizes,
            defaultSize = WidgetSize.from(widget.defaultSize),
            refreshSec = widget.refreshSec,
            settingsSchema = widget.settings ?: tool?.args,
            defaultArgs = widget.args,
            permissions = widget.permissions,
        )
    }

    suspend fun render(userId: String, row: DashboardWidgetRow): RenderedWidget = withContext(Dispatchers.IO) {
        val entry = findEntry(userId, row)
            ?: return@withContext RenderedWidget(
                WidgetPayload.Error("Виджет недоступен: модуль отключён или удалён."), 60,
            )
        try {
            when (row.kind) {
                "core" -> renderCore(userId, row)
                "provider", "manifest" -> renderManifest(userId, row, entry)
                else -> renderTool(userId, row, entry)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            RenderedWidget(WidgetPayload.Error(e.message ?: "Ошибка виджета"), entry.refreshSec)
        }
    }

    private fun findEntry(userId: String, row: DashboardWidgetRow): WidgetCatalogEntry? =
        available(userId).firstOrNull { entry -> widgetEntryMatches(row, entry) }

    private suspend fun renderCore(userId: String, row: DashboardWidgetRow): RenderedWidget {
        val payload = when (row.widgetId) {
            "core.status" -> {
                val devices = runtime.store.listDevices().size
                val queue = runtime.store.listTasks(null, null, activeOnly = true).size
                WidgetPayload.Card(
                    title = dev.afina.core.i18n.AppLanguage.t("Сервер", "Server"),
                    value = if (queue == 0) "OK" else "$queue",
                    subtitle = "${dev.afina.core.i18n.AppLanguage.t("Версия", "Version")} ${runtime.version}",
                    lines = listOf(
                        "${dev.afina.core.i18n.AppLanguage.t("Устройства", "Devices")}: $devices",
                        "${dev.afina.core.i18n.AppLanguage.t("Очередь", "Queue")}: $queue",
                    ),
                    accent = if (queue == 0) WidgetAccent.MINT else WidgetAccent.AMBER,
                    actions = listOf(WidgetAction("journal", "Журнал", openPage = "journal")),
                    updatedAt = System.currentTimeMillis(),
                )
            }
            "core.updates" -> updateWidget()
            else -> WidgetPayload.Empty("Виджет не найден")
        }
        return RenderedWidget(payload, 60)
    }

    private fun updateWidget(): WidgetPayload.Card {
        val title = dev.afina.core.i18n.AppLanguage.t("Обновления", "Updates")
        return when (val state = runtime.updates.state.value) {
            is UpdateState.Available -> WidgetPayload.Card(
                title, value = "v${state.release.versionName}",
                subtitle = dev.afina.core.i18n.AppLanguage.t("Доступно обновление", "Update available"),
                accent = WidgetAccent.BLUE,
            )
            is UpdateState.Downloading -> WidgetPayload.Card(
                title, value = "${state.percent}%",
                subtitle = dev.afina.core.i18n.AppLanguage.t("Скачивание", "Downloading"),
                progress = state.percent / 100f, accent = WidgetAccent.BLUE,
            )
            is UpdateState.Ready -> WidgetPayload.Card(
                title, value = "v${state.release.versionName}",
                subtitle = dev.afina.core.i18n.AppLanguage.t("Готово к установке", "Ready to install"),
                accent = WidgetAccent.MINT,
            )
            is UpdateState.Failed -> WidgetPayload.Card(
                title, value = "!", subtitle = state.detail.take(80), accent = WidgetAccent.CORAL,
            )
            UpdateState.Current, UpdateState.NoRelease -> WidgetPayload.Card(
                title, value = "OK",
                subtitle = dev.afina.core.i18n.AppLanguage.t("Установлена последняя версия", "Latest version installed"),
                accent = WidgetAccent.MINT,
            )
            else -> WidgetPayload.Card(
                title, value = "…",
                subtitle = dev.afina.core.i18n.AppLanguage.t("Проверка", "Checking"),
            )
        }
    }

    private suspend fun renderManifest(
        userId: String,
        row: DashboardWidgetRow,
        entry: WidgetCatalogEntry,
    ): RenderedWidget {
        val module = entry.moduleId?.let { runtime.toolRuntime.module(it) }
            ?: return RenderedWidget(WidgetPayload.Error("Модуль не найден"), 60)
        val widgetModule = module.builtin as? WidgetModule
        if (widgetModule != null && (row.kind == "provider" || entry.kind == "provider")) {
            val provider = widgetModule.widgetProvider(entry.widgetId.orEmpty())
                ?: return RenderedWidget(WidgetPayload.Error("Модуль не предоставил виджет"), entry.refreshSec)
            val payload = withTimeout(15_000) {
                provider.render(
                    WidgetContext(
                        moduleId = module.manifest.id,
                        widgetId = entry.widgetId.orEmpty(),
                        instanceId = row.instanceId,
                        userId = userId,
                        size = WidgetSize.from(row.size),
                        settings = mergeWidgetArgs(entry.defaultArgs, row.settingsJson),
                        moduleSettings = runtime.store.getUserIntegration(userId, module.manifest.id)
                            ?.settingsJson?.let { parseObject(it) } ?: JsonObject(emptyMap()),
                        secrets = runtime.store.loadIntegrationSecrets(userId, module.manifest.id)
                            ?.let { parseObject(it) } ?: JsonObject(emptyMap()),
                        locale = dev.afina.core.i18n.AppLanguage.value.code,
                        storage = runtime.moduleStorage(module.manifest.id, userId),
                    ),
                )
            }
            return RenderedWidget(payload, entry.refreshSec)
        }
        return renderTool(userId, row, entry)
    }

    private suspend fun renderTool(
        userId: String,
        row: DashboardWidgetRow,
        entry: WidgetCatalogEntry,
    ): RenderedWidget {
        val moduleId = entry.moduleId ?: return RenderedWidget(WidgetPayload.Error("Нет модуля"), 60)
        val toolName = entry.toolName ?: return RenderedWidget(WidgetPayload.Error("Нет инструмента"), 60)
        val args = mergeWidgetArgs(entry.defaultArgs, row.settingsJson)
        val result = runtime.toolRuntime.execute(
            principal = principal(userId),
            toolId = "$moduleId:$toolName",
            args = args,
            requestId = "widget_" + UUID.randomUUID(),
            request = null,
            sessionId = null,
            intent = null,
            confirmed = false,
            cloudTarget = false,
        )
        val payload = if (!result.ok) {
            WidgetPayload.Error(result.text.ifBlank { result.errorCode ?: "Ошибка инструмента" })
        } else {
            val lines = result.text.lines().map { it.trim() }.filter { it.isNotBlank() }.take(6)
            WidgetPayload.Card(
                title = entry.title,
                lines = lines,
                accent = WidgetAccent.NEUTRAL,
                actions = listOf(
                    WidgetAction("refresh", "Обновить", tool = toolName, args = args),
                ),
                updatedAt = System.currentTimeMillis(),
            )
        }
        return RenderedWidget(payload, entry.refreshSec)
    }

    /**
     * Runs a user-tapped widget action. The action names a tool of the widget's
     * own module; permissions, confirmation and audit stay in ToolRuntime.
     */
    suspend fun runAction(
        userId: String,
        row: DashboardWidgetRow,
        action: WidgetAction,
        confirmed: Boolean = false,
        requestId: String = "widget_action_" + UUID.randomUUID(),
    ): ToolCallResult {
        val moduleId = row.moduleId
            ?: return ToolCallResult.failure("action_unavailable", "У виджета нет модуля.")
        val tool = action.tool?.trim().orEmpty()
        if (tool.isBlank()) {
            return ToolCallResult.failure("action_unavailable", "Действие не привязано к инструменту.")
        }
        return runtime.toolRuntime.execute(
            principal = principal(userId),
            toolId = "$moduleId:$tool",
            args = action.args,
            requestId = requestId,
            request = null,
            sessionId = null,
            intent = null,
            confirmed = confirmed,
            cloudTarget = false,
        )
    }

    private fun principal(userId: String): AuthenticatedPrincipal {
        val user = runtime.store.listUsers().firstOrNull { it.userId == userId }
        return AuthenticatedPrincipal(
            deviceId = "dashboard",
            userId = userId,
            role = user?.role ?: Role.USER,
            authLevel = AuthLevel.USER,
            tokenKind = "dashboard",
            tokenExpiresAt = Long.MAX_VALUE,
        )
    }

    private fun parseObject(raw: String?): JsonObject =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { dev.afina.core.integrations.ModuleManifests.json.parseToJsonElement(it) as JsonObject }
                .getOrNull()
        } ?: JsonObject(emptyMap())

    private fun formatTime(at: Long): String =
        java.text.SimpleDateFormat("d MMM, HH:mm", dev.afina.core.i18n.AppLanguage.locale())
            .format(java.util.Date(at))

    companion object {
        private val PANEL_ID = Regex("^[a-zA-Z0-9_.-]{1,80}$")

        private val CORE_WIDGETS = listOf(
            WidgetCatalogEntry(
                key = "core:status", kind = "core", title = "Сервер",
                subtitle = "Версия, устройства, очередь", widgetId = "core.status",
                sizes = listOf(WidgetSize.SMALL, WidgetSize.MEDIUM), defaultSize = WidgetSize.MEDIUM,
                refreshSec = 60,
            ),
            WidgetCatalogEntry(
                key = "core:updates", kind = "core", title = "Обновления",
                subtitle = "Проверка GitHub Releases", widgetId = "core.updates",
                sizes = listOf(WidgetSize.SMALL, WidgetSize.MEDIUM), defaultSize = WidgetSize.SMALL,
                refreshSec = 3600,
            ),
        )
    }
}

/**
 * A placed manifest widget keeps rendering if its module later moves the same
 * widget id to a code provider. New placements use the provider kind directly.
 */
internal fun widgetEntryMatches(row: DashboardWidgetRow, entry: WidgetCatalogEntry): Boolean =
    when (row.kind) {
        "core" -> entry.kind == "core" && entry.widgetId == row.widgetId
        "provider" -> entry.kind == "provider" &&
            entry.moduleId == row.moduleId && entry.widgetId == row.widgetId
        "manifest" -> (entry.kind == "manifest" || entry.kind == "provider") &&
            entry.moduleId == row.moduleId && entry.widgetId == row.widgetId
        else -> entry.kind == "tool" && entry.moduleId == row.moduleId && entry.toolName == row.toolName
    }

/** Per-instance settings override the defaults declared by the manifest. */
internal fun mergeWidgetArgs(defaults: JsonObject, settingsJson: String?): JsonObject {
    val override = settingsJson?.takeIf { it.isNotBlank() }?.let {
        runCatching {
            dev.afina.core.integrations.ModuleManifests.json.parseToJsonElement(it) as JsonObject
        }.getOrNull()
    } ?: JsonObject(emptyMap())
    return JsonObject(defaults + override)
}
