package dev.afina.core.integrations

/** One module-owned management panel shown inside the core dashboard. */
data class ModulePanelInfo(
    val id: String,
    val title: String,
    val subtitle: String = "",
)

/** Generic shapes the core can render inside a module panel. */
sealed interface PanelPayload {
    data class Cards(val cards: List<WidgetPayload.Card>) : PanelPayload
    data class Error(val message: String) : PanelPayload
}

/**
 * Additive SDK v1 capability (Core 0.8.0). A module describes a management
 * panel in its own domain terms; the core only renders generic cards/actions
 * and executes every action through ToolRuntime with the normal permission and
 * confirmation checks. A panel is not a voice phrase and is only discoverable
 * while the module is installed and enabled for the current user.
 */
interface PanelModule {
    fun panels(): List<ModulePanelInfo>

    /** [WidgetContext.widgetId] carries the panel id. */
    suspend fun renderPanel(context: WidgetContext): PanelPayload
}
