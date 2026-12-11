package dev.afina.core.dashboard

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetArgsTest {

    private val defaults = buildJsonObject {
        put("city", JsonPrimitive("Магнитогорск"))
        put("limit", JsonPrimitive(5))
    }

    @Test
    fun instanceSettingsOverrideDefaults() {
        val merged = mergeWidgetArgs(defaults, """{"city":"Челябинск"}""")
        assertEquals("Челябинск", (merged["city"] as JsonPrimitive).content)
        assertEquals("5", (merged["limit"] as JsonPrimitive).content)
    }

    @Test
    fun emptySettingsKeepDefaults() {
        val merged = mergeWidgetArgs(defaults, null)
        assertEquals("Магнитогорск", (merged["city"] as JsonPrimitive).content)
    }

    @Test
    fun malformedSettingsDoNotDropDefaults() {
        val merged = mergeWidgetArgs(defaults, "not-json")
        assertEquals("Магнитогорск", (merged["city"] as JsonPrimitive).content)
        assertTrue(merged.containsKey("limit"))
    }

    @Test
    fun emptyDefaultsReturnInstanceValues() {
        val merged = mergeWidgetArgs(JsonObject(emptyMap()), """{"query":"почта"}""")
        assertEquals("почта", (merged["query"] as JsonPrimitive).content)
    }
}
