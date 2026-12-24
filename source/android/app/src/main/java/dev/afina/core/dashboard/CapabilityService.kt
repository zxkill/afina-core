package dev.afina.core.dashboard

import dev.afina.core.app.AssistantRuntime
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.Role

/**
 * Metadata-only view of the capabilities available to one user. It reads
 * manifests, installed/enabled flags, declared panels and ToolRuntime's
 * permission-filtered tool list. It never calls a module panel renderer or
 * performs network I/O, so drawing quick buttons is free of side effects.
 */
class CapabilityService(private val runtime: AssistantRuntime) {

    fun modules(userId: String): List<CapabilityModule> {
        val availableTools = runtime.toolRuntime.available(
            principal = principal(userId),
            userId = userId,
            deviceId = "dashboard",
        ).groupBy({ it.moduleId }, { it.tool })

        val installedEnabled = runtime.toolRuntime.modules()
            .map { it.manifest.id }
            .filter { moduleId ->
                runtime.toolRuntime.isInstalledFor(userId, moduleId) &&
                    runtime.toolRuntime.isModuleEnabled(userId, moduleId)
            }
            .toSet()

        val panels = runtime.widgets.panels(userId).groupBy { it.moduleId }

        return CapabilityCatalog.build(
            manifests = runtime.toolRuntime.modules().map { it.manifest },
            installedEnabled = installedEnabled,
            panelsByModule = panels,
            availableToolsByModule = availableTools,
        )
    }

    fun module(userId: String, moduleId: String): CapabilityModule? =
        modules(userId).firstOrNull { it.moduleId == moduleId }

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
}
