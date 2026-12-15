package dev.afina.core.integrations

import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleContractV2Test {
    private fun manifest(
        requiresUser: Boolean = false,
        permissions: List<String> = emptyList(),
        title: String = "",
    ) = ModuleManifest(
        id = "shopping",
        name = "Покупки",
        version = "0.1.0",
        permissions = permissions,
        requiresUser = requiresUser,
        tools = listOf(ToolManifest(name = "shopping_add", title = title)),
    )

    @Test fun toolTitlePrefersManifestMetadata() {
        val m = manifest(title = "Добавить в покупки")
        assertEquals("Добавить в покупки", toolTitle(m, m.tools.single()))
    }

    @Test fun oldModuleFallsBackToItsName() {
        val m = manifest()
        assertEquals("Покупки", toolTitle(m, m.tools.single()))
    }

    @Test fun requiresUserIsGenericAndBackwardCompatible() {
        assertTrue(toolRequiresUser(manifest(requiresUser = true, permissions = listOf("shopping.read")), listOf("shopping.read")))
        assertTrue(toolRequiresUser(manifest(), listOf("memory.personal.read")))
        assertTrue(toolRequiresUser(manifest(), listOf("email.read")))
        assertFalse(toolRequiresUser(manifest(), listOf("shopping.read")))
    }

    @Test fun parsesOptionalV2FieldsAndValidatesThem() {
        val text = """
            {
              "manifestVersion": 1,
              "apiVersion": 1,
              "id": "shopping",
              "name": "Покупки",
              "version": "0.1.0",
              "requiresUser": true,
              "tools": [
                {"name": "shopping_add", "title": "Добавить в покупки", "description": "Добавить товар"}
              ]
            }
        """.trimIndent()
        val parsed = ModuleManifests.parse(text)
        assertTrue(parsed.requiresUser)
        assertEquals("Добавить в покупки", parsed.tools.single().title)
        assertTrue(ModuleManifests.validate(parsed).ok)

        val tooLong = parsed.copy(tools = parsed.tools.map { it.copy(title = "x".repeat(81)) })
        assertTrue(ModuleManifests.validate(tooLong).errors.any { it.startsWith("bad_tool_title") })
    }

    @Test fun oldToolCallResultJvmSignaturesRemain() {
        // Modules compiled before displayText/modelText call the 6-parameter
        // constructor directly. Keep the binary slot alive even though Kotlin
        // sources use the primary constructor.
        val six = ToolCallResult::class.java.getDeclaredConstructor(
            java.lang.Boolean.TYPE, String::class.java, JsonElement::class.java,
            String::class.java, java.lang.Boolean.TYPE, String::class.java,
        )
        assertNotNull(six)
        val old = six.newInstance(true, "ok", null, null, false, null)
        assertEquals("ok", old.text)

        val seven = ToolCallResult::class.java.getDeclaredConstructor(
            java.lang.Boolean.TYPE, String::class.java, JsonElement::class.java,
            String::class.java, String::class.java, java.lang.Boolean.TYPE, String::class.java,
        )
        assertNotNull(seven)
        val withDisplay = seven.newInstance(true, "ok", null, "screen", null, false, null)
        assertEquals("screen", withDisplay.displayText)
    }
}
