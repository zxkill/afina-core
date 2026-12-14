package dev.afina.core.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryPrivacyTest {
    @Test fun morphologyIsAccepted() {
        assertTrue(MemoryPrivacyFilter.supportedBySource(
            "Пользователь работает инженером в Казани",
            "Меня зовут Алекс, я работаю инженером в Казани.",
        ))
        assertTrue(MemoryPrivacyFilter.supportedBySource(
            "Пользователь любит зелёный чай",
            "Я не люблю кофе, а предпочитаю зелёный чай.",
        ))
    }

    @Test fun shortTaxIdMustBeAWholeWord() {
        assertTrue(MemoryPrivacyFilter.safeForCloud(
            "Напиши длинный подробный ответ о Солнечной системе.",
        ))
        assertFalse(MemoryPrivacyFilter.safeForCloud(
            "Мой ИНН 770123456789, проверь документ.",
        ))
    }

    @Test fun inventedOrChangedFactsAreRejected() {
        assertFalse(MemoryPrivacyFilter.supportedBySource(
            "Пользователь живёт в Москве",
            "Я живу в Казани.",
        ))
        assertFalse(MemoryPrivacyFilter.supportedBySource(
            "Пользователь любит какао",
            "Я не люблю кофе.",
        ))
    }

    @Test fun bankVocabularyIsNotASecret() {
        assertTrue(MemoryPrivacyFilter.safeForAgent("удали письма от Альфа-Банка"))
        assertTrue(MemoryPrivacyFilter.safeForAgent("покажи счёт за декабрь"))
        assertFalse(MemoryPrivacyFilter.safeForAgent("мой пароль hunter2"))
    }

    @Test fun mailResultKeepsIdsAndMasksCardNumbers() {
        val line = "[id=19e4b4e4feede1c1] \"Альфа-Банк\" <pds@alfabank.ru> — карта 4111 1111 1111 1111"
        val redacted = MemoryPrivacyFilter.redactForAgent(line)
        assertTrue(redacted, "[id=19e4b4e4feede1c1]" in redacted)
        assertTrue(redacted, "Альфа-Банк" in redacted)
        assertFalse(redacted, "4111 1111 1111 1111" in redacted)
    }
}
