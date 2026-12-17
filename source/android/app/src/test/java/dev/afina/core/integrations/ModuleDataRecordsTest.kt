package dev.afina.core.integrations

import dev.afina.core.model.UserAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleDataRecordsTest {
    private class LegacyData : ModuleData {
        override fun user(userId: String): UserAccount? = null
        override fun recentMessages(conversationId: String, userId: String, limit: Int): List<Pair<String, String>> =
            listOf("user" to "привет", "assistant" to "здравствуй").take(limit)
        override fun sessionForConversation(conversationId: String): String? = null
        override fun conversationForSession(sessionId: String?, userId: String, deviceId: String?): String? = null
        override fun setting(key: String): String? = null
        override fun putSetting(key: String, value: String) = Unit
        override fun random(bytes: Int): String = "r"
    }

    @Test fun defaultRecordsAreDeterministicChronologicalAndTimestampedZero() {
        val data = LegacyData()
        val a = data.recentMessageRecords("conv", "user", 10)
        val b = data.recentMessageRecords("conv", "user", 10)
        assertEquals(2, a.size)
        assertEquals(listOf("user", "assistant"), a.map { it.role })
        assertEquals(listOf("привет", "здравствуй"), a.map { it.text })
        assertEquals(a.map { it.id }, b.map { it.id })
        assertNotEquals(a[0].id, a[1].id)
        assertTrue(a.all { it.id.startsWith("legacy:") })
        assertTrue(a.all { it.createdAt == 0L })
        assertEquals(1, data.recentMessageRecords("conv", "user", 1).size)
    }
}
