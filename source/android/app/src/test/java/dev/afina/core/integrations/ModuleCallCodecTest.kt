package dev.afina.core.integrations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleCallCodecTest {
    @Test fun encodeDecodeRoundTripAndRejectMalformedPayload() {
        val call = ModuleScheduledCall(
            callId = "call_1", userId = "u1", moduleId = "tasks", key = "task:t1",
            kind = "task", data = "t1", dueAt = 1_800_000_000_000L,
        )
        val raw = ModuleCallCodec.encode(call)
        val decoded = ModuleCallCodec.decode(raw, callId = "task_row", attempts = 2, accessLocked = true)!!
        assertEquals("task_row", decoded.callId)
        assertEquals("u1", decoded.userId)
        assertEquals("tasks", decoded.moduleId)
        assertEquals("task:t1", decoded.key)
        assertEquals("t1", decoded.data)
        assertEquals(call.dueAt, decoded.dueAt)
        assertEquals(2, decoded.attempts)
        assertTrue(decoded.accessLocked)

        assertNull(ModuleCallCodec.decode("not-json"))
        assertNull(ModuleCallCodec.decode("{\"userId\":\"u\"}"))
        assertTrue(ModuleCallCodec.taskType() == "module.call")
        assertEquals(false, ModuleCallOutcome(true).error != null)
    }
}
