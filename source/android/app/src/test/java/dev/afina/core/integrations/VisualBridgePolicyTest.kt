package dev.afina.core.integrations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualBridgePolicyTest {
    @Test fun privateVisualFrameRequiresSignedInActualViewerLocalDeviceAndUnlock() {
        val private = resolveVisualFrameAccess(
            requestedUserId = "owner",
            requestedDeviceId = "dev_local",
            currentUserId = "owner",
            localDeviceId = "dev_local",
            locked = false,
            localMode = "active",
            moduleEnabled = true,
        )
        assertEquals("owner", private!!.userId)
        assertEquals("dev_local", private.deviceId)
        assertTrue(private.trustedPrivate)
    }

    @Test fun wrongViewerLockedHiddenOrDisabledFailsClosedAndOtherScreensAreSharedOnly() {
        assertNull(resolveVisualFrameAccess("other", "dev_local", "owner", "dev_local", false, "active", true))
        assertNull(resolveVisualFrameAccess("", "dev_local", "owner", "dev_local", false, "active", true))
        assertNull(resolveVisualFrameAccess("owner", "dev_local", null, "dev_local", false, "active", true))
        assertNull(resolveVisualFrameAccess("owner", "dev_local", "owner", "dev_local", true, "active", true))
        assertNull(resolveVisualFrameAccess("owner", "dev_local", "owner", "dev_local", false, "hidden", true))
        assertNull(resolveVisualFrameAccess("owner", "dev_local", "owner", "dev_local", false, "active", false))
        assertNull(resolveVisualFrameAccess("owner", " ", "owner", "dev_local", false, "active", true))
        assertNull(resolveVisualFrameAccess("owner", "dev_local", "owner", null, false, "active", true))

        val sharedScreen = resolveVisualFrameAccess(
            requestedUserId = "owner",
            requestedDeviceId = "shared_screen",
            currentUserId = "owner",
            localDeviceId = "dev_local",
            locked = false,
            localMode = "active",
            moduleEnabled = true,
        )
        assertEquals("owner", sharedScreen!!.userId)
        assertEquals("shared_screen", sharedScreen.deviceId)
        assertFalse(sharedScreen.trustedPrivate)
    }

    @Test fun legacyBridgeStaysThreeArgAndContextBridgeIsAdditive() {
        val legacy = ModuleVisualBridge::class.java.getMethod(
            "visualFrame", String::class.java, String::class.java, VisualSpeechState::class.java,
        )
        assertEquals(VisualFrame::class.java, legacy.returnType)
        val contextual = ModuleVisualBridgeContext::class.java.getMethod(
            "visualFrame", VisualFrameRequest::class.java,
        )
        assertEquals(VisualFrame::class.java, contextual.returnType)
        val state = VisualSpeechState(speaking = true, mouthOpen = 0.5f)
        assertEquals(state, VisualFrameRequest("u", "d", "d", true, state).speech)
    }
}
