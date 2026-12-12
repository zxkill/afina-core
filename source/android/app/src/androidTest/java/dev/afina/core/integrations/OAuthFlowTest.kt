package dev.afina.core.integrations

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.app.CoreApp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OAuthFlowTest {
    @Test fun secretOnlyGoesToTokenExchangeAndDisconnectClearsTokens() = runBlocking {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".e2e"))
        val store = CoreApp.runtime.store
        val manifest = ModuleManifest(id = "test.oauth", name = "Test", version = "1.0.0", auth = buildJsonObject {
            put("type", "oauth2")
            put("clientId", "test-client")
            put("authorizationUrl", "https://example.test/authorize")
            put("tokenUrl", "https://example.test/token")
        })
        val user = "test-user"
        store.ensureUserIntegration(user, manifest.id, manifest.version)
        store.saveIntegrationSecrets(user, manifest.id, buildJsonObject { put("clientSecret", "test-only") }.toString())
        val grants = mutableListOf<String>()
        var disconnectDuringExchange = false
        lateinit var oauth: OAuthService
        oauth = OAuthService(store) { endpoint, fields ->
            if (disconnectDuringExchange) oauth.disconnect(user, manifest.id)
            assertEquals("https://example.test/token", endpoint)
            assertEquals("test-only", fields["client_secret"])
            val grant = fields.getValue("grant_type")
            grants.add(grant)
            if (grant == "authorization_code") assertTrue(fields.getValue("code_verifier").isNotBlank())
            buildJsonObject {
                put("access_token", "fixture")
                put("refresh_token", "test-refresh")
                put("expires_in", 1)
            }
        }
        fun start(): String {
            val result = oauth.start(user, manifest, "https://client.test")
            assertFalse(result.toString().contains("test-only"))
            return Uri.parse(result.getValue("url").jsonPrimitive.content).getQueryParameter("state")!!
        }
        val state = start()
        assertTrue(oauth.callback(manifest.id, "code", state).ok)
        assertFalse(oauth.callback(manifest.id, "code", state).ok)
        assertTrue(oauth.isAuthorized(user, manifest.id))
        assertTrue(oauth.token(user, manifest).ok)
        val stale = start()
        oauth.disconnect(user, manifest.id)
        assertFalse(oauth.isAuthorized(user, manifest.id))
        assertFalse(oauth.callback(manifest.id, "code", stale).ok)
        assertFalse(oauth.token(user, manifest).ok)
        assertEquals(listOf("authorization_code", "refresh_token"), grants)
        disconnectDuringExchange = true
        assertFalse(oauth.callback(manifest.id, "code", start()).ok)
        assertFalse(oauth.isAuthorized(user, manifest.id))
    }
}
