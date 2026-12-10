package dev.afina.core.speech

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextNormalizerTest {
    @Test fun readsPercentAndDates() {
        val s = SpeechTextNormalizer.normalize("Скидка 17% с 14.03.2026.")
        assertTrue(s.contains("17 процентов"))
        assertTrue(s.contains("14 марта 2026"))
    }

    @Test fun hidesLongLinksAndCode() {
        val s = SpeechTextNormalizer.normalize("Смотри https://example.com/very/long и ```val x = 1``` конец.")
        assertTrue(s.contains("ссылка"))
        assertFalse(s.contains("example.com"))
        assertFalse(s.contains("val x"))
    }
}
