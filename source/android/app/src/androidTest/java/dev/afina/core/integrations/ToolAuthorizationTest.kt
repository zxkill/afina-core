package dev.afina.core.integrations

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.app.CoreApp
import dev.afina.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class ToolAuthorizationTest {
    @Test fun authorizeExceptionStopsExecutionAndIsAudited() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".e2e"))
        val runtime = CoreApp.runtime.toolRuntime
        var executions = 0
        var mode = "fail"
        val module = object : BuiltinModule {
            override val manifest = ModuleManifest(id = "test.auth", name = "Test", version = "1.0.0",
                tools = listOf(ToolManifest("probe")))
            override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? =
                when (mode) {
                    "fail" -> error("internal detail")
                    "cancel" -> throw CancellationException()
                    else -> null
                }
            override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
                executions++
                return ToolCallResult(true, "ok")
            }
        }
        runtime.register(module)
        val principal = AuthenticatedPrincipal("test", null, Role.USER, AuthLevel.DEVICE, "device", Long.MAX_VALUE)
        suspend fun call() = runtime.execute(principal, "test.auth:probe", JsonObject(emptyMap()), mode)
        try {
            val result = call()
            assertEquals("authorization_failed", result.errorCode)
            assertFalse(result.text.contains("internal detail"))
            assertTrue(runtime.recentAudit().any { "authorization_failed" in it.values })
            mode = "cancel"
            try { call(); fail("expected cancellation") } catch (_: CancellationException) {}
            assertEquals(0, executions)
            mode = "allow"
            assertTrue(call().ok)
            assertEquals(1, executions)
        } finally {
            runtime.unregister(module.manifest.id)
        }
    }
}
