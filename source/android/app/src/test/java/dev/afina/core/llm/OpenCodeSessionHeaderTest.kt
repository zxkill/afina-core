package dev.afina.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeSessionHeaderTest {
    @Test fun validProvidedSessionIsKeptExactForOpenCodeVendors() {
        for (vendor in listOf("opencode_go", "opencode", "OPENCODE_GO")) {
            assertEquals("sess_existing_123", openCodeSessionHeader(vendor, "sess_existing_123"))
            assertEquals(
                "sess_existing_123",
                openCodeSessionHeader(vendor, "sess_existing_123", mapOf("x-opencode-session" to "header-session")),
            )
        }
    }

    @Test fun missingOrBlankSessionGetsOpaqueFallbackForOpenCodeVendors() {
        for (vendor in listOf("opencode_go", "opencode")) {
            for (missing in listOf(null, "", "   ")) {
                val first = openCodeSessionHeader(vendor, missing)
                val second = openCodeSessionHeader(vendor, missing)
                assertNotNull(first)
                val value = first!!
                assertTrue(value, value.matches(Regex("ses_[0-9a-f]{32}")))
                assertNotEquals(value, second)
                assertTrue(!value.contains("job_") && !value.contains("user"))
            }
        }
    }

    @Test fun explicitProfileHeaderIsKeptAndBlankFallsBack() {
        assertEquals(
            "profile-session",
            openCodeSessionHeader("opencode_go", null, mapOf("X-OpenCode-Session" to "profile-session")),
        )
        assertTrue(
            openCodeSessionHeader("opencode_go", null, mapOf("x-opencode-session" to " "))!!.matches(Regex("ses_[0-9a-f]{32}")),
        )
    }

    @Test fun otherProvidersDoNotReceiveOpenCodeSessionHeader() {
        for (vendor in listOf("kilo", "pollinations", "groq", "openrouter", "deepseek", "custom", "mock", "openai")) {
            assertNull(vendor, openCodeSessionHeader(vendor, null))
            assertNull(vendor, openCodeSessionHeader(vendor, "sess_existing_123"))
        }
    }
}
