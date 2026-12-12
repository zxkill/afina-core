package dev.afina.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderTemplatesTest {
    @Test fun freeKeyedProvidersAreTemplatesOnly() {
        val templates = ProviderTemplates.all().associateBy { it["id"] as String }
        val groq = templates.getValue("groq")
        assertEquals("openai/gpt-oss-20b", groq["model"])
        assertEquals(true, groq["requiresApiKey"])
        assertEquals(true, groq["supportsTools"])

        val openRouter = templates.getValue("openrouter-free")
        assertEquals("openrouter/free", openRouter["model"])
        assertEquals(true, openRouter["requiresApiKey"])
        assertEquals(true, openRouter["supportsTools"])

        val keyless = templates.getValue("kilo-free")
        assertEquals(false, keyless["requiresApiKey"])
        assertTrue((keyless["note"] as String).contains("Бесплатный"))

        val opencode = templates.getValue("opencode")
        assertEquals("https://opencode.ai/zen/v1", opencode["baseUrl"])
        assertEquals("deepseek-v4.1-flash", opencode["model"])
        assertEquals(true, opencode["requiresApiKey"])
        assertEquals(true, opencode["supportsTools"])
    }

    @Test fun opencodeZenShipsAsAReadyKeyedProfile() {
        val profile = LlmConfig().providers.single { it.id == BuiltinProviders.OPENCODE_ID }
        assertEquals("https://opencode.ai/zen/v1", profile.baseUrl)
        assertEquals("deepseek-v4.1-flash", profile.model)
        assertTrue(profile.requiresApiKey)
        assertTrue(profile.supportsTools)
        assertTrue(profile.apiKey.isBlank())
    }
}
