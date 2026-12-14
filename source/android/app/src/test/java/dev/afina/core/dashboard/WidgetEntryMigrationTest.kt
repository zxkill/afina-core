package dev.afina.core.dashboard

import dev.afina.core.integrations.WidgetCatalogEntry
import dev.afina.core.storage.DashboardWidgetRow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetEntryMigrationTest {
    private val row = DashboardWidgetRow(
        instanceId = "inst-1",
        screenId = "main",
        kind = "manifest",
        moduleId = "weather",
        widgetId = "weather.current",
        toolName = "weather.get",
        size = "medium",
        position = 0,
        settingsJson = "{}",
    )
    private val provider = WidgetCatalogEntry(
        key = "widget:weather:weather.current",
        kind = "provider",
        title = "Погода",
        subtitle = "Текущая погода",
        moduleId = "weather",
        widgetId = "weather.current",
        toolName = "weather.get",
    )

    @Test
    fun placedManifestWidgetFindsProviderWithSameId() {
        assertTrue(widgetEntryMatches(row, provider))
        assertFalse(widgetEntryMatches(row, provider.copy(widgetId = "weather.tomorrow")))
        assertFalse(widgetEntryMatches(row, provider.copy(moduleId = "other")))
    }

    @Test
    fun manifestRowStillFindsToolWidgetEntry() {
        val manifest = provider.copy(kind = "manifest", toolName = "weather.get")
        assertTrue(widgetEntryMatches(row, manifest))
        val tool = WidgetCatalogEntry(
            key = "tool:weather:weather.get",
            kind = "tool",
            title = "Погода",
            subtitle = "",
            moduleId = "weather",
            toolName = "weather.get",
        )
        val toolRow = row.copy(kind = "tool", widgetId = null)
        assertTrue(widgetEntryMatches(toolRow, tool))
        assertFalse(widgetEntryMatches(toolRow, provider))
    }

    @Test
    fun providerRowDoesNotAcceptManifestEntry() {
        val providerRow = row.copy(kind = "provider")
        val manifest = provider.copy(kind = "manifest")
        assertTrue(widgetEntryMatches(providerRow, provider))
        assertFalse(widgetEntryMatches(providerRow, manifest))
    }
}
