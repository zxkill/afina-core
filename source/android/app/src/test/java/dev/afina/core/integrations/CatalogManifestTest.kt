package dev.afina.core.integrations

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The git manifest is the runtime catalog; validate data-only edits before push. */
class CatalogManifestTest {
    private fun s(o: JsonObject, key: String): String =
        o[key]?.jsonPrimitive?.content.orEmpty()

    @Test fun catalogManifestIsConsistent() {
        val file = listOf(
            File("../../../modules/registry.json"),
            File("../../modules/registry.json"),
            File("modules/registry.json"),
        ).firstOrNull { it.isFile }
        assertNotNull("modules/registry.json not found", file)
        val root = Json.parseToJsonElement(file!!.readText()).jsonObject
        assertEquals("1", s(root, "schema"))
        assertTrue(s(root, "updatedAt").isNotBlank())
        val modules = root["modules"]!!.jsonArray
        assertTrue(modules.isNotEmpty())
        val version = Regex("^\\d+\\.\\d+\\.\\d+")
        val sha = Regex("^[0-9a-f]{64}$")
        for (el in modules) {
            val m = el.jsonObject
            val id = s(m, "id")
            val ex = m["executable"]!!.jsonObject
            assertEquals("$id version mismatch", s(m, "version"), s(ex, "version"))
            assertEquals("$id minServerVersion mismatch", s(m, "minServerVersion"), s(ex, "minServerVersion"))
            assertEquals("$id sha256 mismatch", s(m, "sha256"), s(ex, "sha256"))
            assertEquals("$id signature mismatch", s(m, "signature"), s(ex, "signature"))
            assertTrue("$id bad version", version.containsMatchIn(s(ex, "version")))
            assertTrue("$id bad minServerVersion", version.containsMatchIn(s(ex, "minServerVersion")))
            assertTrue("$id bad sha256", sha.matches(s(ex, "sha256")))
            assertTrue("$id missing signature", s(ex, "signature").isNotBlank())
            assertTrue("$id manifestUrl must be https", s(m, "manifestUrl").startsWith("https://"))
            assertTrue("$id packageUrl must be https", s(ex, "packageUrl").startsWith("https://"))
        }
    }
}
