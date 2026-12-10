package dev.afina.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class RegisterDeviceRequest(val name: String, val bootstrapCode: String)

@Serializable
data class RegisterDeviceResponse(val deviceId: String, val deviceToken: String, val expiresAt: Long)

@Serializable
data class LoginRequest(val userId: String, val pin: String)

@Serializable
data class LoginResponse(
    val sessionId: String,
    val userToken: String,
    val expiresAt: Long,
    val userId: String,
    val role: Role,
    val authLevel: AuthLevel,
)

@Serializable
data class StepUpRequest(val pin: String)

@Serializable
data class StepUpResponse(val token: String, val expiresAt: Long, val authLevel: AuthLevel)

@Serializable
data class RefreshResponse(val token: String)

@Serializable
data class QueryRequest(
    val text: String,
    val sessionId: String? = null,
    val requestId: String? = null,
    val wantAudio: Boolean = false,
    val timezone: String? = null,
    val locale: String? = null,
)

@Serializable
data class CancelRequest(val requestId: String)

@Serializable
data class ConfirmRequest(val confirmationId: String, val approve: Boolean)

@Serializable
data class MemoryAddRequest(
    val space: String,
    val type: String,
    val content: String,
    val confidence: Float = 1.0f,
    val expiresAt: Long? = null,
)

@Serializable
data class MemoryListResponse(val space: String, val records: List<MemoryRecord>)

@Serializable
data class MemoryItemsResponse(val space: String, val items: List<dev.afina.core.memory.MemoryItem>)

@Serializable
data class BackupPasswordRequest(val password: String)

@Serializable
data class BackupArchiveResponse(
    val dataBase64: String,
    val sha256: String,
    val counts: Map<String, Int>,
    val format: String = "F5CB-memory",
    val version: Int = 1,
)

@Serializable
data class BackupImportRequest(val password: String, val dataBase64: String)

@Serializable
data class ProfileResponse(val userId: String, val attributes: List<dev.afina.core.memory.ProfileAttribute>)

@Serializable
data class ProjectsResponse(val userId: String, val projects: List<dev.afina.core.memory.ProjectItem>)

@Serializable
data class MemorySearchResponse(val query: String, val results: List<dev.afina.core.memory.RetrievedMemory>)

@Serializable
data class MemoryExtractRequest(val conversationId: String? = null)

@Serializable
data class MemoryExtractResponse(val jobId: String? = null, val processed: Int = 0)

@Serializable
data class HistoryMessageDto(val role: String, val content: String, val createdAt: Long)

@Serializable
data class HistoryResponse(val conversationId: String, val messages: List<HistoryMessageDto>)

@Serializable
data class ContextPreviewRequest(val query: String, val purpose: String = "cloud")

@Serializable
data class MemoryStatsResponse(val personalRecords: Int, val familyRecords: Int, val jobs: Int, val embeddings: Int, val model: String)

@Serializable
data class MemoryPolicyRequest(
    val space: String = "personal",
    val category: String = "NORMAL",
    val contextAllowed: Boolean = true,
    val cloudAllowed: Boolean = true,
    val autoExtract: Boolean = true,
)

@Serializable
data class ConflictResolveRequest(val keep: String = "a")

@Serializable
data class EmbeddingModelRequest(val model: String = "rubert-tiny")

@Serializable
data class ShoppingResponse(val scope: String, val items: List<ShoppingItemDto>)

@Serializable
data class ShoppingItemDto(val id: String, val name: String, val quantity: String?, val done: Boolean)

@Serializable
data class ReminderDto(val taskId: String, val text: String, val dueAt: Long, val status: String)

@Serializable
data class AdminDeviceRequest(val name: String, val role: Role = Role.USER, val ownerUserId: String? = null)

@Serializable
data class AdminDeviceResponse(val deviceId: String, val deviceToken: String)

@Serializable
data class AdminUserRequest(val userId: String, val displayName: String, val role: Role, val pin: String)

@Serializable
data class RoleChangeRequest(val role: Role)

@Serializable
data class LlmTestRequest(val prompt: String = "Проверка связи", val profileId: String? = null, val stream: Boolean = false)

@Serializable
data class ProfileSelectRequest(val profileId: String? = null)

@Serializable
data class TaskProfileRequest(val task: String = "agent", val profileId: String? = null)

@Serializable
data class BackupResponse(val sha256: String, val size: Int, val dataBase64: String, val integrity: String)

@Serializable
data class RestoreResponse(val restored: Map<String, Int>)

@Serializable
data class ApiErrorBody(val error: CoreError)

@Serializable
data class HealthResponse(
    val status: String,
    val version: String,
    val uptimeS: Long,
    val speechReady: Boolean,
    val database: String,
    val tlsPort: Int,
    val httpLoopbackPort: Int,
    /** Compatibility contract for portable clients. */
    val apiVersion: String = "1",
    /** SHA-256 of this installation's TLS certificate; changes only with a new key. */
    val serverId: String = "",
)

/**
 * Capability handshake returned to every client after registration/login.
 * Clients use it to hide unsupported modes instead of failing at request time.
 */
@Serializable
data class ServerCapabilitiesResponse(
    val apiVersion: String = "1",
    val serverVersion: String,
    val serverId: String = "",
    val role: String,
    val authLevel: String,
    val userId: String? = null,
    val deviceId: String,
    val input: Map<String, Boolean> = emptyMap(),
    val features: List<String> = emptyList(),
    val limits: Map<String, Long> = emptyMap(),
    val tools: List<String> = emptyList(),
)

@Serializable
data class StatusResponse(
    val version: String,
    val apiVersion: String = "1",
    val serverId: String = "",
    val uptimeS: Long,
    val deviceId: String,
    val userId: String? = null,
    val role: Role,
    val authLevel: AuthLevel,
    val speech: Map<String, String> = emptyMap(),
    val database: Map<String, String> = emptyMap(),
    val queueDepth: Int = 0,
    val backgroundStopped: Boolean = false,
    val metrics: Map<String, String> = emptyMap(),
)

@Serializable
data class EnrollResponse(val userId: String, val counts: Map<String, Int>)

@Serializable
data class IdentityResponse(val identity: SpeakerIdentity)

@Serializable
data class TtsTestRequest(
    val text: String,
    val voice: String = "",
    val engine: String? = null,
    val speed: Float? = null,
    val sampleRate: Int? = null,
)

@Serializable
data class RoutingEvalResponse(
    val split: String,
    val total: Int,
    val intentCorrect: Int,
    val paramCorrect: Int,
    val falseActionRate: Double,
    val correctRefusalRate: Double,
    val cloudRate: Double,
    val details: List<Map<String, String>> = emptyList(),
)

// ---------------------------------------------------------------- integrations

@Serializable
data class IntegrationDto(
    val id: String,
    val name: String,
    val version: String,
    val author: String = "",
    val description: String = "",
    val category: String = "other",
    val type: String = "builtin",
    val permissions: List<String> = emptyList(),
    val enabled: Boolean = true,
    val status: String = "connected",
    val lastError: String? = null,
    val official: Boolean = true,
    val installed: Boolean = true,
    val tools: List<String> = emptyList(),
    val settingsSchema: JsonElement? = null,
    val settings: JsonElement? = null,
    val secretFields: List<String> = emptyList(),
    val oauthSupported: Boolean = false,
    val authorized: Boolean = false,
    val canRemove: Boolean = false,
)

@Serializable
data class IntegrationsResponse(val modules: List<IntegrationDto>)

@Serializable
data class IntegrationPatchRequest(
    val enabled: Boolean? = null,
    val settings: JsonElement? = null,
)

@Serializable
data class IntegrationHealthDto(
    val id: String,
    val ok: Boolean,
    val status: String,
    val detail: String = "",
)

@Serializable
data class CatalogModuleDto(
    val id: String,
    val name: String,
    val version: String,
    val author: String = "",
    val description: String = "",
    val category: String = "other",
    val permissions: List<String> = emptyList(),
    val official: Boolean = false,
    val installed: Boolean = false,
    val manifestUrl: String? = null,
    val packageUrl: String? = null,
    val sha256: String? = null,
    val signature: String? = null,
    val minServerVersion: String? = null,
    val repositoryUrl: String? = null,
    val installedVersion: String? = null,
    val updateAvailable: Boolean = false,
)

@Serializable
data class RegistryRequest(val url: String)

@Serializable
data class InstallFromUrlRequest(
    val manifestUrl: String,
    val packageUrl: String? = null,
    val sha256: String? = null,
    val signature: String? = null,
    val official: Boolean = false,
)

@Serializable
data class InstallPackageRequest(
    val packageBase64: String,
    val signature: String? = null,
    val official: Boolean = false,
)

@Serializable
data class InstallResponse(
    val installed: Boolean,
    val message: String,
    val moduleId: String? = null,
    val signatureOk: Boolean = false,
)

@Serializable
data class CatalogResponse(
    val schema: Int = 1,
    val name: String = "Jarvis Integrations",
    val updatedAt: String = "",
    val modules: List<CatalogModuleDto> = emptyList(),
    val message: String? = null,
)

@Serializable
data class ToolInfoDto(
    val id: String,
    val moduleId: String,
    val name: String,
    val description: String = "",
    val permissions: List<String> = emptyList(),
    val confirmation: String = "never",
    val risk: String = "low",
    val enabled: Boolean = true,
    val args: JsonElement? = null,
)

@Serializable
data class ToolsResponse(val tools: List<ToolInfoDto>)

@Serializable
data class ClientCapabilitiesRequest(
    val appVersion: String = "",
    val appVersionCode: Int = 0,
    val android: Int = 0,
    val permissions: Map<String, Boolean> = emptyMap(),
    val deviceTools: List<String> = emptyList(),
    val screen: Map<String, Int> = emptyMap(),
)

@Serializable
data class ClientCapabilitiesResponse(
    val updated: Boolean,
    val deviceId: String,
    val serverVersion: String,
)

@Serializable
data class ClientToolResultRequest(
    val callId: String,
    val ok: Boolean,
    val result: JsonElement? = null,
    val error: String? = null,
)

@Serializable
data class ClientToolResultResponse(val accepted: Boolean, val duplicate: Boolean = false)

@Serializable
data class ClientTaskDto(
    val taskId: String,
    val type: String = "reminder",
    val payload: JsonElement? = null,
    val triggerAt: Long = 0,
    val status: String = "pending",
    val createdAt: Long = 0,
    val firedAt: Long? = null,
)

@Serializable
data class ClientTasksRequest(val tasks: List<ClientTaskDto> = emptyList())

@Serializable
data class ClientTasksResponse(val tasks: List<ClientTaskDto> = emptyList())

@Serializable
data class ClientTasksSyncResponse(val accepted: Int = 0, val deviceId: String = "")

@Serializable
data class ToolExecuteRequest(
    val toolId: String,
    val args: JsonElement? = null,
    val confirmed: Boolean = false,
)

@Serializable
data class ToolExecuteResponse(
    val ok: Boolean,
    val text: String = "",
    val data: JsonElement? = null,
    val errorCode: String? = null,
    val needsConfirmation: Boolean = false,
    val confirmationPrompt: String? = null,
)

@Serializable
data class UserStatusRequest(val status: String)

// -------------------------------------------------------------- admin/server

@Serializable
data class ServerUserDto(
    val userId: String,
    val displayName: String,
    val role: String,
    val status: String = "active",
    val createdBy: String? = null,
)

@Serializable
data class ServerDeviceDto(
    val deviceId: String,
    val name: String,
    val role: String,
    val ownerUserId: String? = null,
    val appVersion: String? = null,
    val lastSeen: Long? = null,
    val capabilities: String? = null,
)

@Serializable
data class ServerModuleDto(
    val id: String,
    val name: String,
    val version: String,
    val type: String,
    val official: Boolean = false,
)

@Serializable
data class ServerSummaryResponse(
    val version: String,
    val apiVersion: String = "1",
    val serverId: String = "",
    val uptimeS: Long,
    val health: String = "ok",
    val schemaVersion: Int = 0,
    val processRamMb: Int = 0,
    val ramUsedMb: Int = 0,
    val ramTotalMb: Int = 0,
    val batteryLevel: Int = -1,
    val batteryTempC: Double = -1.0,
    val thermal: String = "UNKNOWN",
    val queueDepth: Int = 0,
    val devicesConnected: Int = 0,
    val toolCallsToday: Int = 0,
    val speech: Map<String, String> = emptyMap(),
    val llm: Map<String, String> = emptyMap(),
    val users: List<ServerUserDto> = emptyList(),
    val devices: List<ServerDeviceDto> = emptyList(),
    val modules: List<ServerModuleDto> = emptyList(),
)

@Serializable
data class ServerLogsResponse(val lines: List<String>)

/**
 * One actionable problem on the server. The panel renders these directly and
 * third-party clients can use the same list without re-implementing health
 * rules. [action] is a panel page key (speech, llm, wake, integrations, ...).
 */
@Serializable
data class ServerIssueDto(
    val id: String,
    val area: String,
    val severity: String = "warning",
    val title: String,
    val detail: String = "",
    val action: String = "",
)

/** Last recorded failure with enough context to open the relevant setting. */
@Serializable
data class ServerFailureDto(
    val at: String = "",
    val event: String = "",
    val message: String = "",
    val requestId: String? = null,
    val action: String = "diagnostics",
)

/** A paired client as seen by the overview screen. */
@Serializable
data class ServerConnectionDto(
    val deviceId: String,
    val name: String,
    val role: String,
    val ownerUserId: String? = null,
    val appVersion: String? = null,
    val lastSeen: Long? = null,
    val online: Boolean = false,
    val tools: Int = 0,
)

/**
 * Stable state for the control panel and future third-party clients:
 * [health] is ok / attention / error, [issues] explains every non-ok state,
 * and [lastFailure] points at the most recent logged error.
 */
@Serializable
data class ServerOverviewResponse(
    val version: String,
    val apiVersion: String = "1",
    val health: String = "ok",
    val stateLabel: String = "",
    val uptimeS: Long = 0,
    val schemaVersion: Int = 0,
    val address: String = "",
    val tlsFingerprint: String = "",
    val processRamMb: Int = 0,
    val ramUsedMb: Int = 0,
    val ramTotalMb: Int = 0,
    val batteryLevel: Int = -1,
    val batteryTempC: Double = -1.0,
    val thermal: String = "UNKNOWN",
    val queueDepth: Int = 0,
    val backgroundStopped: Boolean = false,
    val devicesConnected: Int = 0,
    val connections: List<ServerConnectionDto> = emptyList(),
    val speech: Map<String, String> = emptyMap(),
    val llm: Map<String, String> = emptyMap(),
    val wake: Map<String, String> = emptyMap(),
    val issues: List<ServerIssueDto> = emptyList(),
    val lastFailure: ServerFailureDto? = null,
)
