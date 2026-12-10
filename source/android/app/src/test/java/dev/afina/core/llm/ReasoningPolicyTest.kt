package dev.afina.core.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class ReasoningPolicyTest {
    @Test fun autoDoesNotSpendHighOnEveryAgentTurn() {
        assertEquals("high", ReasoningPolicy.choose(
            "Найди в интернете свежую новость о SpaceX и дай две ссылки", "agent", "auto", "",
        ))
        assertEquals("low", ReasoningPolicy.choose("Привет", "agent", "auto", ""))
        assertEquals("medium", ReasoningPolicy.choose(
            "Объясни, почему небо синее, в двух предложениях", "agent", "auto", "",
        ))
    }

    @Test fun forcedModeWins() {
        assertEquals("low", ReasoningPolicy.choose(
            "Найди в интернете новость", "research", "low", "",
        ))
        assertEquals("", ReasoningPolicy.choose("Привет", "agent", "off", ""))
    }
}
