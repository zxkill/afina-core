package dev.afina.core.transport

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.app.CoreApp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.UUID

/**
 * Starts the real loopback server and checks the portable handshake plus the
 * latency fields used by the dashboard. It does not create users or touch
 * personal data; the local device token is created by the app itself.
 */
class ServerApiContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun capabilitiesAndStatusExposeCurrentContract() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".e2e"))
        val portFree = try {
            ServerSocket(8091).use { true }
        } catch (_: Throwable) {
            false
        }
        assumeTrue("port 8091 is busy; another Core instance is running", portFree)
        val runtime = CoreApp.runtime
        runtime.initializeLocalDevice()
        val token = runtime.localDeviceToken() ?: error("local device token missing")
        val started = runtime.startServer() || runtime.isServerRunning()
        assertTrue("server did not start", started)
        runtime.setAccessLocked(true, "test")
        try {
            val capabilities = request("GET", "/v1/capabilities", token)
            assertEquals(200, capabilities.first)
            val caps = json.parseToJsonElement(capabilities.second).jsonObject
            assertEquals("1", caps["apiVersion"]?.jsonPrimitive?.content)
            assertTrue(caps["features"]?.toString()?.contains("confirmation") == true)

            val status = request("GET", "/v1/status", token)
            assertEquals(200, status.first)
            val body = json.parseToJsonElement(status.second).jsonObject
            assertTrue(body["locked"]?.jsonPrimitive?.booleanOrNull == true)
            val metrics = body["metrics"]?.jsonObject ?: error("metrics missing")
            listOf(
                "requestP50Ms", "requestP95Ms", "asrP50Ms", "asrP95Ms",
                "llmFirstDeltaP50Ms", "llmFirstDeltaP95Ms",
                "firstAudioP50Ms", "firstAudioP95Ms",
                "toolSelectP50Ms", "toolSelectP95Ms",
            ).forEach { key ->
                assertTrue("missing $key", metrics.containsKey(key))
            }

            // A locked server rejects every command route but keeps status and
            // capabilities readable.
            val query = request("POST", "/v1/query", token, body = "{}".toByteArray())
            assertEquals(403, query.first)
            val transcribe = request(
                "POST", "/v1/voice/transcribe?identify=false", token,
                body = ByteArray(64), contentType = "audio/wav",
            )
            assertEquals(403, transcribe.first)
        } finally {
            runtime.setAccessLocked(false, "test-cleanup")
            runtime.stopServer()
        }
    }

    private fun request(
        method: String,
        path: String,
        token: String,
        body: ByteArray? = null,
        contentType: String = "application/json",
    ): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:8091$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.setRequestProperty("X-Request-Id", UUID.randomUUID().toString())
            conn.setRequestProperty("X-Nonce", UUID.randomUUID().toString())
            conn.setRequestProperty("X-Timestamp", System.currentTimeMillis().toString())
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            conn.disconnect()
        }
    }
}
