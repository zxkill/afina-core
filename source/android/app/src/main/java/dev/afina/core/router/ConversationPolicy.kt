package dev.afina.core.router

import dev.afina.core.model.RoutedIntent

/**
 * Routing policy, deliberately separate from the local classifier.
 *
 * The local classifier is an optimization. It may execute an unambiguous
 * command, but it must not force the user to choose between internal intent
 * identifiers. Free-form, ambiguous and continuation turns go to the LLM
 * agent (except in explicit offline mode).
 */
object ConversationPolicy {

    fun useCloud(routed: RoutedIntent, mode: String): Boolean = when {
        mode == "offline" -> false
        routed.intent == "clarify" || routed.intent == "llm.dialog" -> true
        // In intellectual mode ordinary smalltalk is a conversation, not a
        // command. Economy mode may reuse the local shortcut.
        routed.intent.startsWith("smalltalk.") -> mode == "normal"
        else -> false
    }

    fun offlineText(): String =
        "Сейчас включён офлайн-режим. Я могу выполнять простые команды: время, " +
            "дата, калькулятор, таймер, громкость и команды установленных модулей. " +
            "Для свободного диалога включите интеллектуальный режим и подключите языковую модель."
}
