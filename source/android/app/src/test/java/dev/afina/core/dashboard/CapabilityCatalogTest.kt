package dev.afina.core.dashboard

import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.integrations.ToolManifest
import dev.afina.core.integrations.TriggerManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityCatalogTest {
    private fun manifest(
        id: String,
        name: String,
        type: String = "dex",
        description: String = "",
        tools: List<ToolManifest> = emptyList(),
        triggers: List<TriggerManifest> = emptyList(),
        version: String = "0.1.0",
    ) = ModuleManifest(
        id = id,
        name = name,
        version = version,
        type = type,
        category = "other",
        description = description,
        tools = tools,
        triggers = triggers,
    )

    @Test
    fun buildUsesOnlyInstalledAndEnabledNonBuiltinModulesFromManifests() {
        val alpha = manifest(
            id = "alpha",
            name = "Alpha",
            description = "Alpha description",
            tools = listOf(
                ToolManifest(name = "alpha_read", title = "Read alpha", description = "Reads alpha data"),
                ToolManifest(name = "alpha_write", title = "Change alpha", description = "Changes alpha data"),
            ),
            triggers = listOf(
                TriggerManifest(intent = "alpha.now", phrases = listOf("alpha now", "show alpha", "alpha now")),
            ),
        )
        val zeta = manifest(id = "zeta", name = "Zeta", description = "Zeta description")
        val disabled = manifest(id = "disabled", name = "Disabled")
        val builtin = manifest(id = "time", name = "Time", type = "builtin")
        val device = manifest(id = "android-device", name = "Phone", type = "device")
        val panels = mapOf(
            "alpha" to listOf(PanelEntry("alpha", "alpha.overview", "Alpha panel", "Panel subtitle")),
        )
        val availableTools = mapOf(
            "alpha" to listOf(
                alpha.tools[0],
                alpha.tools[1],
                ToolManifest(name = "alpha_write", title = "Duplicate must be collapsed"),
            ),
        )

        val built = CapabilityCatalog.build(
            manifests = listOf(zeta, builtin, alpha, device, disabled),
            installedEnabled = setOf("zeta", "alpha", "time", "android-device"),
            panelsByModule = panels,
            availableToolsByModule = availableTools,
        )

        assertEquals(listOf("alpha", "zeta"), built.map { it.moduleId })
        val alphaBuilt = built.first()
        assertEquals("Alpha", alphaBuilt.name)
        assertEquals("Alpha description", alphaBuilt.description)
        assertEquals(listOf("alpha.overview"), alphaBuilt.panels.map { it.panelId })
        assertEquals(listOf("Read alpha", "Change alpha"), alphaBuilt.actions.map { it.title })
        assertEquals(listOf("alpha now", "show alpha"), alphaBuilt.examples)
        assertEquals("module:alpha", alphaBuilt.pinId)
        assertTrue(alphaBuilt.hasPanel)
        assertFalse(built.last().hasPanel)
        assertTrue(built.none { it.moduleId == "disabled" || it.moduleId == "time" || it.moduleId == "android-device" })
    }

    @Test
    fun searchFindsModulesByManifestTextExamplesAndAvailableActions() {
        val facts = manifest(
            id = "facts",
            name = "Personal facts",
            description = "Notes remembered by the assistant",
            tools = listOf(
                ToolManifest(name = "facts_collect", title = "Collect facts", description = "Collects remembered facts"),
            ),
            triggers = listOf(
                TriggerManifest(intent = "facts.show", phrases = listOf("show my facts")),
            ),
        )
        val other = manifest(
            id = "other",
            name = "Other module",
            description = "Something unrelated",
            tools = listOf(ToolManifest(name = "other_do", title = "Do other", description = "Unrelated action")),
        )
        val modules = CapabilityCatalog.build(
            manifests = listOf(other, facts),
            installedEnabled = setOf("facts", "other"),
            availableToolsByModule = mapOf(
                "facts" to facts.tools,
                "other" to other.tools,
            ),
        )

        // Matches both the action title and the module text, case-insensitively.
        val byAction = CapabilitySearch.search(modules, "  FACTS ")
        assertEquals(listOf("facts"), byAction.modules.map { it.moduleId })
        assertEquals(listOf("Collect facts"), byAction.actions.map { it.action.title })

        // Matches the trigger example stored in manifest data even when the action title differs.
        val byExample = CapabilitySearch.search(modules, "show facts")
        assertEquals(listOf("facts"), byExample.modules.map { it.moduleId })
        assertTrue(byExample.actions.isEmpty())

        val missing = CapabilitySearch.search(modules, "no-such-query")
        assertTrue(missing.modules.isEmpty())
        assertTrue(missing.actions.isEmpty())

        val all = CapabilitySearch.search(modules, "")
        assertEquals(listOf("other", "facts"), all.modules.map { it.moduleId })
        assertTrue(all.actions.isEmpty())

        assertEquals(
            listOf(CoreCapability.JOURNAL),
            CapabilitySearch.searchCore(CoreCapability.entries, "журнал"),
        )
        assertEquals(
            listOf(CoreCapability.PHONE),
            CapabilitySearch.searchCore(CoreCapability.entries, "телефона"),
        )
    }

    @Test
    fun pinsArePerUserStoredAsIdsAndResolvedInSavedOrderWithoutDeadButtons() {
        val alpha = CapabilityModule(
            moduleId = "alpha",
            name = "Alpha",
            description = "Alpha description",
            version = "1.0.0",
            category = "personal",
        )
        val beta = CapabilityModule(
            moduleId = "beta",
            name = "Beta",
            description = "Beta description",
            version = "1.0.0",
            category = "personal",
        )
        val modulesInLoadOrder = listOf(alpha, beta)
        val modulesReversed = listOf(beta, alpha)

        assertTrue(CapabilityPins.key("alice") != CapabilityPins.key("bob"))
        assertEquals("dashboard_pins_v1:alice", CapabilityPins.key("alice"))

        val ids = listOf(
            CoreCapability.JOURNAL.pinId,
            CapabilityPins.modulePinId("beta"),
            " module:alpha ",
            "module:alpha",
            "module:removed",
            "",
            CoreCapability.PHONE.pinId,
        )
        val encoded = CapabilityPins.encode(ids)
        val decoded = CapabilityPins.decode(encoded)
        assertEquals(
            listOf("core:journal", "module:beta", "module:alpha", "module:removed", "core:phone"),
            decoded,
        )
        assertTrue(CapabilityPins.hasModulePins(decoded))
        assertFalse(CapabilityPins.hasModulePins(listOf(CoreCapability.JOURNAL.pinId, CoreCapability.PHONE.pinId)))
        assertEquals(emptyList<String>(), CapabilityPins.decode("not json"))
        assertEquals(emptyList<String>(), CapabilityPins.decode(null))

        val resolvedA = CapabilityPins.resolve(decoded, modulesInLoadOrder)
        val resolvedB = CapabilityPins.resolve(decoded, modulesReversed)
        assertEquals(resolvedA, resolvedB)
        assertEquals(
            listOf("core:journal", "module:beta", "module:alpha", "core:phone"),
            resolvedA.map { it.pinId },
        )
        assertEquals(CoreCapability.JOURNAL, resolvedA.first().core)
        assertEquals("Beta", resolvedA[1].module?.name)
        assertTrue(resolvedA.none { it.pinId.contains("removed") })

        val toggled = CapabilityPins.toggle(listOf("core:journal"), "module:alpha")
        assertEquals(listOf("core:journal", "module:alpha"), toggled)
        assertEquals(listOf("core:journal"), CapabilityPins.toggle(toggled, "module:alpha"))
    }

    @Test
    fun quickAccessPolicyAllowsLocalOwnerOnlyForUnlockedDashboardContext() {
        assertEquals(
            "user-1",
            QuickAccessPolicy.userId("user-1", "owner", allowLocalOwnerContext = true, locked = false),
        )
        assertEquals(
            "owner",
            QuickAccessPolicy.userId(null, "owner", allowLocalOwnerContext = true, locked = false),
        )
        assertNull(QuickAccessPolicy.userId(null, "owner", allowLocalOwnerContext = true, locked = true))
        assertNull(QuickAccessPolicy.userId(null, "owner", allowLocalOwnerContext = false, locked = false))
        assertEquals(
            "owner",
            QuickAccessPolicy.userId(" ", "owner", allowLocalOwnerContext = true, locked = false),
        )
        assertNull(QuickAccessPolicy.userId(" ", "owner", allowLocalOwnerContext = false, locked = false))
    }

    @Test
    fun panelSelectionOpensRequestedPanelAndNeverFallsBackToAnotherModule() {
        val entries = listOf(
            PanelEntry("projects", "projects.overview", "Projects panel", "Goal"),
            PanelEntry("routines", "routines.overview", "Routines panel", "Comfort"),
            PanelEntry("projects", "projects.extra", "Extra panel", "Extra"),
        )
        assertEquals("panelKey", "projects/projects.overview", panelKey(entries.first()))
        assertEquals("projects.overview", selectPanelEntry(entries, "projects", null)?.panelId)
        assertEquals("projects.extra", selectPanelEntry(entries, "projects", "projects.extra")?.panelId)
        assertEquals("routines.overview", selectPanelEntry(entries, "routines", null)?.panelId)
        assertNull(selectPanelEntry(entries, "removed", null))
        assertEquals("projects.overview", selectPanelEntry(entries, null, null)?.panelId)
    }

    @Test
    fun topicDraftsAreGeneratedFromSelectedManifestTitleWithoutCommands() {
        val draft = CapabilityCatalog.topicDraftForAction("Собрать факты")
        assertNotNull(draft)
        assertTrue(draft.contains("Собрать факты"))
        assertEquals("", CapabilityCatalog.topicDraftForAction("   "))
        val moduleDraft = CapabilityCatalog.topicDraftForModule("Мой модуль")
        assertTrue(moduleDraft.contains("Мой модуль"))
        assertEquals("", CapabilityCatalog.topicDraftForModule(" "))
    }
}
