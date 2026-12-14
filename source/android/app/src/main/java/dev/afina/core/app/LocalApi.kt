package dev.afina.core.app

import dev.afina.core.model.*
import dev.afina.core.memory.MemoryItem
import dev.afina.core.observability.RequestTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.UUID

class ApiCallException(val status: Int, val code: String, message: String) : RuntimeException(message)

/**
 * In-process Android client. It uses the loopback HTTP listener, which is
 * deliberately bound only to 127.0.0.1. External clients must use the pinned
 * TLS listener on 8443.
 */
class LocalApi(private val runtime: AssistantRuntime) {
    private val base = "http://127.0.0.1:8091"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    suspend fun login(userId: String, pin: String): LoginResponse = withContext(Dispatchers.IO) {
        val token = runtime.localDeviceToken() ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        postJson("/v1/auth/login", LoginRequest(userId, pin), token)
    }

    suspend fun stepUp(pin: String): StepUpResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        postJson("/v1/auth/stepup", StepUpRequest(pin), token)
    }

    suspend fun query(text: String, wantAudio: Boolean, sessionId: String?): CoreResult = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        postJson("/v1/query", QueryRequest(text, sessionId, null, wantAudio,
            runtime.zone().id, "ru-RU"), token, replay = true)
    }

    /**
     * NDJSON streaming query. Events are emitted in order and carry the same
     * requestId; the final response_completed event includes the full result.
     */
    suspend fun queryStream(
        text: String,
        wantAudio: Boolean,
        sessionId: String?,
        onEvent: suspend (JsonObject) -> Unit,
    ) = withContext(Dispatchers.IO) {
        try {
            queryStreamOnce(text, wantAudio, sessionId, onEvent)
        } catch (e: ApiCallException) {
            if ((e.code == "session_mismatch" || e.status == 403 || e.status == 406) && sessionId != null) {
                runtime.tokens.remove("session_id")
                queryStreamOnce(text, wantAudio, null, onEvent)
            } else throw e
        }
    }

    private suspend fun queryStreamOnce(
        text: String,
        wantAudio: Boolean,
        sessionId: String?,
        onEvent: suspend (JsonObject) -> Unit,
    ) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        val conn = open("POST", "/v1/query/stream", token, true)
        conn.setRequestProperty("Content-Type", "application/json")
        // Allow a JSON error body from StatusPages if this stream is rejected.
        conn.setRequestProperty("Accept", "application/x-ndjson, application/json;q=0.9, */*;q=0.1")
        conn.doOutput = true
        val payload = QueryRequest(text, sessionId, null, wantAudio, runtime.zone().id, "ru-RU")
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        job?.invokeOnCompletion { try { conn.disconnect() } catch (_: Throwable) {} }
        try {
            conn.outputStream.use { it.write(json.encodeToString(payload).toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) throwHttp(conn, code)
            conn.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val obj = try { json.parseToJsonElement(line).jsonObject } catch (_: Throwable) { continue }
                    onEvent(obj)
                }
            }
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    suspend fun voice(wav: ByteArray, sessionId: String?): CoreResult = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        val q = if (sessionId != null) "?sessionId=$sessionId" else ""
        postBytes("/v1/voice$q", wav, token, replay = true, contentType = "audio/wav")
    }

    /** Dictation-only transcription; speaker models and TTS are not required. */
    suspend fun transcribe(wav: ByteArray, identify: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        postBytes(
            "/v1/voice/transcribe?identify=$identify",
            wav, token, replay = true, contentType = "audio/wav",
        )
    }

    suspend fun confirm(id: String, approve: Boolean): CoreResult = withContext(Dispatchers.IO) {
        // The dashboard may be unlocked by biometrics without a PIN login, so
        // there is no user token. The open access lock is the owner's consent;
        // call the orchestrator in-process with the local owner principal.
        val owner = runtime.currentUser() ?: runtime.adminUser()
            ?: throw ApiCallException(0, "login_required", "Сначала разблокируйте Афину.")
        val deviceId = runtime.localDeviceId()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано.")
        val principal = AuthenticatedPrincipal(
            deviceId = deviceId,
            userId = owner.userId,
            role = owner.role,
            authLevel = AuthLevel.USER,
            tokenKind = "local",
            tokenExpiresAt = Long.MAX_VALUE,
        )
        runtime.orchestrator.confirm(id, principal, approve)
    }

    suspend fun status(): StatusResponse = withContext(Dispatchers.IO) {
        val token = runtime.localDeviceToken() ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        getJson("/v1/status", token)
    }

    suspend fun me(): StatusResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
        ?: throw ApiCallException(0, "login_required", "Требуется вход в аккаунт")
        getJson("/v1/status", token)
    }

    suspend fun validateUserSession(): Boolean = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: return@withContext false
        try {
            getJson<StatusResponse>("/v1/status", token).userId != null
        } catch (_: Throwable) { false }
    }

    suspend fun diagnostics(): JsonObject = withContext(Dispatchers.IO) {
        val token = adminToken()
        getJson("/v1/admin/diagnostics", token)
    }

    suspend fun networkDiagnostics(deep: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        val token = adminToken()
        getJson("/v1/admin/network/diagnostics?deep=$deep", token)
    }

    suspend fun reasoningProbe(): JsonArray = withContext(Dispatchers.IO) {
        val token = adminToken()
        postJson("/v1/admin/llm/reasoning-probe", buildJsonObject { }, token, replay = true)
    }

    suspend fun traces(limit: Int = 30): List<JsonObject> = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "login_required", "Требуется вход в аккаунт")
        val arr = getJson<JsonArray>("/v1/traces?limit=${limit.coerceIn(1, 100)}", token)
        arr.mapNotNull { it as? JsonObject }
    }

    /** All users' traces, for the owner-only command journal. */
    suspend fun adminTraces(limit: Int = 100): List<RequestTrace> = withContext(Dispatchers.IO) {
        getJson("/v1/admin/traces?limit=${limit.coerceIn(1, 200)}", adminToken())
    }

    suspend fun serverOverview(): ServerOverviewResponse = withContext(Dispatchers.IO) {
        getJson("/v1/server/overview", adminToken())
    }

    suspend fun serverLogs(limit: Int = 100, filter: String = ""): ServerLogsResponse = withContext(Dispatchers.IO) {
        val q = java.net.URLEncoder.encode(filter, "UTF-8")
        getJson("/v1/server/logs?limit=${limit.coerceIn(1, 200)}&q=$q", adminToken())
    }

    suspend fun adminErrors(): JsonObject = withContext(Dispatchers.IO) {
        getJson("/v1/admin/errors", adminToken())
    }

    suspend fun integrations(): List<IntegrationDto> = withContext(Dispatchers.IO) {
        getJson<IntegrationsResponse>("/v1/integrations", userToken()).modules
    }

    suspend fun integrationHealth(id: String): IntegrationHealthDto = withContext(Dispatchers.IO) {
        postJson("/v1/integrations/$id/health", emptyMap<String, String>(), userToken(), replay = true)
    }

    suspend fun moduleCatalog(): CatalogResponse = withContext(Dispatchers.IO) {
        getJson("/v1/integrations/catalog", userToken())
    }

    suspend fun installCatalogModule(id: String): InstallResponse = withContext(Dispatchers.IO) {
        postJson("/v1/integrations/catalog/$id/install", emptyMap<String, String>(), userToken(), replay = true)
    }

    suspend fun setIntegrationEnabled(id: String, enabled: Boolean): IntegrationDto = withContext(Dispatchers.IO) {
        patchJson("/v1/integrations/$id", IntegrationPatchRequest(enabled = enabled), userToken(), replay = true)
    }

    suspend fun updateIntegrationSettings(id: String, settings: JsonObject): IntegrationDto = withContext(Dispatchers.IO) {
        patchJson("/v1/integrations/$id", IntegrationPatchRequest(settings = settings), userToken(), replay = true)
    }

    suspend fun integrationOAuthStart(id: String): JsonObject = withContext(Dispatchers.IO) {
        getJson("/v1/integrations/$id/oauth/start", userToken())
    }

    suspend fun deleteIntegration(id: String): JsonObject = withContext(Dispatchers.IO) {
        val conn = open("DELETE", "/v1/integrations/$id", userToken(), true)
        finish(conn)
    }

    suspend fun llmConfig(): JsonObject = withContext(Dispatchers.IO) { getJson("/v1/admin/llm/config", adminToken()) }

    suspend fun llmTemplates(): JsonArray = withContext(Dispatchers.IO) { getJson("/v1/admin/llm/templates", adminToken()) }

    suspend fun createLlmProfile(profile: dev.afina.core.llm.LlmProviderConfig): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/profiles", profile, adminToken(), replay = true)
    }

    suspend fun updateLlmProfile(id: String, profile: dev.afina.core.llm.LlmProviderConfig): JsonObject = withContext(Dispatchers.IO) {
        putJson("/v1/admin/llm/profiles/$id", profile, adminToken(), replay = true)
    }

    suspend fun duplicateLlmProfile(id: String): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/profiles/$id/duplicate", emptyMap<String, String>(), adminToken(), replay = true)
    }

    suspend fun deleteLlmProfile(id: String): JsonObject = withContext(Dispatchers.IO) {
        val conn = open("DELETE", "/v1/admin/llm/profiles/$id", adminToken(), true)
        finish(conn)
    }

    suspend fun selectLlmProfile(id: String): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/select", ProfileSelectRequest(id), adminToken(), replay = true)
    }

    suspend fun selectLlmFallback(id: String?): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/fallback", ProfileSelectRequest(id), adminToken(), replay = true)
    }

    suspend fun assignLlmTask(task: String, id: String?): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/tasks/$task", TaskProfileRequest(task, id), adminToken(), replay = true)
    }

    suspend fun testLlmProfile(id: String, prompt: String = "Ответь одним словом: работает"): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/llm/profiles/$id/test", LlmTestRequest(prompt), adminToken(), replay = true)
    }

    suspend fun llmModels(id: String): List<String> = withContext(Dispatchers.IO) {
        val obj = getJson<JsonObject>("/v1/admin/llm/profiles/$id/models", adminToken())
        obj["models"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    }

    suspend fun llmUsage(id: String): JsonObject = withContext(Dispatchers.IO) {
        getJson("/v1/admin/llm/profiles/$id/usage", adminToken())
    }

    suspend fun llmStatus(): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
        ?: throw ApiCallException(0, "login_required", "Требуется вход в аккаунт")
        getJson("/v1/llm/status", token)
    }

    suspend fun checkLlm(): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
        ?: throw ApiCallException(0, "login_required", "Требуется вход в аккаунт")
        postJson("/v1/llm/check", emptyMap<String, String>(), token, replay = true)
    }

    suspend fun setAssistantMode(mode: String): JsonObject = withContext(Dispatchers.IO) {
        val strong = strongToken() ?: throw ApiCallException(0, "step_up_required", "Сначала выполните step-up")
        val cfg = llmConfig()
        val body = JsonObject(cfg.toMutableMap().apply { put("mode", JsonPrimitive(mode)) })
        putJson("/v1/admin/llm/config", body, strong, replay = true)
    }

    suspend fun webConfig(): JsonObject = withContext(Dispatchers.IO) { getJson("/v1/admin/web/config", adminToken()) }

    suspend fun createWebProfile(profile: dev.afina.core.web.SearchProviderConfig): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/web/profiles", profile, adminToken(), replay = true)
    }

    suspend fun updateWebProfile(id: String, profile: dev.afina.core.web.SearchProviderConfig): JsonObject = withContext(Dispatchers.IO) {
        putJson("/v1/admin/web/profiles/$id", profile, adminToken(), replay = true)
    }

    suspend fun deleteWebProfile(id: String): JsonObject = withContext(Dispatchers.IO) {
        val conn = open("DELETE", "/v1/admin/web/profiles/$id", adminToken(), true)
        finish(conn)
    }

    suspend fun selectWebProfile(id: String?): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/web/select", ProfileSelectRequest(id), adminToken(), replay = true)
    }

    suspend fun testWebProfile(id: String): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/web/profiles/$id/test", emptyMap<String, String>(), adminToken(), replay = true)
    }

    suspend fun stopBackground(): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/stop", mapOf("stop" to true), adminToken(), replay = true)
    }

    suspend fun resumeBackground(): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/resume", mapOf("resume" to true), adminToken(), replay = true)
    }

    suspend fun policy(): JsonObject = withContext(Dispatchers.IO) {
        getJson("/v1/admin/policy", adminToken())
    }

    suspend fun memoryItems(space: String = "personal"): MemoryItemsResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        getJson("/v1/memory/items?space=$space", token)
    }

    suspend fun searchMemory(query: String): MemorySearchResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        getJson("/v1/memory/search?q=$q", token)
    }

    suspend fun memoryCandidates(): List<JsonObject> = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        val arr = getJson<kotlinx.serialization.json.JsonArray>("/v1/memory/candidates", token)
        arr.mapNotNull { it as? JsonObject }
    }

    suspend fun approveCandidate(id: String): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        postJson("/v1/memory/candidates/$id/approve", emptyMap<String, String>(), token, replay = true)
    }

    suspend fun rejectCandidate(id: String): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        val conn = open("DELETE", "/v1/memory/candidates/$id", token, true)
        finish(conn)
    }

    suspend fun addMemory(text: String, type: String = "fact"): MemoryItem = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        postJson("/v1/memory", MemoryAddRequest(space = "personal", type = type, content = text), token, replay = true)
    }

    suspend fun deleteMemory(id: String): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        val conn = open("DELETE", "/v1/memory/$id?space=personal", token, true)
        finish(conn)
    }

    suspend fun profileMemory(): ProfileResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        getJson("/v1/profile", token)
    }

    suspend fun projectsMemory(): ProjectsResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        getJson("/v1/projects", token)
    }

    suspend fun exportMemory(password: String): BackupArchiveResponse = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        postJson("/v1/memory/export", BackupPasswordRequest(password), token, replay = true)
    }

    suspend fun importMemory(password: String, base64: String): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        postJson("/v1/memory/import", BackupImportRequest(password, base64), token, replay = true)
    }

    suspend fun updateMemoryPolicy(category: String, context: Boolean, cloud: Boolean, auto: Boolean): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken() ?: throw ApiCallException(0, "login_required", "Сначала войдите по PIN")
        putJson("/v1/memory/policy", MemoryPolicyRequest("personal", category, context, cloud, auto), token, replay = true)
    }

    suspend fun devices(): List<DeviceAccount> = withContext(Dispatchers.IO) {
        getJsonList("/v1/admin/devices", adminToken())
    }

    suspend fun revokeDevice(id: String): JsonObject = withContext(Dispatchers.IO) {
        postJson("/v1/admin/devices/$id/revoke", emptyMap<String, String>(), adminToken(), replay = true)
    }

    suspend fun users(): List<UserAccount> = withContext(Dispatchers.IO) {
        getJsonList("/v1/admin/users", adminToken())
    }

    suspend fun createUser(userId: String, displayName: String, role: Role, pin: String): JsonObject =
        withContext(Dispatchers.IO) {
            postJson("/v1/admin/users", AdminUserRequest(userId, displayName, role, pin), adminToken(), replay = true)
        }

    suspend fun enrollSpeaker(userId: String, wav: ByteArray): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken()
            ?: throw ApiCallException(0, "login_required", "Нужен вход по PIN")
        val conn = open("POST", "/v1/admin/speaker/enroll?userId=$userId", token, replay = false)
        conn.setRequestProperty("Content-Type", "audio/wav")
        conn.doOutput = true
        conn.outputStream.use { it.write(wav) }
        finish(conn)
    }

    suspend fun currentSpeakerTemplates(): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.localDeviceToken()
            ?: throw ApiCallException(0, "device_missing", "Локальное устройство не зарегистрировано")
        getJson("/v1/admin/speaker/current", token)
    }

    suspend fun deleteMySpeakerTemplates(): JsonObject = withContext(Dispatchers.IO) {
        val token = runtime.userToken()
            ?: throw ApiCallException(0, "login_required", "Нужен вход по PIN")
        val conn = open("DELETE", "/v1/admin/speaker/self", token, replay = true)
        finish(conn)
    }

    fun storeLogin(response: LoginResponse) {
        runtime.storeUserToken(response.userToken)
        runtime.tokens.put("session_id", response.sessionId)
    }

    fun sessionId(): String? = runtime.tokens.get("session_id")

    fun strongToken(): String? = runtime.tokens.get("strong_token")

    fun storeStrongToken(token: String) {
        runtime.tokens.put("strong_token", token)
    }

    fun clearStrongToken() {
        runtime.tokens.remove("strong_token")
    }

    private fun userToken(): String = runtime.userToken()
        ?: throw ApiCallException(0, "login_required", "Требуется вход в аккаунт")

    fun adminToken(): String = strongToken() ?: runtime.userToken()
        ?: throw ApiCallException(0, "login_required", "Требуется вход администратора")

    private fun replayHeaders(conn: HttpURLConnection) {
        conn.setRequestProperty("X-Request-Id", UUID.randomUUID().toString())
        conn.setRequestProperty("X-Nonce", UUID.randomUUID().toString())
        conn.setRequestProperty("X-Timestamp", System.currentTimeMillis().toString())
    }

    private inline fun <reified B, reified R> postJson(path: String, body: B, token: String, replay: Boolean = false): R {
        val payload = json.encodeToString(body)
        return requestJson("POST", path, payload.toByteArray(), token, replay)
    }

    private inline fun <reified B, reified R> putJson(path: String, body: B, token: String, replay: Boolean = false): R {
        val payload = json.encodeToString(body)
        return requestJson("PUT", path, payload.toByteArray(), token, replay)
    }

    private inline fun <reified B, reified R> patchJson(path: String, body: B, token: String, replay: Boolean = false): R {
        val payload = json.encodeToString(body)
        return requestJson("PATCH", path, payload.toByteArray(), token, replay)
    }

    private inline fun <reified T> postBytes(path: String, body: ByteArray, token: String, replay: Boolean, contentType: String): T {
        val conn = open("POST", path, token, replay)
        conn.setRequestProperty("Content-Type", contentType)
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }
        return finish(conn)
    }

    private inline fun <reified T> getJson(path: String, token: String): T {
        val conn = open("GET", path, token, false)
        return finish(conn)
    }

    private inline fun <reified T> getJsonList(path: String, token: String): T {
        val conn = open("GET", path, token, false)
        return finish(conn)
    }

    private inline fun <reified T> requestJson(method: String, path: String, body: ByteArray, token: String, replay: Boolean): T {
        val conn = open(method, path, token, replay)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }
        return finish(conn)
    }

    private fun open(method: String, path: String, token: String, replay: Boolean): HttpURLConnection {
        // Loopback must never be sent through a device-wide HTTP proxy.
        val conn = URL(base + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("X-Afina-Local", runtime.localApiSecret)
        if (replay) replayHeaders(conn)
        return conn
    }

    private fun throwHttp(conn: HttpURLConnection, code: Int): Nothing {
        val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val err = try {
            val e = json.parseToJsonElement(text) as? JsonObject
            val inner = e?.get("error") as? JsonObject
            val c = inner?.get("code")?.toString()?.trim('"') ?: "http_$code"
            val m = inner?.get("message")?.toString()?.trim('"')?.takeIf { it.isNotBlank() }
                ?: text.take(300).ifBlank { "HTTP $code" }
            c to m
        } catch (_: Throwable) {
            "http_$code" to text.take(300).ifBlank { "HTTP $code" }
        }
        throw ApiCallException(code, err.first, err.second)
    }

    private inline fun <reified T> finish(conn: HttpURLConnection): T {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val err = try { json.parseToJsonElement(text).let { el ->
                val e = el as? JsonObject
                val inner = e?.get("error") as? JsonObject
                val c = inner?.get("code")?.toString()?.trim('"') ?: "http_$code"
                val m = inner?.get("message")?.toString()?.trim('"') ?: text.take(300)
                c to m
            } } catch (_: Throwable) { "http_$code" to text.take(300) }
            throw ApiCallException(code, err.first, err.second)
        }
        return json.decodeFromString(text)
    }
}
