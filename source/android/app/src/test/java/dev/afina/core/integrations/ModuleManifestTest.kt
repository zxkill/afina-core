package dev.afina.core.integrations

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleManifestTest {

    private val validJson = """
        {
          "manifestVersion": 1,
          "apiVersion": 1,
          "id": "com.example.email",
          "name": "Почта",
          "version": "1.2.0",
          "author": "Jarvis Core",
          "description": "Чтение и удаление писем",
          "type": "http",
          "category": "email",
          "permissions": ["email.read", "email.delete", "network"],
          "tools": [
            {
              "name": "email.list",
              "description": "Список писем",
              "args": {
                "type": "object",
                "properties": {
                  "query": {"type": "string"},
                  "limit": {"type": "integer", "minimum": 1, "maximum": 50}
                }
              },
              "confirmation": "never"
            }
          ],
          "health": {"path": "/health", "timeoutMs": 3000},
          "endpoints": {"baseUrl": "https://mail.example.com", "allowedHosts": ["mail.example.com"]}
        }
    """.trimIndent()

    @Test
    fun parsesAndValidatesModuleManifest() {
        val manifest = ModuleManifests.parse(validJson)
        assertEquals("com.example.email", manifest.id)
        assertEquals(1, manifest.tools.size)
        assertTrue(ModuleManifests.validate(manifest).ok)
    }

    @Test
    fun rejectsUnknownMajorApiVersion() {
        val manifest = ModuleManifests.parse(validJson).copy(apiVersion = 99)
        val validation = ModuleManifests.validate(manifest)
        assertFalse(validation.ok)
        assertTrue(validation.errors.any { it.startsWith("unsupported_api_version") })
    }

    @Test
    fun rejectsUnknownConfirmationPolicy() {
        val manifest = ModuleManifests.parse(validJson)
        val bad = manifest.copy(tools = manifest.tools.map { it.copy(confirmation = "sometimes") })
        assertTrue(ModuleManifests.validate(bad).errors.any { it.startsWith("bad_confirmation") })
    }

    @Test
    fun builtinAndHostManifestsAreValid() {
        for (module in listOf(TimeModule().manifest, MemoryModuleManifest.manifest)) {
            val validation = ModuleManifests.validate(module)
            assertTrue("${module.id}: ${validation.errors}", validation.ok)
        }
    }

    @Test
    fun intentsMustPointToDeclaredTools() {
        val manifest = TimeModule().manifest.copy(intents = mapOf("time.now" to "missing_tool"))
        assertTrue(ModuleManifests.validate(manifest).errors.contains("intent_points_to_unknown_tool"))
    }

    @Test
    fun builtinTimeWidgetIsValid() {
        val manifest = TimeModule().manifest
        assertEquals(1, manifest.widgets.size)
        assertTrue(ModuleManifests.validate(manifest).ok)
    }

    @Test
    fun widgetNeedsToolOrProvider() {
        val bad = TimeModule().manifest.copy(
            widgets = listOf(
                WidgetManifest(id = "bad.widget", name = "Bad", tool = null, provider = false),
            ),
        )
        assertTrue(ModuleManifests.validate(bad).errors.any { it.startsWith("widget_source_missing") })
    }

    @Test
    fun riskFollowsPermissions() {
        assertEquals(dev.afina.core.model.Risk.LOW, ModuleManifests.riskOf(TimeModule().manifest))
        assertEquals(dev.afina.core.model.Risk.MEDIUM, ModuleManifests.riskOf(MemoryModuleManifest.manifest))
    }

    @Test
    fun schemaCoercesNumbersFromStrings() {
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 10)
                })
            })
            put("required", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("limit")) })
        }
        val args = buildJsonObject { put("limit", "5") }
        val ok = JsonSchema.validate(args, schema)
        assertTrue(ok.ok)
        assertEquals("5", (ok.value as kotlinx.serialization.json.JsonObject)["limit"]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun schemaRejectsOutOfRangeAndMissingRequired() {
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 10)
                })
            })
            put("required", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("limit")) })
        }
        assertFalse(JsonSchema.validate(buildJsonObject { put("limit", "99") }, schema).ok)
        assertFalse(JsonSchema.validate(buildJsonObject { }, schema).ok)
    }

    @Test
    fun schemaRejectsEnumOutsideList() {
        val schema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.buildJsonArray {
                        add(JsonPrimitive("list")); add(JsonPrimitive("add"))
                    })
                })
            })
        }
        assertTrue(JsonSchema.validate(buildJsonObject { put("action", "add") }, schema).ok)
        assertFalse(JsonSchema.validate(buildJsonObject { put("action", "drop") }, schema).ok)
    }

    @Test
    fun adapterExposesLegacyFunctionNames() {
        // The LLM keeps calling get_time after the migration.
        val timeManifest = TimeModule().manifest
        val descriptor = ToolDescriptor(
            moduleId = timeManifest.id,
            tool = timeManifest.tools.first { it.name == "get_time" },
            manifest = timeManifest,
            risk = dev.afina.core.model.Risk.LOW,
            timeoutMs = 2000,
            sideEffects = false,
        )
        assertEquals("get_time", descriptor.functionName)
        assertEquals("time:get_time", descriptor.id)
        assertNotNull(descriptor.permissions)
    }
}

private object MemoryModuleManifest {
    val manifest = ModuleManifest(
        id = "memory",
        name = "Память",
        version = "1.0.0",
        author = "Jarvis Core",
        description = "Личные факты",
        type = "host",
        category = "memory",
        permissions = listOf("memory.personal.read", "memory.personal.write", "memory.personal.delete"),
        tools = listOf(ToolManifest("memory_search")),
    )
}
