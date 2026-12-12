package dev.afina.core.integrations

import dev.afina.core.model.UserAccount
import dev.afina.core.storage.CoreStore

/**
 * Narrow data access for signed modules. It deliberately hides the core
 * database: only chat history, identity, namespaced settings and ids are
 * exposed. A module cannot read another module's tables or the whole store.
 */
interface ModuleData {
    fun user(userId: String): UserAccount?
    fun recentMessages(conversationId: String, userId: String, limit: Int): List<Pair<String, String>>
    fun sessionForConversation(conversationId: String): String?
    fun conversationForSession(sessionId: String?, userId: String, deviceId: String?): String?
    fun setting(key: String): String?
    fun putSetting(key: String, value: String)
    fun random(bytes: Int): String
}

/** Core implementation; modules see only [ModuleData]. */
internal class CoreModuleData(private val store: CoreStore) : ModuleData {
    override fun user(userId: String): UserAccount? = store.getUser(userId)

    override fun recentMessages(
        conversationId: String,
        userId: String,
        limit: Int,
    ): List<Pair<String, String>> = store.recentMessages(conversationId, userId, limit)

    override fun sessionForConversation(conversationId: String): String? =
        store.sessionForConversation(conversationId)

    override fun conversationForSession(sessionId: String?, userId: String, deviceId: String?): String? =
        store.conversationForSession(sessionId, userId, deviceId)

    override fun setting(key: String): String? = store.getSetting(key)

    override fun putSetting(key: String, value: String) = store.setSetting(key, value)

    override fun random(bytes: Int): String = store.random(bytes)
}
