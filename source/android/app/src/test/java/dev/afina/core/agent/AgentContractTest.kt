package dev.afina.core.agent

import dev.afina.core.chat.TurnReferences
import dev.afina.core.integrations.ModuleManifests
import dev.afina.core.llm.LlmMessage
import dev.afina.core.llm.LlmToolCall
import dev.afina.core.llm.trimAgentMessages
import dev.afina.core.model.ServerStage
import dev.afina.core.model.ServerState
import dev.afina.core.router.ConversationPolicy
import dev.afina.core.router.IntentRouter
import dev.afina.core.router.ModuleTrigger
import dev.afina.core.wake.voiceDecision
import org.junit.Assert.*
import org.junit.Test

class AgentContractTest {
    @Test fun exactTriggersLeaveQualifiersAndFollowUpsToAgent() {
        val module = ModuleManifests.parse("""
            {"id":"demo","name":"Demo","version":"1.0.0",
             "tools":[{"name":"demo.list"}],"intents":{"list":"demo.list"},
             "triggers":[{"intent":"list","phrases":["письма","последние письма"],"match":"exact"}]}
        """)
        val trigger = module.triggers.single()
        assertEquals("exact", trigger.match)
        val router = IntentRouter()
        router.updateTriggers(listOf(ModuleTrigger(module.id, trigger.intent, trigger.phrases, exact = true)))
        assertEquals("list", router.route("Пожалуйста последние письма!").intent)
        assertTrue(ConversationPolicy.useCloud(router.route("письма") { false }, "normal"))
        for (text in listOf("покажи письма от курьера", "удали письма за вчера", "удали первое",
            "не удаляй письма", "проверь почту и найди договор", "разбери входящие")) {
            assertTrue(text, ConversationPolicy.useCloud(router.route(text), "normal"))
            assertFalse(ConversationPolicy.useCloud(router.route(text), "offline"))
        }
        assertEquals("flashlight.set", router.route("включи фонарик").intent)
        assertEquals("blocked", router.route("удали все данные").intent)
    }

    @Test fun followUpUsesOnlyVisibleTurnInSameConversation() {
        var now = 0L
        val refs = TurnReferences { now }
        val history = listOf("assistant" to "Список на экране")
        refs.remember("A", history.single().second, "1. [id=aa] Новый заказ\n2. [id=bb] Второй заказ")
        val data = refs.withReferences("A", history).last().second
        assertTrue("1. [id=aa]" in data)
        assertTrue("2. [id=bb]" in data)
        assertEquals(history, refs.withReferences("B", history))
        val changed = listOf("assistant" to "Другой ответ")
        assertEquals(changed, refs.withReferences("A", changed))
        now += 600_000
        assertEquals(history, refs.withReferences("A", history))
    }

    @Test fun previewReplacesPreviousListUntilConsumed() {
        val refs = TurnReferences()
        val history = listOf("assistant" to "previous")
        refs.remember("A", "previous", "[id=old]")
        refs.remember("A", null, "[id=new]", "pending")
        refs.clearPreview("other")
        val data = refs.withReferences("A", history).last().second
        assertTrue("[id=new]" in data)
        assertFalse("[id=old]" in data)
        refs.clearPreview("pending")
        assertEquals(history, refs.withReferences("A", history))
    }

    @Test fun confirmationDoesNotDependOnTransientVoiceStage() {
        val state = ServerState(stage = ServerStage.LISTENING, confirmationId = "pending")
        assertEquals(true, state.voiceDecision("Удаляй!"))
        assertEquals(false, state.voiceDecision("Не удаляй."))
        assertNull(state.voiceDecision("удали только первое"))
        assertNull(state.copy(locked = true).voiceDecision("да"))
        assertNull(state.copy(confirmationId = "").voiceDecision("да"))
    }

    @Test fun pausedBatchAccountsForEveryCallExactlyOnce() {
        val calls = listOf("read", "change", "later").map { LlmToolCall(it, it, "{}") }
        val replies = batchReplies(calls, mapOf("read" to "value", "change" to "confirmation_required",
            "later" to "not_executed"), calls[1])
        assertEquals(listOf(calls[0] to "value", calls[2] to "not_executed"), replies)
        val resumed = replies + (calls[1] to "approved")
        assertEquals(calls.map { it.id }.sorted(), resumed.map { it.first.id }.sorted())
    }

    @Test fun verboseActionSummaryFallsBackToShortModuleSpeech() {
        val speech = "Готово, я удалила 3 письма."
        assertEquals(speech, preferShortActionReply(
            "Готово! Я удалила три письма:\n1. Новый заказ\n2. Второй заказ\n3. Третий заказ",
            speech,
        ))
        assertEquals(speech, preferShortActionReply(
            "Я удалила следующие письма: Новый заказ, Второй заказ, Третий заказ, и всё готово",
            speech,
        ))
        assertEquals("Готово, я удалила три письма.", preferShortActionReply(
            "Готово, я удалила три письма.", speech,
        ))
        assertEquals("Без списка.", preferShortActionReply("Без списка.", null))
    }

    @Test fun contextLimitKeepsInstructionsRequestAndToolPairs() {
        val calls = listOf(LlmToolCall("a", "lookup", "{}"), LlmToolCall("b", "lookup", "{}"))
        val messages = listOf(LlmMessage("system", "instructions"), LlmMessage("assistant", "x".repeat(300)),
            LlmMessage("user", "current"), LlmMessage("assistant", "", toolCalls = calls),
            LlmMessage("tool", "a".repeat(300), toolCallId = "a"),
            LlmMessage("tool", "b".repeat(300), toolCallId = "b"))
        val trimmed = trimAgentMessages(messages, 100)
        assertEquals(messages.first(), trimmed.first())
        assertTrue(messages[2] in trimmed)
        assertEquals(calls, trimmed.flatMap { it.toolCalls })
        assertEquals(listOf("a", "b"), trimmed.mapNotNull { it.toolCallId })
        assertTrue(trimmed.filter { it.role == "tool" }.all { it.content.isNotBlank() })
        assertTrue(trimmed.sumOf { it.content.length } <= 100)
    }
}
