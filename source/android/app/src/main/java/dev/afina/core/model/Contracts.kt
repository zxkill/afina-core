package dev.afina.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
enum class InputType { TEXT, AUDIO, EVENT }

@Serializable
enum class IdentityStatus { RECOGNIZED, UNCERTAIN, UNKNOWN, SUSPECTED_SPOOF }

/**
 * Authentication strength is deliberately separate from the user's role.
 * A device token proves which device is talking, not who is speaking.
 */
@Serializable
enum class AuthLevel { NONE, DEVICE, VOICE, USER, STRONG }

@Serializable
enum class Role { ADMIN, USER, GUEST, SYSTEM }

@Serializable
enum class Risk { LOW, MEDIUM, HIGH, CRITICAL }

@Serializable
enum class Operation { READ, WRITE, DELETE, EXECUTE, ADMIN }

@Serializable
data class AuthenticatedPrincipal(
    val deviceId: String,
    val userId: String?,
    val role: Role,
    val authLevel: AuthLevel,
    val tokenKind: String,
    val tokenExpiresAt: Long,
)

@Serializable
data class SpeakerIdentity(
    val status: IdentityStatus,
    val userId: String?,
    val bestScore: Float,
    val secondScore: Float,
    val margin: Float,
    val modelScores: Map<String, Map<String, Float>>,
    val durationS: Float,
    val rms: Float,
    val clipping: Float,
    val spoofScore: Float? = null,
    val modelsUsed: List<String> = emptyList(),
    val modelsRequired: List<String> = emptyList(),
)

@Serializable
data class CoreRequest(
    val requestId: String,
    val correlationId: String,
    val sessionId: String?,
    val deviceId: String,
    val principal: AuthenticatedPrincipal,
    val speakerIdentity: SpeakerIdentity?,
    val authenticationLevel: AuthLevel,
    val effectiveUserId: String?,
    val inputType: InputType,
    val content: String,
    val audioWav: ByteArray? = null,
    val timestamp: Long,
    val locale: String,
    val timezone: String,
    val origin: String,
    val capabilities: Set<String>,
    val executionDeadline: Long,
    /** Request came from the in-process dashboard, not a remote client. */
    val local: Boolean = false,
)

@Serializable
data class CoreError(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val details: Map<String, String> = emptyMap(),
)

@Serializable
enum class CoreStatus { OK, NEEDS_CONFIRMATION, DENIED, ERROR, CANCELLED }

@Serializable
data class RequestedAction(
    val type: String,
    val targetDeviceId: String? = null,
    val params: Map<String, String> = emptyMap(),
    val risk: Risk = Risk.LOW,
)

@Serializable
data class ExecutedAction(
    val type: String,
    val targetDeviceId: String? = null,
    val success: Boolean,
    val detail: String? = null,
)

@Serializable
data class CoreResult(
    val requestId: String,
    val status: CoreStatus,
    val text: String? = null,
    /** Long text for the screen; the voice reads [text]. */
    val displayText: String? = null,
    val audioWavBase64: String? = null,
    val data: JsonElement? = null,
    val requestedActions: List<RequestedAction> = emptyList(),
    val executedActions: List<ExecutedAction> = emptyList(),
    val requiresConfirmation: Boolean = false,
    val confirmationId: String? = null,
    /** Detailed text for the confirmation dialog (the voice reads [text]). */
    val confirmationPrompt: String? = null,
    val error: CoreError? = null,
    val metrics: Map<String, Double> = emptyMap(),
    val processingState: String = "done",
    val transcript: String? = null,
    val identityStatus: IdentityStatus? = null,
    val effectiveUserId: String? = null,
    val authLevel: AuthLevel? = null,
    val skillId: String? = null,
    val route: String? = null,
    val sessionId: String? = null,
)

@Serializable
data class SkillParameter(
    val name: String,
    val type: String,
    val required: Boolean,
    val description: String,
    val enumValues: List<String> = emptyList(),
)

@Serializable
data class SkillMetadata(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val examples: List<String>,
    val parameters: List<SkillParameter>,
    val resultSchema: String,
    val permissions: List<String>,
    val risk: Risk,
    val tools: List<String> = emptyList(),
    val timeoutMs: Long = 5000,
)

@Serializable
data class ToolMetadata(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val parameters: List<SkillParameter>,
    val permissions: List<String>,
    val risk: Risk,
    val timeoutMs: Long = 5000,
    val resultSchema: String = "text",
    val examples: List<String> = emptyList(),
    val sideEffects: Boolean = false,
    val jsonSchema: String = "",
) {
    val functionName: String get() = id.replace('.', '_')
}

/** Resource addressed by a permission check. Ownership is never inferred from the device. */
@Serializable
data class ResourceRef(
    val type: String,
    val ownerUserId: String? = null,
    val deviceId: String? = null,
    val risk: Risk = Risk.LOW,
    val targetUserId: String? = null,
)

data class SkillContext(
    val request: CoreRequest,
    val params: Map<String, String>,
    val store: dev.afina.core.storage.CoreStore,
    val tools: dev.afina.core.tools.ToolRegistry,
    val deviceActions: dev.afina.core.tools.DeviceActions,
    val permissions: dev.afina.core.security.PermissionManager,
    val clock: () -> Long = { System.currentTimeMillis() },
    val scheduler: dev.afina.core.scheduler.TaskScheduler? = null,
    val diagnostics: (() -> Map<String, Any?>)? = null,
    /** Only the specific pending action was explicitly approved. */
    val confirmed: Boolean = false,
    /** Sends a device tool call to the connected client (ТЗ §11.5). */
    val clientTool: (suspend (deviceId: String, tool: String, args: kotlinx.serialization.json.JsonObject, timeoutMs: Long) -> kotlinx.serialization.json.JsonObject?)? = null,
)

data class SkillOutcome(
    val text: String,
    /** Long text for the chat; [text] stays the short spoken phrase. */
    val displayText: String? = null,
    val data: JsonElement? = null,
    val requestedActions: List<RequestedAction> = emptyList(),
    val executedActions: List<ExecutedAction> = emptyList(),
    val needsConfirmation: Boolean = false,
    val confirmationPrompt: String? = null,
    val agentState: dev.afina.core.agent.AgentTaskState? = null,
    val storeConversation: Boolean = true,
    val modelText: String? = null,
)

interface Skill {
    val metadata: SkillMetadata
    suspend fun execute(context: SkillContext): SkillOutcome
}

data class RoutedIntent(
    val intent: String,
    val skillId: String? = null,
    val confidence: Float,
    val params: Map<String, String> = emptyMap(),
    val reason: String = "local_rule",
    val needsCloud: Boolean = false,
    val blocked: Boolean = false,
    val blockedReason: String? = null,
    val candidates: List<String> = emptyList(),
)

data class PermissionDecision(
    val allowed: Boolean,
    val requiresConfirmation: Boolean = false,
    val reason: String = "denied_by_default",
)

@Serializable
data class MemoryRecord(
    val id: String,
    val space: String,
    val ownerUserId: String?,
    val type: String,
    val content: String,
    val source: String,
    val confidence: Float,
    val createdAt: Long,
    val updatedAt: Long,
    val expiresAt: Long?,
    val status: String,
    val version: Int,
)

@Serializable
data class UserAccount(
    val userId: String,
    val displayName: String,
    val role: Role,
    val status: String = "active",
    val createdBy: String? = null,
)
@Serializable
data class DeviceAccount(val deviceId: String, val name: String, val role: Role, val ownerUserId: String?)
@Serializable
data class AuthSession(
    val sessionId: String,
    val deviceId: String,
    val userId: String?,
    val authLevel: AuthLevel,
    val identityStatus: IdentityStatus,
    val expiresAt: Long,
)
