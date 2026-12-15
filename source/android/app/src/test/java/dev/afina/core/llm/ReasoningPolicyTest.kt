package dev.afina.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReasoningPolicyTest {
    @Test fun autoSkipsThinkingForCommandsAndKeepsBudgetForQuestions() {
        assertEquals("high", ReasoningPolicy.choose(
            "Найди в интернете свежую новость о SpaceX и дай две ссылки", "agent", "auto", "",
        ))
        assertEquals("off", ReasoningPolicy.choose("Привет", "agent", "auto", ""))
        assertEquals("off", ReasoningPolicy.choose("удали письма за вчера", "agent", "auto", ""))
        assertEquals("off", ReasoningPolicy.choose("добавь молоко в список", "agent", "auto", ""))
        assertEquals("medium", ReasoningPolicy.choose(
            "Объясни, почему небо синее, в двух предложениях", "agent", "auto", "",
        ))
        assertEquals("medium", ReasoningPolicy.choose(
            "Кто такой Наполеон Бонапарт?", "agent", "auto", "",
        ))
    }

    @Test fun forcedModeWins() {
        assertEquals("low", ReasoningPolicy.choose(
            "Найди в интернете новость", "research", "low", "",
        ))
        assertEquals("off", ReasoningPolicy.choose("Привет", "agent", "off", ""))
        assertEquals("off", ReasoningPolicy.choose("Привет", "agent", "none", ""))
    }

    @Test fun offDisablesThinkingExplicitlyOnlyForCompatibleProviders() {
        assertEquals("none", ReasoningPolicy.requestEffort("opencode_go", "deepseek-v4.1-flash", "off"))
        assertEquals("none", ReasoningPolicy.requestEffort("opencode", "deepseek-v4.1-flash", "off"))
        assertEquals("none", ReasoningPolicy.requestEffort("custom", "deepseek-chat", "off"))
        assertNull(ReasoningPolicy.requestEffort("kilo", "kilo-auto/free", "off"))
        assertEquals("high", ReasoningPolicy.requestEffort("opencode_go", "deepseek-v4.1-flash", "high"))
        assertNull(ReasoningPolicy.requestEffort("opencode_go", "deepseek-v4.1-flash", ""))
    }
}
