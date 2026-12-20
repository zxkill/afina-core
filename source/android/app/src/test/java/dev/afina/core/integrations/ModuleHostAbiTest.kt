package dev.afina.core.integrations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleHostAbiTest {
    @Test fun projectBridgeStaysAnAdditivePropertyAndDoesNotChangeConstructorSignature() {
        val constructors = ModuleHost::class.java.declaredConstructors
        assertTrue(constructors.any { it.parameterCount == 14 })
        assertTrue(
            "ModuleHost constructor must stay binary-compatible with SDK v1 (no projectBridge parameter)",
            constructors.none { constructor ->
                constructor.parameterTypes.any { it.name == ModuleProjectBridge::class.java.name }
            },
        )
        val getter = ModuleHost::class.java.getMethod("getProjectBridge")
        assertEquals(ModuleProjectBridge::class.java, getter.returnType)
        val visualGetter = ModuleHost::class.java.getMethod("getVisualBridge")
        assertEquals(ModuleVisualBridge::class.java, visualGetter.returnType)
        assertTrue(
            "visualBridge must also stay outside the SDK v1 constructor",
            constructors.none { constructor ->
                constructor.parameterTypes.any { it.name == ModuleVisualBridge::class.java.name }
            },
        )
    }

    @Test fun projectBridgeHasFailClosedDefaultImplementation() {
        val default = object : ModuleProjectBridge {}
        assertNull(default.handoffProject("user", "handoff", "title", "goal", emptyList(), null, null, emptyMap()))
        assertNull(UnavailableModuleProjectBridge.handoffProject("user", "handoff", "title", "goal", emptyList(), null, null, emptyMap()))
    }
}
