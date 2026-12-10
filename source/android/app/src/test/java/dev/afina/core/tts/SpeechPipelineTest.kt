package dev.afina.core.tts

import dev.afina.core.WavReader
import dev.afina.core.wavBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPipelineTest {
    private val caps = TtsCapabilities(
        engine = "silero", model = "test", available = true,
        nativeNormalization = true, stress = true, yo = true,
        expressive = true, ssml = false, pauses = true, prosody = true,
        streaming = true, sampleRate = 48_000, sampleRates = listOf(24_000, 48_000),
    )

    @Test
    fun markdownAndLinksNeverReachTheEngine() {
        val out = SpeechNormalizer.prepare(
            "**Важно!** [ссылка](https://example.com) и `код`\n\nНовый абзац.",
            caps, TtsConfig(expressive = false, pauses = false),
        )
        assertFalse(out.contains("**"))
        assertFalse(out.contains("https://"))
        assertFalse(out.contains("`"))
        assertTrue(out.contains("ссылка"))
        assertTrue(out.contains("Новый абзац"))
    }

    @Test
    fun dictionaryUsesWholeWordsOnly() {
        val out = SpeechNormalizer.prepare(
            "Замок и замочный механизм.",
            caps, TtsConfig(dictionary = mapOf("замок" to "тест")),
        )
        assertTrue(out.contains("тест"))
        assertTrue(out.contains("замочный"))
    }

    @Test
    fun paragraphPauseIsPreservedForEnginesThatSupportIt() {
        val out = SpeechNormalizer.prepare(
            "Первый абзац.\n\nВторой абзац.",
            caps, TtsConfig(pauses = true),
        )
        assertTrue(out.contains("{pause:260}"))
    }

    @Test
    fun expressiveEmphasisIsConvertedToLogicalStress() {
        val out = SpeechNormalizer.prepare(
            "Это **очень** важно.",
            caps, TtsConfig(expressive = true),
        )
        assertTrue(out.contains("*очень*"))
    }

    @Test
    fun resamplerProducesExpectedDuration() {
        val source = FloatArray(48_000) { 0.1f }
        val out = TtsWav.resample(source, 48_000, 24_000)
        assertEquals(24_000, out.size)
    }

    @Test
    fun wavConversionRewritesHeaderAndRate() {
        val samples = FloatArray(48_000) { 0.1f }
        val wav = samples.wavBytes(48_000)
        val (converted, rate) = TtsWav.convert(wav, 24_000)
        assertEquals(24_000, rate)
        val read = WavReader.read(converted)
        assertEquals(24_000, read.sampleRate)
        assertEquals(24_000, read.samples.size)
        assertTrue(TtsWav.audioMs(converted) in 999.0..1001.0)
    }
}
