package dev.afina.core.app

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.Role
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessLockTest {
    @Test fun lockBlocksToolsAndClearsConversation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".e2e"))
        val runtime = CoreApp.runtime
        val principal = AuthenticatedPrincipal(
            deviceId = "lock-device",
            userId = "lock-user",
            role = Role.USER,
            authLevel = AuthLevel.USER,
            tokenKind = "user",
            tokenExpiresAt = Long.MAX_VALUE,
        )
        try {
            runtime.setAccessLocked(false, "test")
            runtime.updateServerState(phrase = "секретная фраза", reply = "секретный ответ")
            runtime.setAccessLocked(true, "test")
            assertTrue(runtime.isAccessLocked())
            assertTrue(runtime.serverState.value.locked)
            assertTrue(runtime.serverState.value.lastPhrase.isEmpty())
            assertTrue(runtime.serverState.value.lastReply.isEmpty())
            val blocked = runtime.toolRuntime.execute(
                principal, "time:get_time", JsonObject(emptyMap()), "lock-test",
            )
            assertEquals("locked", blocked.errorCode)

            runtime.setAccessLocked(false, "test")
            assertFalse(runtime.isAccessLocked())
            assertFalse(runtime.serverState.value.locked)
        } finally {
            runtime.setAccessLocked(false, "test-cleanup")
            runtime.updateServerState(phrase = "", reply = "")
        }
    }
}
