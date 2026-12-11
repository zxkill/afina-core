package dev.afina.core.integrations

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

class TimeWidgetTest {

    private object MemoryStorage : ModuleStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun file(name: String): File = File("build/tmp/time-widget-$name")
    }

    private fun context(locale: String) = WidgetContext(
        moduleId = "time",
        widgetId = "time.current",
        instanceId = "test",
        userId = "owner",
        size = WidgetSize.MEDIUM,
        settings = JsonObject(emptyMap()),
        moduleSettings = JsonObject(emptyMap()),
        secrets = JsonObject(emptyMap()),
        locale = locale,
        storage = MemoryStorage,
    )

    private fun render(locale: String): WidgetPayload.Card = runBlocking {
        val module = TimeModule(
            now = { ZonedDateTime.of(2026, 12, 11, 10, 0, 0, 0, ZoneId.of("UTC")) },
        )
        module.widgetProvider("time.current")!!.render(context(locale)) as WidgetPayload.Card
    }

    @Test
    fun englishLocaleUsesEnglishDate() {
        assertEquals("Friday, 11 December 2026", render("en").subtitle)
    }

    @Test
    fun russianLocaleKeepsRussianDate() {
        assertEquals("пятница, 11 декабря 2026 года", render("ru").subtitle)
    }
}
