package dev.afina.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the core/module boundary: module names and labels must come from
 * manifests, not from core string maps. The test is deliberately narrow so
 * legitimate platform terms (memory extension, calendar permission) do not
 * produce false positives.
 */
class CoreDomainLeakTest {
    private fun read(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        val file = candidates.firstOrNull { it.isFile }
        assertTrue("source not found: $path", file != null)
        return file!!.readText()
    }

    @Test fun wakeSceneHasNoModuleLabels() {
        val source = read("src/main/java/dev/afina/core/wake/WakeController.kt")
        for (label in listOf("Погода", "Память", "Почта", "Календарь", "Таймер", "Будильник")) {
            assertFalse("WakeController still knows $label", source.contains(label))
        }
    }

    @Test fun smallTalkHasNoModuleCapabilityList() {
        val source = read("src/main/java/dev/afina/core/skills/BasicSkills.kt").lowercase()
        for (word in listOf("погод", "почт", "памят", "календар")) {
            assertFalse("BasicSkills still lists $word", source.contains(word))
        }
    }

    @Test fun coreDoesNotHardcodeModuleInstallHintsOrSettings() {
        val orchestrator = read("src/main/java/dev/afina/core/orchestrator/RequestOrchestrator.kt")
        for (text in listOf("Установите «Погоду»", "Установите «Память»", "Установите «Почту»")) {
            assertFalse("orchestrator still knows $text", orchestrator.contains(text))
        }
        val settings = read("src/main/java/dev/afina/core/storage/SettingsRegistry.kt")
        assertFalse("weather setting leaked into core", settings.contains("weather_refresh_min"))
    }
}
