package dev.afina.core.router

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationPolicyTest {
    private val router = IntentRouter()

    @Test fun freeFormConversationGoesToCloudInIntellectualMode() {
        val phrases = listOf(
            "Привет, расскажи, как дела?",
            "Чем ты можешь мне помочь?",
            "Давай поговорим.",
            "Расскажи что-нибудь интересное.",
            "Как устроены нейронные сети?",
            "А объясни это попроще.",
            "Посчитай результат и объясни, как ты его получил.",
            "Найди свежую информацию в интернете.",
            "Что мы обсуждали только что?",
        )
        for (phrase in phrases) {
            val routed = router.route(phrase)
            assertTrue("$phrase -> ${routed.intent} must use cloud", ConversationPolicy.useCloud(routed, "normal"))
        }
    }

    @Test fun unambiguousCommandsStayLocal() {
        assertFalse(ConversationPolicy.useCloud(router.route("Который сейчас час?"), "normal"))
        assertFalse(ConversationPolicy.useCloud(router.route("Сколько будет 15 процентов от 2700?"), "normal"))
    }

    @Test fun economyKeepsSmalltalkLocalButStillFallsBackForAmbiguity() {
        assertFalse(ConversationPolicy.useCloud(router.route("привет"), "economy"))
        val ambiguous = router.route("Привет, расскажи, как дела?")
        assertTrue(ConversationPolicy.useCloud(ambiguous, "economy"))
    }

    @Test fun offlineNeverCallsCloudAndHasHumanMessage() {
        val ambiguous = router.route("Привет, расскажи, как дела?")
        assertFalse(ConversationPolicy.useCloud(ambiguous, "offline"))
        assertFalse(ConversationPolicy.useCloud(router.route("Как устроены нейронные сети?"), "offline"))
        val text = ConversationPolicy.offlineText()
        assertFalse(text.contains("smalltalk"))
        assertFalse(text.contains("clarify"))
        assertFalse(text.contains("intent"))
    }

    @Test fun greetingIsConversationInIntellectualMode() {
        assertTrue(ConversationPolicy.useCloud(router.route("привет"), "normal"))
        assertFalse(ConversationPolicy.useCloud(router.route("привет"), "offline"))
    }
}
