package dev.afina.core.skills

import dev.afina.core.personality.PersonalityAddress
import dev.afina.core.personality.PersonalityProfile
import dev.afina.core.personality.PersonalityTone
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

    @Test fun greetingFollowsTheSelectedCharacterProfile() {
        val informal = SmallTalkSkill.text(
            "smalltalk.greeting", "Алексей",
            PersonalityProfile(address = PersonalityAddress.INFORMAL, tone = PersonalityTone.FRIENDLY),
        )
        assertTrue(informal, informal.contains("Привет") && informal.contains("Алексей") && informal.contains("ты"))
        val formal = SmallTalkSkill.text(
            "smalltalk.greeting", "Алексей",
            PersonalityProfile(address = PersonalityAddress.FORMAL, tone = PersonalityTone.FRIENDLY),
        )
        assertTrue(formal, formal.contains("Здравствуйте") && formal.contains("вы"))
        assertFalse(formal, formal.contains("Привет"))
        val anonymous = SmallTalkSkill.text(
            "smalltalk.greeting", null,
            PersonalityProfile(address = PersonalityAddress.FORMAL, tone = PersonalityTone.RESERVED),
        )
        assertFalse(anonymous.contains("Алексей"))
        assertFalse(anonymous.contains("null"))
        val identity = SmallTalkSkill.text("smalltalk.identity", null, PersonalityProfile())
        assertTrue(identity, identity.contains("помощница") && identity.contains("Афина"))
        val help = SmallTalkSkill.text(
            "smalltalk.help", null,
            PersonalityProfile(address = PersonalityAddress.FORMAL),
        )
        assertTrue(help, help.contains("Скажите"))
        assertTrue(help, "время" in help && "напоминание" in help && "модул" in help)
    }
}
