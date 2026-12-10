package dev.afina.core.memory

import kotlinx.serialization.Serializable

@Serializable
enum class MemoryStatus { CANDIDATE, ACTIVE, DISPUTED, SUPERSEDED, EXPIRED, REJECTED, DELETED }

@Serializable
enum class MemoryOrigin { USER_STATED, TOOL_VERIFIED, EXTERNAL_RESEARCH, ASSISTANT_INFERENCE, ASSUMPTION, TEMPORARY_INTENT }

@Serializable
enum class MemorySensitivity { NORMAL, HEALTH, FINANCIAL, BIOMETRIC, ADDRESS, DOCUMENT, THIRD_PARTY, MINOR, SECRET }

@Serializable
data class MemoryItem(
    val id: String,
    val space: String,
    val ownerUserId: String? = null,
    val type: String,
    val recordKey: String,
    val content: String,
    val sourceId: String? = null,
    val confidence: Float,
    val salience: Float,
    val sensitivity: MemorySensitivity,
    val origin: MemoryOrigin,
    val status: MemoryStatus,
    val version: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val validFrom: Long? = null,
    val validTo: Long? = null,
    val lastVerified: Long? = null,
    val contextAllowed: Boolean,
    val cloudAllowed: Boolean,
)

@Serializable
data class MemoryCandidate(
    val id: String,
    val space: String,
    val ownerUserId: String? = null,
    val type: String,
    val recordKey: String,
    val content: String,
    val structured: String?,
    val confidence: Float,
    val salience: Float,
    val sensitivity: MemorySensitivity,
    val origin: MemoryOrigin,
    val sourceId: String?,
    val createdAt: Long,
)

@Serializable
data class RetrievedMemory(
    val item: MemoryItem,
    val score: Double,
    val reason: String,
)

@Serializable
data class ContextItem(
    val id: String,
    val text: String,
    val source: String,
    val timestamp: Long?,
    val confidence: Float,
    val reason: String,
)

@Serializable
data class ContextBundle(
    val text: String,
    val items: List<ContextItem>,
    val excluded: List<String> = emptyList(),
    val maxChars: Int = 0,
)

@Serializable
data class ProfileAttribute(
    val id: String,
    val userId: String,
    val key: String,
    val value: String,
    val valueType: String,
    val confidence: Float,
    val sourceRecordId: String? = null,
    val status: String,
    val version: Int,
)

@Serializable
data class ProjectItem(
    val id: String,
    val userId: String,
    val name: String,
    val description: String,
    val goal: String,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class ExtractionRequest(
    val userId: String,
    val space: String,
    val conversationId: String,
    val messages: List<Pair<String, String>>,
    val now: Long = System.currentTimeMillis(),
)

@Serializable
data class ExtractionResult(
    val candidates: List<MemoryCandidate>,
    val provider: String = "local",
    val rejected: List<String> = emptyList(),
)
