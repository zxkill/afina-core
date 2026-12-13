package dev.afina.core.integrations

import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Provider-agnostic OAuth 2.0 authorization-code flow with PKCE. Used by the
 * first-party Gmail/Calendar modules; third-party HTTP modules reuse it.
 *
 * Secrets (refresh/access tokens) are stored in the encrypted per-user blob and
 * never returned to the client.
 */
class OAuthService internal constructor(
    private val store: CoreStore,
    private val exchange: (String, Map<String, String>) -> JsonObject?,
) {
    constructor(store: CoreStore) : this(store, ::postForm)


    data class TokenOutcome(
        val token: String?,
        val errorCode: String? = null,
        val message: String? = null,
    ) {
        val ok: Boolean get() = !token.isNullOrBlank()
    }

    data class CallbackResult(val ok: Boolean, val message: String)

    private data class Pending(
        val userId: String,
        val moduleId: String,
        val verifier: String,
        val redirectUri: String,
        val clientId: String,
        val clientSecret: String,
        val tokenUrl: String,
        val createdAt: Long,
        val claimed: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(),
    )

    private val pending = ConcurrentHashMap<String, Pending>()
    private val rng = SecureRandom()


    fun start(
        userId: String,
        manifest: ModuleManifest,
        publicBaseUrl: String,
        loopbackPort: Int = DEFAULT_LOOPBACK_PORT,
    ): JsonObject {
        val auth = manifest.auth as? JsonObject
            ?: return error("oauth_not_configured", "Модуль не поддерживает OAuth.")
        val type = auth.string("type")
        if (type != "oauth2") return error("oauth_not_configured", "Модуль не использует OAuth2.")
        val settings = settings(userId, manifest.id)
        val clientId = settings.string("clientId") ?: auth.string("clientId").orEmpty()
        if (clientId.isBlank()) {
            return error(
                "oauth_not_configured",
                "Укажите Google OAuth Client ID в настройках модуля.",
            )
        }
        val clientSecret = settings.string("clientSecret")
            ?: secrets(userId, manifest.id).string("clientSecret")
            ?: auth.string("clientSecret").orEmpty()
        val redirect = resolveOAuthRedirect(
            settings = settings,
            auth = auth,
            moduleId = manifest.id,
            publicBaseUrl = publicBaseUrl,
            loopbackPort = loopbackPort,
        ) ?: return error(
            "oauth_not_configured",
            "Redirect URI должен быть HTTPS или локальным " +
                "http://127.0.0.1:$loopbackPort/v1/oauth/callback/${manifest.id}.",
        )
        val authorizationUrl = auth.string("authorizationUrl")
            ?: return error("oauth_not_configured", "Не задан authorization URL.")
        val tokenUrl = auth.string("tokenUrl")
            ?: return error("oauth_not_configured", "Не задан token URL.")
        val scopes = (auth["scopes"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        val verifier = randomToken(48)
        val challenge = base64Url(sha256(verifier.toByteArray(Charsets.US_ASCII)))
        val state = randomToken(24)
        pending[state] = Pending(
            userId, manifest.id, verifier, redirect, clientId, clientSecret, tokenUrl,
            System.currentTimeMillis(),
        )
        prunePending()
        val url = buildString {
            append(authorizationUrl)
            append(if ('?' in authorizationUrl) '&' else '?')
            append("client_id=").append(enc(clientId))
            append("&redirect_uri=").append(enc(redirect))
            append("&response_type=code")
            append("&scope=").append(enc(scopes.joinToString(" ")))
            append("&access_type=offline&prompt=consent")
            append("&state=").append(enc(state))
            append("&code_challenge=").append(enc(challenge))
            append("&code_challenge_method=S256")
        }
        return buildJsonObject {
            put("url", url)
            put("redirectUri", redirect)
            put("scopes", scopes.joinToString(" "))
        }
    }

    suspend fun callback(moduleId: String, code: String, state: String): CallbackResult {
        val entry = pending[state]
            ?: return CallbackResult(false, "Состояние OAuth истекло. Начните подключение заново.")
        if (entry.moduleId != moduleId) return CallbackResult(false, "Модуль не совпадает.")
        if (System.currentTimeMillis() - entry.createdAt > 10 * 60_000) {
            return CallbackResult(false, "Время авторизации истекло. Повторите.")
        }
        val manifest = ModuleRegistryHolder.manifest(moduleId)
        if (manifest != null && !ModuleManifests.validate(manifest).ok) {
            return CallbackResult(false, "Манифест модуля повреждён.")
        }
        val fields = linkedMapOf(
            "code" to code,
            "client_id" to entry.clientId,
            "redirect_uri" to entry.redirectUri,
            "grant_type" to "authorization_code",
            "code_verifier" to entry.verifier,
        )
        if (entry.clientSecret.isNotBlank()) fields["client_secret"] = entry.clientSecret
        if (!entry.claimed.compareAndSet(false, true)) return CallbackResult(false, "Ссылка уже использована.")
        // Keep the entry visible to disconnect while the network request is in flight.
        val response = exchange(entry.tokenUrl, fields)
        synchronized(this) {
            if (!pending.remove(state, entry)) return CallbackResult(false, "Подключение отменено.")
            val access = response?.string("access_token")
                ?: return CallbackResult(false, "Google не выдал access_token: ${response?.string("error") ?: "нет ответа"}")
            val refresh = response.string("refresh_token")
            val expires = response["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600
            if (refresh.isNullOrBlank()) {
                return CallbackResult(false, "Сервис не выдал токен обновления. Подключите аккаунт повторно.")
            }
            val merged = secrets(entry.userId, moduleId).toMutableMap()
            merged["accessToken"] = JsonPrimitive(access)
            merged["accessTokenExpiresAt"] = JsonPrimitive(System.currentTimeMillis() + expires * 1000)
            merged["refreshToken"] = JsonPrimitive(refresh)
            store.saveIntegrationSecrets(entry.userId, moduleId, JsonObject(merged).toString())
            store.updateUserIntegration(entry.userId, moduleId, status = "connected", clearError = true)
            return CallbackResult(true, "Подключено. Можно закрыть это окно и вернуться в Companion.")
        }
    }

    /** Returns a valid access token, refreshing it when needed. */
    suspend fun token(userId: String, manifest: ModuleManifest): TokenOutcome {
        val auth = manifest.auth as? JsonObject
            ?: return TokenOutcome(null, "not_configured", "OAuth не настроен.")
        val secrets = secrets(userId, manifest.id)
        val access = secrets.string("accessToken")
        val expires = secrets["accessTokenExpiresAt"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0
        if (!access.isNullOrBlank() && expires > System.currentTimeMillis() + 60_000) {
            return TokenOutcome(access)
        }
        val refresh = secrets.string("refreshToken")
            ?: return TokenOutcome(null, "unauthorized", "Подключите аккаунт заново: нет refresh token.")
        val settings = settings(userId, manifest.id)
        val clientId = settings.string("clientId") ?: auth.string("clientId").orEmpty()
        val clientSecret = settings.string("clientSecret") ?: secrets.string("clientSecret") ?: auth.string("clientSecret").orEmpty()
        val tokenUrl = auth.string("tokenUrl") ?: return TokenOutcome(null, "not_configured", "Нет token URL.")
        if (clientId.isBlank()) return TokenOutcome(null, "not_configured", "Не задан client_id.")
        val fields = linkedMapOf(
            "client_id" to clientId,
            "refresh_token" to refresh,
            "grant_type" to "refresh_token",
        )
        if (clientSecret.isNotBlank()) fields["client_secret"] = clientSecret
        val response = exchange(tokenUrl, fields)
            ?: return TokenOutcome(null, "network", "Не удалось обновить токен.")
        val fresh = response.string("access_token")
            ?: return TokenOutcome(null, "unauthorized", response.string("error") ?: "Токен отклонён.")
        val ttl = response["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600
        synchronized(this) {
            val merged = secrets(userId, manifest.id).toMutableMap()
            if (merged["refreshToken"] != secrets["refreshToken"]) {
                return TokenOutcome(null, "unauthorized", "Подключение аккаунта изменилось.")
            }
            merged["accessToken"] = JsonPrimitive(fresh)
            merged["accessTokenExpiresAt"] = JsonPrimitive(System.currentTimeMillis() + ttl * 1000)
            store.saveIntegrationSecrets(userId, manifest.id, JsonObject(merged).toString())
            return TokenOutcome(fresh)
        }
    }

    fun isAuthorized(userId: String, moduleId: String): Boolean =
        !secrets(userId, moduleId).string("refreshToken").isNullOrBlank()

    @Synchronized
    fun disconnect(userId: String, moduleId: String) {
        pending.entries.removeIf { it.value.userId == userId && it.value.moduleId == moduleId }
        val merged = secrets(userId, moduleId).toMutableMap()
        merged.remove("accessToken")
        merged.remove("refreshToken")
        merged.remove("accessTokenExpiresAt")
        if (merged.isEmpty()) store.deleteIntegrationSecrets(userId, moduleId)
        else store.saveIntegrationSecrets(userId, moduleId, JsonObject(merged).toString())
    }

    private fun settings(userId: String, moduleId: String): JsonObject =
        store.getUserIntegration(userId, moduleId)?.settingsJson
            ?.let { runCatching { ModuleManifests.json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?: JsonObject(emptyMap())

    private fun secrets(userId: String, moduleId: String): JsonObject =
        store.loadIntegrationSecrets(userId, moduleId)
            ?.let { runCatching { ModuleManifests.json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?: JsonObject(emptyMap())

    private fun prunePending() {
        val cutoff = System.currentTimeMillis() - 10 * 60_000
        pending.entries.removeIf { it.value.createdAt < cutoff }
    }

    private companion object {
        fun postForm(url: String, fields: Map<String, String>): JsonObject? {
            var connection: HttpURLConnection? = null
            return try {
                val endpoint = URL(url)
                require(endpoint.protocol == "https")
                val body = fields.entries.joinToString("&") {
                    "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
                }
                val conn = endpoint.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                connection = conn
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                conn.setRequestProperty("Accept", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                ModuleManifests.json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } finally { connection?.disconnect() }
        }
    }

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes)
        rng.nextBytes(data)
        return base64Url(data)
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun error(code: String, message: String): JsonObject = buildJsonObject {
        put("error", code)
        put("message", message)
    }
}

/** Loopback HTTP listener owned by the core; the browser returns the OAuth code here. */
internal const val DEFAULT_LOOPBACK_PORT = 8091

/**
 * Native-first redirect: an explicit setting or a published HTTPS base wins.
 * Without either, the provider returns the code to the phone's own loopback
 * listener (RFC 8252), so Gmail works without a public server, port forwarding
 * or a registered redirect URI. public_base_url keeps working for owners who
 * publish the core behind a reverse proxy.
 */
internal fun resolveOAuthRedirect(
    settings: JsonObject,
    auth: JsonObject,
    moduleId: String,
    publicBaseUrl: String,
    loopbackPort: Int,
): String? {
    val explicit = settings.string("redirectUri")?.trim()
        ?: auth.string("redirectUri")?.trim()
    val base = publicBaseUrl.trim().trimEnd('/')
    val candidate = explicit?.takeIf { it.isNotEmpty() }
        ?: base.takeIf { it.startsWith("https://") }?.let { "$it/v1/oauth/callback/$moduleId" }
        ?: "http://127.0.0.1:$loopbackPort/v1/oauth/callback/$moduleId"
    return candidate.takeIf(::isAllowedRedirectUri)
}

/** HTTPS is allowed anywhere; plain HTTP only on the phone's own loopback. */
internal fun isAllowedRedirectUri(uri: String): Boolean {
    if (uri.startsWith("https://")) return true
    val parsed = runCatching { java.net.URI(uri) }.getOrNull() ?: return false
    return parsed.scheme.equals("http", ignoreCase = true) &&
        parsed.host in setOf("127.0.0.1", "localhost") &&
        parsed.port in 1..65535
}

private fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

/**
 * Process-wide view of registered modules for OAuth callback lookups without
 * coupling OAuthService to AssistantRuntime.
 */
object ModuleRegistryHolder {
    @Volatile private var registry: Map<String, ModuleManifest> = emptyMap()

    fun update(manifests: List<ModuleManifest>) {
        registry = manifests.associateBy { it.id }
    }

    fun manifest(id: String): ModuleManifest? = registry[id]
}
