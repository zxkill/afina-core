package dev.afina.core.dashboard

import dev.afina.core.integrations.WidgetSize
import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.DashboardScreenRow
import dev.afina.core.storage.DashboardWidgetRow

/**
 * Per-user dashboard layout. The core only stores instance ids, sizes and
 * opaque settings JSON; it does not know what a widget renders.
 */
class DashboardRepository(private val store: CoreStore) {

    @Synchronized
    fun ensure(userId: String): List<DashboardScreenRow> {
        val existing = store.listDashboardScreens(userId)
        if (existing.isNotEmpty()) return existing
        val screen = DashboardScreenRow("screen_home", "Главная", 0)
        store.insertDashboardScreen(userId, screen.screenId, screen.name, screen.position)
        // The default board contains only generic core widgets. Module widgets
        // are never added automatically: the user chooses them from the catalog.
        store.insertDashboardWidget(
            userId = userId,
            screenId = screen.screenId,
            kind = "core",
            moduleId = null,
            widgetId = "core.status",
            toolName = null,
            size = WidgetSize.MEDIUM.id,
            settingsJson = "{}",
        )
        store.insertDashboardWidget(
            userId = userId,
            screenId = screen.screenId,
            kind = "core",
            moduleId = null,
            widgetId = "core.updates",
            toolName = null,
            size = WidgetSize.SMALL.id,
            settingsJson = "{}",
        )
        return store.listDashboardScreens(userId)
    }

    fun screens(userId: String): List<DashboardScreenRow> = ensure(userId)

    fun widgets(userId: String, screenId: String): List<DashboardWidgetRow> =
        store.listDashboardWidgets(userId, screenId)

    fun addScreen(userId: String, name: String = "Новый экран"): DashboardScreenRow {
        val current = screens(userId)
        val screen = DashboardScreenRow(
            screenId = "screen_" + store.random(8),
            name = name,
            position = (current.maxOfOrNull { it.position } ?: -1) + 1,
        )
        store.insertDashboardScreen(userId, screen.screenId, screen.name, screen.position)
        return screen
    }

    fun renameScreen(userId: String, screenId: String, name: String) {
        val clean = name.trim().take(40)
        if (clean.isNotBlank()) store.renameDashboardScreen(userId, screenId, clean)
    }

    fun moveScreen(userId: String, screenId: String, delta: Int): Boolean =
        store.moveDashboardScreen(userId, screenId, delta)

    fun deleteScreen(userId: String, screenId: String): Boolean {
        val screens = screens(userId)
        if (screens.size <= 1) return false
        store.deleteDashboardScreen(userId, screenId)
        return true
    }

    fun addWidget(
        userId: String,
        screenId: String,
        kind: String,
        moduleId: String?,
        widgetId: String?,
        toolName: String?,
        size: WidgetSize,
        settingsJson: String = "{}",
    ): DashboardWidgetRow = store.insertDashboardWidget(
        userId, screenId, kind, moduleId, widgetId, toolName, size.id, settingsJson,
    )

    fun removeWidget(userId: String, instanceId: String) =
        store.deleteDashboardWidget(userId, instanceId)

    fun resizeWidget(userId: String, instanceId: String, size: WidgetSize) =
        store.updateDashboardWidgetSize(userId, instanceId, size.id)

    fun updateSettings(userId: String, instanceId: String, settingsJson: String) =
        store.updateDashboardWidgetSettings(userId, instanceId, settingsJson)

    fun moveWidget(userId: String, screenId: String, instanceId: String, delta: Int): Boolean =
        store.moveDashboardWidget(userId, screenId, instanceId, delta)

    /** Stable capability pin ids in the user's chosen order. */
    fun pinnedCapabilities(userId: String): List<String> =
        CapabilityPins.decode(store.getSetting(CapabilityPins.key(userId)))

    fun setPinnedCapabilities(userId: String, ids: List<String>) {
        store.setSetting(CapabilityPins.key(userId), CapabilityPins.encode(ids))
    }

    fun togglePinnedCapability(userId: String, pinId: String): List<String> {
        val next = CapabilityPins.toggle(pinnedCapabilities(userId), pinId)
        setPinnedCapabilities(userId, next)
        return next
    }
}
