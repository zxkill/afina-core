package dev.afina.core.wake

import dev.afina.core.speechRange
import dev.afina.core.router.IntentRouter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WakeCaptureTest {
    private val matcher = WakeMatcher { listOf("Афина") }

    @Test fun neverExecutePartialCommand() = runBlocking {
        val lengths = mutableListOf<Int>()
        val (_, match) = matcher.recognize(FloatArray(90000), 56000, 0.75f) {
            lengths.add(it.size)
            if (it.size == 56000) "Афина поставь таймер" else "Афина, поставь таймер, пожалуйста, на двенадцать минут"
        }
        assertEquals(listOf(56000, 90000), lengths)
        val routed = IntentRouter().route(match.command)
        assertEquals("timer.set", routed.intent)
        assertEquals("720", routed.params["seconds"])
    }

    @Test fun ambiguousTimerDoesNotExecuteTheFirstDuration() {
        val router = IntentRouter()
        for (command in listOf("поставь таймер", "таймер на пять минут нет на семь", "таймер на минут")) {
            val routed = router.route(command)
            assertEquals("clarify", routed.intent)
            assertEquals("timer_duration_required", routed.reason)
        }
        assertEquals("420", router.route("поставь таймер на семь минут").params["seconds"])
    }

    @Test fun rejectIfFullTranscriptDisagrees() = runBlocking {
        val (_, match) = matcher.recognize(FloatArray(10), 5, 0.75f) {
            if (it.size == 5) "Афина включи" else "другая фраза"
        }
        assertFalse(match.matched)
    }

    @Test fun shortCommandsAndBackgroundSpeechNeedOnePass() = runBlocking {
        var calls = 0
        assertTrue(matcher.recognize(FloatArray(5), 5, 0.75f) { calls++; "Афина время" }.second.matched)
        assertFalse(matcher.recognize(FloatArray(8), 5, 0.75f) { calls++; "время" }.second.matched)
        assertEquals(2, calls)
    }

    @Test fun preRollWrapsAndExcludesTrailingSilence() {
        val ring = RingBuffer(8)
        ring.append(FloatArray(12) { it.toFloat() })
        val voice = floatArrayOf(7f, 8f, 9f)
        assertArrayEquals(floatArrayOf(5f, 6f, 7f, 8f, 9f), ring.withPreRoll(voice, 5, 2), 0f)
        assertSame(voice, ring.withPreRoll(voice, 9, 2))
    }

    @Test fun dictationPreservesSixHundredMillisecondPause() {
        val samples = FloatArray(9606)
        samples[2] = 1f
        samples[9603] = 2f
        val range = speechRange(samples, 2, 9604)!!
        assertEquals(9602, range.size)
        assertEquals(1f, range.first())
        assertEquals(2f, range.last())
        assertNull(speechRange(samples, samples.size, 0))
    }
}
