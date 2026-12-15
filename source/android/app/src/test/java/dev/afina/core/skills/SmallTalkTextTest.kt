package dev.afina.core.skills

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmallTalkTextTest {
    @Test fun capabilityAnswersStayUserFacing() {
        for (intent in listOf("smalltalk.identity", "smalltalk.help", "smalltalk.wellbeing")) {
            val text = SmallTalkSkill.text(intent, null).lowercase()
            for (technical in listOf(
                "fold 5", "цифровое ядро", "диагност", "sdk", "api", "json",
                "провайдер", "модель", "база данных", "логи", "gigaam", "silero",
                "погод", "почт", "памят", "календар", "weather", "email",
            )) {
                assertFalse("$intent contains $technical: $text", text.contains(technical))
            }
        }
    }

    @Test fun helpMentionsEverydayCapabilities() {
        val help = SmallTalkSkill.text("smalltalk.help", null).lowercase()
        for (word in listOf("время", "напоминание", "модул")) {
            assertTrue(word, help.contains(word))
        }
    }

    @Test fun greetingKeepsTheNameForAKnownUser() {
        assertTrue(SmallTalkSkill.text("smalltalk.greeting", "Алексей").contains("Алексей"))
        assertFalse(SmallTalkSkill.text("smalltalk.greeting", null).contains("null"))
    }
}
