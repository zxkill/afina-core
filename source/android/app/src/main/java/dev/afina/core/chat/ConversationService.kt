package dev.afina.core.chat

import dev.afina.core.model.AuthLevel
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.Role
import dev.afina.core.storage.CoreStore

/**
 * Owner-scoped chat persistence. This is core infrastructure, not a domain
 * feature: it stores the dialogue that any module or the LLM may use.
 */
class ConversationService(private val store: CoreStore) {

    fun conversationId(request: CoreRequest): String? {
        val userId = request.effectiveUserId ?: return null
        if (request.principal.role == Role.GUEST) return null
        if (request.principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return null
        return store.conversationForSession(request.sessionId, userId, request.deviceId)
    }

    fun saveTurn(request: CoreRequest, userText: String, assistantText: String): String? {
        val userId = request.effectiveUserId ?: return null
        if (request.principal.role == Role.GUEST) return null
        if (request.principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return null
        val conv = conversationId(request) ?: return null
        if (userText.isNotBlank()) store.appendMessage(conv, userId, "user", userText.take(4000))
        if (assistantText.isNotBlank()) store.appendMessage(conv, userId, "assistant", assistantText.take(8000))
        return conv
    }
}
