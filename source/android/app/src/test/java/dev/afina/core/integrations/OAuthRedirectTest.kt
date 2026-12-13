package dev.afina.core.integrations

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthRedirectTest {

    private val moduleId = "dev.afina.email"
    private val empty = JsonObject(emptyMap())
    private val loopback = "http://127.0.0.1:8091/v1/oauth/callback/$moduleId"

    @Test
    fun `defaults to the phone loopback listener`() {
        assertEquals(
            loopback,
            resolveOAuthRedirect(empty, empty, moduleId, publicBaseUrl = "", loopbackPort = 8091),
        )
    }

    @Test
    fun `published https base keeps the reverse proxy flow`() {
        assertEquals(
            "https://afina.example.com/v1/oauth/callback/$moduleId",
            resolveOAuthRedirect(
                empty, empty, moduleId,
                publicBaseUrl = "https://afina.example.com/", loopbackPort = 8091,
            ),
        )
    }

    @Test
    fun `explicit module redirect wins over the base`() {
        val settings = buildJsonObject { put("redirectUri", "https://custom.example.com/cb") }
        assertEquals(
            "https://custom.example.com/cb",
            resolveOAuthRedirect(
                settings, empty, moduleId,
                publicBaseUrl = "https://afina.example.com", loopbackPort = 8091,
            ),
        )
    }

    @Test
    fun `plain http outside loopback is rejected`() {
        val settings = buildJsonObject { put("redirectUri", "http://192.168.31.65:8443/cb") }
        assertNull(
            resolveOAuthRedirect(settings, empty, moduleId, publicBaseUrl = "", loopbackPort = 8091),
        )
        assertFalse(isAllowedRedirectUri("http://evil.example.com/cb"))
    }

    @Test
    fun `loopback hostnames are allowed`() {
        assertTrue(isAllowedRedirectUri("http://127.0.0.1:8091/v1/oauth/callback/$moduleId"))
        assertTrue(isAllowedRedirectUri("http://localhost:8091/v1/oauth/callback/$moduleId"))
        assertFalse(isAllowedRedirectUri("http://127.0.0.1/v1/oauth/callback/$moduleId"))
    }

    @Test
    fun `https is allowed anywhere`() {
        assertTrue(isAllowedRedirectUri("https://afina.example.com/cb"))
        assertFalse(isAllowedRedirectUri("afina.example.com/cb"))
    }
}
