package dev.afina.core.integrations

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.app.CoreApp
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.InputType
import dev.afina.core.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Compares the old per-adapter visibility loop with the single-pass snapshot
 * used by AgentRuntime. It runs against the real SQLite-backed ToolRuntime and
 * keeps all test modules process-local; nothing is installed or persisted.
 */
class ToolSelectionBenchmarkTest {
    @Test fun batchSelectionMatchesLegacyAndIsFaster() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".e2e"))
        val runtime = CoreApp.runtime.toolRuntime
        val modules = (1..12).map { index ->
            object : BuiltinModule {
                override val manifest = ModuleManifest(
                    id = "bench.$index",
                    name = "Benchmark $index",
                    version = "1.0.0",
                    tools = (1..5).map { n -> ToolManifest("tool$n", "Benchmark tool") },
                )
                override suspend fun execute(context: ToolCallContext, tool: ToolManifest) =
                    ToolCallResult(true, "ok")
            }
        }
        val principal = AuthenticatedPrincipal(
            deviceId = "bench-device",
            userId = "bench-user",
            role = Role.USER,
            authLevel = AuthLevel.USER,
            tokenKind = "user",
            tokenExpiresAt = Long.MAX_VALUE,
        )
        val request = CoreRequest(
            requestId = "bench-request",
            correlationId = "bench-request",
            sessionId = null,
            deviceId = "bench-device",
            principal = principal,
            speakerIdentity = null,
            authenticationLevel = AuthLevel.USER,
            effectiveUserId = "bench-user",
            inputType = InputType.TEXT,
            content = "benchmark",
            timestamp = System.currentTimeMillis(),
            locale = "ru-RU",
            timezone = "Europe/Moscow",
            origin = "test",
            capabilities = emptySet(),
            executionDeadline = Long.MAX_VALUE,
        )
        try {
            modules.forEach { runtime.register(it) }
            val adapters = runtime.toolAdapters()
            repeat(3) {
                adapters.forEach { it.visibleTo(request) }
                runtime.available(principal, principal.userId, principal.deviceId)
            }
            val legacy = measure(15) {
                adapters.forEach { it.visibleTo(request) }
            }
            val batch = measure(15) {
                runtime.available(principal, principal.userId, principal.deviceId)
            }
            val legacyIds = adapters.filter { it.visibleTo(request) }.map { it.toolId }.toSet()
            val batchIds = runtime.available(principal, principal.userId, principal.deviceId)
                .map { it.id }.toSet()
            assertEquals(legacyIds, batchIds)
            val message = String.format(
                Locale.US,
                "tool selection legacy p50=%.1fms p95=%.1fms; batch p50=%.1fms p95=%.1fms",
                legacy.first, legacy.second, batch.first, batch.second,
            )
            println(message)
            android.util.Log.i("ToolSelectionBenchmark", message)
            assertTrue("batch selection should not be slower", batch.first <= legacy.first)
        } finally {
            modules.forEach { runtime.unregister(it.manifest.id) }
        }
    }

    private fun measure(runs: Int, action: () -> Unit): Pair<Double, Double> {
        val samples = DoubleArray(runs)
        repeat(runs) { index ->
            val started = System.nanoTime()
            action()
            samples[index] = (System.nanoTime() - started) / 1e6
        }
        samples.sort()
        return samples[(runs - 1) / 2] to samples[((runs - 1) * 0.95).toInt().coerceAtMost(runs - 1)]
    }
}
