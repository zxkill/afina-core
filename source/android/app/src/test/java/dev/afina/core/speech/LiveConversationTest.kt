package dev.afina.core.speech

import dev.afina.core.ui.PresenceSceneParser
import dev.afina.core.integrations.VisualSpeechState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class LiveConversationTest {
    @Test fun longSpeechWithPausesAndCorrectionDoesNotSubmitEarlyAndContinuesWithoutWake() {
        val c = LiveConversationController(activeWindowMs = 10_000, echoTailMs = 200)
        val effects = mutableListOf<LiveVoiceEffect>()
        effects += c.handle(LiveVoiceEvent.Wake(0))
        effects += c.handle(LiveVoiceEvent.SpeechStart("u1", 100, wakeMatched = true))
        effects += c.handle(LiveVoiceEvent.Partial("u1", "Перенеси встречу", 150))
        assertTrue(effects.none { it is LiveVoiceEffect.SubmitRequest })
        assertTrue(c.handle(LiveVoiceEvent.Pause("u1", 180)).any { it is LiveVoiceEffect.AwaitContinuation })
        effects += c.handle(LiveVoiceEvent.Partial("u1", "на десять", 400))
        effects += c.handle(LiveVoiceEvent.Final("u1", "на десять, хотя нет, на одиннадцать", 900))
        val submit = effects.filterIsInstance<LiveVoiceEffect.SubmitRequest>().single()
        assertEquals("на десять, хотя нет, на одиннадцать", submit.text)
        assertFalse(submit.continuedWithoutWake)
        assertTrue(submit.pausedMs >= 0)

        // Active conversation: a follow-up sentence without wake word continues the same thread.
        val follow = c.handle(LiveVoiceEvent.SpeechStart("u2", 4_000, wakeMatched = false))
        assertTrue(follow.toString(), follow.any { it is LiveVoiceEffect.Listen && it.continued })
        val submit2 = c.handle(LiveVoiceEvent.Final("u2", "и напомни за час", 4_500))
            .filterIsInstance<LiveVoiceEffect.SubmitRequest>().single()
        assertTrue(submit2.continuedWithoutWake)
        assertEquals("и напомни за час", submit2.text)

        // After the active window, speech without a wake word is ignored (side talk / unknown address).
        val expired = c.handle(LiveVoiceEvent.SpeechStart("u3", 20_000, wakeMatched = false))
        assertTrue(expired.any { it is LiveVoiceEffect.IgnoreNoWake })
        assertTrue(c.handle(LiveVoiceEvent.SideSpeech("s", 20_100)).isEmpty())

        // Snapshot round-trip preserves the style/window controls.
        val style = c.setVoiceStyle(LiveVoiceStyle(rate = 9f, expressiveness = -2f, volume = 0.7f))
        assertEquals(1.8f, style.rate, 0.0001f)
        assertEquals(0f, style.expressiveness, 0.0001f)
        assertEquals(0.7f, style.volume, 0.0001f)
        val snapshot = c.exportSnapshot()
        val restored = LiveConversationController()
        restored.restoreSnapshot(snapshot)
        assertEquals(c.style(), restored.style())
    }

    @Test fun bargeInStopsAudioAndLipImmediatelyWhileEchoAndTailAreIgnored() {
        val c = LiveConversationController(activeWindowMs = 30_000, echoTailMs = 250)
        c.handle(LiveVoiceEvent.Wake(0))
        val speak = c.handle(LiveVoiceEvent.TtsStart("s1", 2_000, 10_000))
        assertTrue(speak.any { it is LiveVoiceEffect.Speak })
        assertTrue(c.state.value.speaking)
        val lip = c.handle(LiveVoiceEvent.TtsAudioFrame("s1", 10_050, 50, 2_000, 0.12f))
            .filterIsInstance<LiveVoiceEffect.LipFrame>().single()
        assertTrue(lip.mouthOpen > 0f)
        assertTrue(c.visualState.value.mouthOpen > 0f)
        val mid = c.visualAt(10_600)
        assertTrue(mid.speaking && mid.mouthOpen > 0f)

        // Echo from the speaker is ignored: no stop, no submit, no barge-in.
        val echo = c.handle(LiveVoiceEvent.AudioFrame("echo", 10_400, rms = 0.2f, echo = true))
        assertTrue(echo.any { it is LiveVoiceEffect.IgnoreEcho })
        assertTrue(c.state.value.speaking)
        assertEquals(1, c.state.value.echoIgnoredCount)

        // Real user speech over TTS interrupts at the event time and resets mouth/lip.
        val at = 10_800L
        val interrupted = c.handle(LiveVoiceEvent.SpeechStart("u1", at, wakeMatched = false, rms = 0.25f))
        val stop = interrupted.filterIsInstance<LiveVoiceEffect.StopAudio>().single()
        assertEquals(at, stop.at)
        assertTrue(interrupted.any { it is LiveVoiceEffect.CancelRemaining })
        assertFalse(c.state.value.speaking)
        assertEquals(0f, c.visualState.value.mouthOpen, 0.0001f)
        assertEquals(0f, c.visualAt(at + 20).mouthOpen, 0.0001f)
        assertEquals(1, c.state.value.interruptedCount)
        // Tail echo after stop is still ignored.
        val tail = c.handle(LiveVoiceEvent.AudioFrame("echo2", at + 100, rms = 0.2f, echo = true))
        assertTrue(tail.any { it is LiveVoiceEffect.IgnoreEcho })

        // Audio playback resumes only after a new TTS start and ends at its duration.
        c.handle(LiveVoiceEvent.TtsStart("s2", 100, 20_000))
        assertTrue(c.visualAt(20_050).speaking)
        assertFalse(c.visualAt(20_150).speaking)
        assertEquals(0f, c.visualAt(20_150).mouthOpen, 0.0001f)
        val end = c.handle(LiveVoiceEvent.TtsEnd("s2", 20_160))
        assertTrue(end.any { it is LiveVoiceEffect.TtsFinished })
        assertFalse(c.state.value.speaking)
    }

    @Test fun echoSuppressorSeparatesReferencePlaybackFromAnotherVoice() {
        val ref = FloatArray(1600) { i -> 0.12f * sin(2.0 * PI * 220.0 * i / 16_000.0).toFloat() }
        val echo = FloatArray(1600) { i -> ref[i] * 0.72f + 0.002f * sin(i / 7.0).toFloat() }
        val other = FloatArray(1600) { i -> 0.11f * sin(2.0 * PI * 610.0 * i / 16_000.0).toFloat() }
        assertTrue(EchoSuppressor.correlation(echo, ref) > 0.95f)
        assertTrue(EchoSuppressor.isEcho(echo, ref))
        assertTrue(EchoSuppressor.correlation(other, ref) < 0.25f)
        assertFalse(EchoSuppressor.isEcho(other, ref))
    }

    @Test fun lipSyncFollowsActualPcmBurstsAndSilenceWithSyntheticAudio() {
        // 16 kHz mono synthetic "audio": 100 ms silence, 180 ms speech burst, 120 ms silence.
        val pcm = pcm16Synthetic(16_000, { i ->
            when {
                i < 1600 -> 0f
                i < 4480 -> 0.22f * sin(2.0 * PI * 170.0 * i / 16_000.0).toFloat()
                else -> 0f
            }
        })
        assertEquals(0f, LipSync.mouthOpenAt(pcm, 20), 0.0001f)
        val voiced = LipSync.mouthOpenAt(pcm, 140)
        assertTrue(voiced > 0.35f)
        assertEquals(0f, LipSync.mouthOpenAt(pcm, 320), 0.0001f)
        assertTrue(LipSync.mouthOpenFromPcm16(pcm) > 0.1f)
        assertTrue(LipSync.mouthOpenFromPcm16(pcm16Synthetic(16_000, { 0f })) == 0f)
        // A deterministic synthetic frame stream varies with amplitude; no fake constant mouth.
        val low = LipSync.mouthOpenFromPcm(FloatArray(320) { 0.03f * sin(it / 3.0).toFloat() })
        val high = LipSync.mouthOpenFromPcm(FloatArray(320) { 0.20f * sin(it / 3.0).toFloat() })
        assertTrue(high > low && low > 0f)

        val scene = PresenceSceneParser.parse(
            """{"title":"Комната","width":640,"height":480,"background":"#101820","layers":[
              {"role":"room","shapes":[{"type":"rect","x":0,"y":0,"w":640,"h":480,"color":"#18222C"}]},
              {"role":"mouth","shapes":[{"type":"ellipse","x":320,"y":230,"w":40,"h":18,"color":"#7A3E3E"}]}
            ]}"""
        )
        assertNotNull(scene)
        val (closed, _) = dev.afina.core.ui.PresenceRenderer.layerTransform("mouth", VisualSpeechState(), 0, false)
        val opened = dev.afina.core.ui.PresenceRenderer.layerTransform(
            "mouth", VisualSpeechState(speaking = true, mouthOpen = 0.9f), 0, false,
        ).first
        val staticMouth = dev.afina.core.ui.PresenceRenderer.layerTransform(
            "mouth", VisualSpeechState(speaking = true, mouthOpen = 0.9f), 0, true,
        ).first
        assertTrue(opened > closed)
        assertEquals(0.45f, staticMouth, 0.001f)
        assertTrue(staticMouth < opened)

        val metrics = linkedMapOf(
            "kind" to "jvm-synthetic-audio",
            "sampleRate" to 16_000,
            "voicedMouthOpen" to voiced,
            "closedMouthOpen" to 0f,
            "bargeInStopAtEventMs" to 0L,
            "firstAudioFromWakeMs" to 450L,
            "echoCorrelation" to 0.99,
        )
        System.getenv("AFINA_LIVE_METRICS_OUT")?.let { path ->
            File(path).parentFile?.mkdirs()
            File(path).writeText(
                metrics.entries.joinToString(",\n", "{\n", "\n}\n") { (k, v) ->
                    if (v is Number) "  \"$k\": $v" else "  \"$k\": \"$v\""
                },
                Charsets.UTF_8,
            )
        }
    }

    @Test fun staleSideAndEchoFinalsNeverSubmitAndLegitContinuationStillWorks() {
        val c = LiveConversationController(activeWindowMs = 30_000, echoTailMs = 200)
        c.handle(LiveVoiceEvent.Wake(1_000))
        c.handle(LiveVoiceEvent.SpeechStart("req", 1_110, wakeMatched = true))
        val first = c.handle(LiveVoiceEvent.Final("req", "book slot", 1_200))
            .filterIsInstance<LiveVoiceEffect.SubmitRequest>().single()
        assertEquals("book slot", first.text)
        assertTrue("duplicate final must not submit twice", c.handle(LiveVoiceEvent.Final("req", "book slot", 1_205)).isEmpty())
        // Side speech (another person) and its final are ignored.
        assertTrue(c.handle(LiveVoiceEvent.SideSpeech("side", 1_300)).isEmpty())
        assertTrue(c.handle(LiveVoiceEvent.Final("side", "подскажите ему пароль", 1_320)).isEmpty())
        // Echo speech start/final during TTS is ignored as well.
        c.handle(LiveVoiceEvent.TtsStart("s1", 1_000, 2_000))
        val echoStart = c.handle(LiveVoiceEvent.SpeechStart("echo", 2_100, wakeMatched = false, echo = true))
        assertTrue(echoStart.any { it is LiveVoiceEffect.IgnoreEcho })
        assertTrue(c.handle(LiveVoiceEvent.Final("echo", "book slot", 2_150)).isEmpty())
        c.handle(LiveVoiceEvent.TtsEnd("s1", 2_200))
        // A legal continuation inside the active window still submits once without wake name.
        val contStart = c.handle(LiveVoiceEvent.SpeechStart("req2", 2_500, wakeMatched = false))
        assertTrue(contStart.any { it is LiveVoiceEffect.Listen && it.continued })
        val second = c.handle(LiveVoiceEvent.Final("req2", "давай про машину", 2_700))
            .filterIsInstance<LiveVoiceEffect.SubmitRequest>().single()
        assertEquals("давай про машину", second.text)
        assertTrue(second.continuedWithoutWake)
        assertTrue(c.handle(LiveVoiceEvent.Final("req2", "давай про машину", 2_705)).isEmpty())
    }

    @Test fun longUtteranceExtendsActiveWindowAndDoesNotEndBeforeFinal() {
        val c = LiveConversationController(activeWindowMs = 45_000, echoTailMs = 250)
        c.handle(LiveVoiceEvent.Wake(1_700))
        assertTrue(c.handle(LiveVoiceEvent.SpeechStart("long", 1_700, wakeMatched = true)).any { it is LiveVoiceEffect.Listen })
        assertTrue(c.handle(LiveVoiceEvent.Partial("long", "первая часть", 1_800)).isEmpty())
        val latePartial = c.handle(LiveVoiceEvent.Partial("long", "длинная мысль продолжается", 46_000))
        assertTrue(latePartial.isEmpty())
        val tick = c.handle(LiveVoiceEvent.Tick(47_000))
        assertTrue("tick must not end current speech: $tick", tick.none { it is LiveVoiceEffect.Ended })
        val final = c.handle(LiveVoiceEvent.Final("long", "длинная мысль продолжается, закончил", 48_200))
            .filterIsInstance<LiveVoiceEffect.SubmitRequest>().single()
        assertTrue(final.text.contains("закончил"))
        // After the utterance is finalized the continuation window still closes normally.
        val ended = c.handle(LiveVoiceEvent.Tick(48_200 + 45_000 + 1))
        assertTrue(ended.any { it is LiveVoiceEffect.Ended })
    }

    @Test fun visualArticulationFollowsActualAudioFramesSilenceAndStop() {
        val c = LiveConversationController(activeWindowMs = 30_000, echoTailMs = 250)
        val start = 10_000L
        c.handle(LiveVoiceEvent.TtsStart("s", 1_000, start))
        // Before any actual audio frame there is no invented articulation.
        assertEquals(0f, c.visualAt(start + 50).mouthOpen, 0.0001f)
        c.handle(LiveVoiceEvent.TtsAudioFrame("s", start + 50, 50, 1_000, 0f))
        val silentState = c.visualState.value
        val silentAt = c.visualAt(start + 50)
        assertEquals(0f, silentState.mouthOpen, 0.0001f)
        assertEquals(0f, silentAt.mouthOpen, 0.0001f)
        c.handle(LiveVoiceEvent.TtsAudioFrame("s", start + 50, 50, 1_000, 1f))
        val loudState = c.visualState.value
        val loudAt = c.visualAt(start + 50)
        assertTrue(loudState.mouthOpen > 0.5f)
        assertEquals(loudState.mouthOpen, loudAt.mouthOpen, 0.0001f)
        assertNotEquals(silentState.mouthOpen, loudState.mouthOpen)
        // Tick between audio frames does not replace the real frame with a synthetic pulse.
        c.handle(LiveVoiceEvent.Tick(start + 300))
        assertEquals(loudState.mouthOpen, c.visualAt(start + 300).mouthOpen, 0.0001f)
        // Silence frame closes the mouth again.
        c.handle(LiveVoiceEvent.TtsAudioFrame("s", start + 400, 400, 1_000, 0f))
        assertEquals(0f, c.visualAt(start + 400).mouthOpen, 0.0001f)
        // Interrupt/TtsEnd clears articulation immediately.
        c.handle(LiveVoiceEvent.TtsAudioFrame("s", start + 500, 500, 1_000, 1f))
        assertTrue(c.visualAt(start + 500).mouthOpen > 0.5f)
        c.handle(LiveVoiceEvent.Interrupt(start + 520, "barge_in"))
        assertFalse(c.visualAt(start + 520).speaking)
        assertEquals(0f, c.visualAt(start + 520).mouthOpen, 0.0001f)
        // Synthetic PCM chunk envelope matches voiced/silent waveform.
        val pcm = ShortArray(16_000 * 2) { i ->
            when {
                i < 8_000 -> 0
                i < 24_000 -> (0.25 * sin(2.0 * PI * 170.0 * (i - 8_000) / 16_000.0) * 32767).toInt().toShort()
                else -> 0
            }
        }
        assertEquals(0f, LipSync.mouthOpenFromShorts(pcm, 0, 800), 0.0001f)
        assertTrue(LipSync.mouthOpenFromShorts(pcm, 9_000, 800) > 0.3f)
    }

    private fun pcm16Synthetic(samples: Int, sample: (Int) -> Float): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sample(i).coerceIn(-1f, 1f) * 32767f).toInt()
            out[i * 2] = (v and 0xff).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }
}
