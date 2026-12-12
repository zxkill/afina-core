package dev.afina.core.wake

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.StreamingVadSession
import dev.afina.core.app.CoreApp
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises the real reader loop without microphone permissions or real audio. */
class WakeLifecycleTest {
    private val runtime = CoreApp.runtime.also {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".e2e"))
    }

    private class Input(private val broken: Boolean = false) : WakeInput {
        override val loadMs = 0.0
        val accepted = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var reads = 0
        var resets = 0
        var closedDuringRead = false
        @Volatile private var inRead = false

        override fun read(buffer: ShortArray): Int {
            reads++
            if (!broken && reads <= 2) {
                buffer.fill(16384)
                return buffer.size
            }
            inRead = true
            reading.countDown()
            if (!broken) stopped.await(3, TimeUnit.SECONDS)
            inRead = false
            return -3
        }

        override fun accept(window: FloatArray): List<StreamingVadSession.Segment> {
            if (window.size == 512 && window.all { it == 0.5f }) accepted.countDown()
            return emptyList()
        }
        override fun reset() { resets++ }
        override fun stop() = stopped.countDown()
        override fun close() {
            closedDuringRead = inRead
            closed.countDown()
        }
    }

    @Test fun coldMuteTapsTwentyTogglesAndChatRestart() {
        val inputs = mutableListOf<Input>()
        val controller = WakeController(runtime, { Input().also { inputs.add(it) } })
        try {
            runtime.settings.setBool("wake_mute", true)
            assertTrue(controller.start())
            assertEquals(WakeState.MUTED, controller.currentState())
            assertTrue(inputs.isEmpty())
            assertEquals(false, runtime.manualListenHandler?.invoke())
            repeat(10) {
                runtime.settings.setBool("wake_mute", false)
                controller.refreshMute()
                val input = inputs.last()
                assertTrue(input.accepted.await(2, TimeUnit.SECONDS))
                assertTrue(input.reading.await(2, TimeUnit.SECONDS))
                assertEquals(true, runtime.manualListenHandler?.invoke())
                assertEquals(1, input.resets)
                runtime.settings.setBool("wake_mute", true)
                controller.refreshMute()
                assertEquals(WakeState.MUTED, controller.currentState())
                assertTrue(input.closed.await(2, TimeUnit.SECONDS))
                assertFalse(input.closedDuringRead)
            }
            assertEquals(10, inputs.size)
            runtime.settings.setBool("wake_mute", false)
            controller.refreshMute()
            controller.stop()
            assertNull(runtime.manualListenHandler)
            assertTrue(controller.start())
            assertTrue(inputs.last().reading.await(2, TimeUnit.SECONDS))
            assertEquals(WakeState.LISTENING, controller.currentState())
        } finally { controller.release() }
        assertFalse(runtime.wakeState.value.listening)
    }

    @Test fun failedOpenAndRepeatedReadFailureStopListening() {
        val broken = Input(broken = true)
        var denied = true
        val controller = WakeController(runtime, { if (denied) error("denied") else broken })
        try {
            runtime.settings.setBool("wake_mute", false)
            assertFalse(controller.start())
            assertEquals(WakeState.ERROR, controller.currentState())
            denied = false
            controller.refreshMute()
            assertTrue(broken.closed.await(2, TimeUnit.SECONDS))
            assertEquals(3, broken.reads)
            assertEquals(WakeState.ERROR, controller.currentState())
            assertFalse(runtime.wakeState.value.listening)
            assertFalse(controller.triggerManualListen())
        } finally { controller.release() }
    }
}
