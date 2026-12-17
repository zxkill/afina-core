package dev.afina.core.integrations

import dev.afina.core.model.UserAccount
import dev.afina.core.storage.CoreStore

/**
 * Narrow data access for signed modules. It deliberately hides the core
 * database: only chat history, identity, namespaced settings and ids are
 * exposed. A module cannot read another module's tables or the whole store.
 */
/**
 * Stable timestamped message view for chronological memory. The default keeps
 * old ModuleData implementations source-compatible with deterministic ids and
 * zero timestamps; CoreModuleData supplies real message ids and dates.
 */
data class ModuleMessageRecord(
    val id: String,
    val role: String,
    val text: String,
    val createdAt: Long,
)

interface ModuleData {
    fun user(userId: String): UserAccount?
    fun recentMessages(conversationId: String, userId: String, limit: Int): List<Pair<String, String>>
    fun sessionForConversation(conversationId: String): String?
    fun conversationForSession(sessionId: String?, userId: String, deviceId: String?): String?
    fun setting(key: String): String?
    fun putSetting(key: String, value: String)
    fun random(bytes: Int): String

    /**
     * Chronological history with stable message ids and creation times.
     * Additive SDK v1 method with a safe fallback for older core builds.
     */
    fun recentMessageRecords(conversationId: String, userId: String, limit: Int): List<ModuleMessageRecord> =
        recentMessages(conversationId, userId, limit).mapIndexed { index, (role, text) ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$conversationId|$index|$role|$text".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(24)
            ModuleMessageRecord("legacy:$digest", role, text, 0L)
        }
}

/** Core implementation; modules see only [ModuleData]. */
internal class CoreModuleData(private val store: CoreStore) : ModuleData {
    override fun user(userId: String): UserAccount? = store.getUser(userId)

    override fun recentMessages(
        conversationId: String,
        userId: String,
        limit: Int,
    ): List<Pair<String, String>> = store.recentMessages(conversationId, userId, limit)

    override fun recentMessageRecords(
        conversationId: String,
        userId: String,
        limit: Int,
    ): List<ModuleMessageRecord> = store.recentMessageRecords(conversationId, userId, limit)

    override fun sessionForConversation(conversationId: String): String? =
        store.sessionForConversation(conversationId)

    override fun conversationForSession(sessionId: String?, userId: String, deviceId: String?): String? =
        store.conversationForSession(sessionId, userId, deviceId)

    override fun setting(key: String): String? = store.getSetting(key)

    override fun putSetting(key: String, value: String) = store.setSetting(key, value)

    override fun random(bytes: Int): String = store.random(bytes)
}
