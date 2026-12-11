package dev.afina.core.memory

import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.MemoryRecord
import dev.afina.core.model.Role
import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * CORE-002 memory service. A turn is persisted only for a PIN-authenticated
 * text session; voice recognition alone is never enough to poison personal
 * history. Conversation and message reads always check the owner.
 */
class MemoryService(
    private val store: CoreStore,
    private val viewFor: (String) -> MemoryView,
) {

    fun conversationId(request: CoreRequest): String? {
        val userId = request.effectiveUserId ?: return null
        if (request.principal.role == Role.GUEST) return null
        if (request.principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return null
        // A logged-in USER session may contain both typed and spoken turns.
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

    fun shoppingContext(userId: String, includeFamily: Boolean): Map<String, List<String>> {
        val personal = store.listShopping("personal", userId).map { it.name }
        val family = if (includeFamily) store.listShopping("family", null).map { it.name } else emptyList()
        return mapOf("personal" to personal, "family" to family)
    }

    /**
     * CORE-002 deliberately has no second LLM-context path: cloud prompts are
     * built only by ContextBuilder (identity, ownership, sensitivity and
     * cloud-transfer policy applied). The old CORE-001 helpers were removed.
     */

    fun export(userId: String): JsonObject {
        val personal = viewFor(userId).items("personal", userId, MemoryStatus.values().toSet(), 500)
        val shopping = store.listShopping("personal", userId, includeDone = true)
        val reminders = store.listTasks(userId, "reminder", activeOnly = false)
        return buildJsonObject {
            put("userId", userId)
            put("exportedAt", System.currentTimeMillis())
            put("personalMemory", buildJsonArray {
                for (m in personal) add(buildJsonObject {
                    put("id", m.id); put("type", m.type); put("content", m.content)
                    put("source", m.sourceId); put("confidence", m.confidence)
                    put("createdAt", m.createdAt); put("expiresAt", m.validTo)
                })
            })
            put("personalShopping", buildJsonArray {
                for (i in shopping) add(buildJsonObject {
                    put("name", i.name); put("quantity", i.quantity); put("done", i.done)
                })
            })
            put("reminders", buildJsonArray {
                for (r in reminders) add(buildJsonObject {
                    put("id", r.taskId); put("payload", r.payload)
                    put("scheduledAt", r.scheduledAt); put("status", r.status)
                })
            })
            put("conversations", buildJsonArray {
                for (m in store.exportMessages(userId)) add(buildJsonObject {
                    put("conversationId", m["conversationId"].toString())
                    put("role", m["role"].toString())
                    put("content", m["content"].toString())
                    put("createdAt", (m["createdAt"] as? Long) ?: 0L)
                })
            })
        }
    }
}
