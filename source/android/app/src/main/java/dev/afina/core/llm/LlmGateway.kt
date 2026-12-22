package dev.afina.core.llm

import android.util.Log

import dev.afina.core.model.SkillMetadata
import dev.afina.core.model.ToolMetadata
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.observability.StructuredLog
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.UUID

/**
 * OpenCode gateways require the session header even for background jobs and
 * other calls that have no authenticated user session. Keep a valid provided
 * session unchanged, then an explicit profile header, and only otherwise
 * generate an opaque per-call fallback (no user/request data, never logged).
 */
internal fun openCodeSessionHeader(
    vendor: String,
    sessionId: String?,
    configuredHeaders: Map<String, String> = emptyMap(),
): String? {
    if (vendor.lowercase() !in setOf("opencode_go", "opencode")) return null
    val explicitHeader = configuredHeaders.entries
        .firstOrNull { it.key.equals("x-opencode-session", ignoreCase = true) }
        ?.value
    return listOf(sessionId, explicitHeader).firstOrNull { !it.isNullOrBlank() }
        ?: ("ses_" + UUID.randomUUID().toString().replace("-", ""))
}

@Serializable
data class LlmProviderConfig(
    val id: String,
    val name: String = "",
    val type: String = "openai",
    val vendor: String = "custom",
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini",
    val apiKey: String = "",
    val apiKey2: String = "",
    /** Free gateway profiles work without an API key. */
    val requiresApiKey: Boolean = true,
    val headers: Map<String, String> = emptyMap(),
    val maxContextTokens: Int = 32_000,
    val maxOutputTokens: Int = 800,
    val temperature: Double = 0.4,
    val reasoningEffort: String = "",
    val supportsStreaming: Boolean = true,
    val supportsTools: Boolean = true,
    val supportsStructuredOutput: Boolean = false,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 60_000,
    val usageUrl: String = "",
    val inputUsdPer1M: Double = 0.15,
    val outputUsdPer1M: Double = 0.60,
    val enabled: Boolean = true,
    val lastCheckStatus: String = "untested",
    val lastCheckAt: Long? = null,
    val lastError: String = "",
)

/**
 * Provider profiles that ship with the server. Kilo's free router needs no
 * account or API key; it is the out-of-box default. Users may add their own
 * provider and key later.
 */
object BuiltinProviders {
    const val KILO_FREE_ID = "kilo-free"
    const val POLLINATIONS_FREE_ID = "pollinations-free"
    const val OPENCODE_ID = "opencode"

    val kiloFree = LlmProviderConfig(
        id = KILO_FREE_ID,
        name = "Kilo Auto Free",
        type = "openai",
        vendor = "kilo",
        baseUrl = "https://api.kilo.ai/api/gateway",
        model = "kilo-auto/free",
        apiKey = "",
        apiKey2 = "",
        requiresApiKey = false,
        maxContextTokens = 256_000,
        maxOutputTokens = 2_048,
        temperature = 0.4,
        supportsStreaming = true,
        supportsTools = true,
        inputUsdPer1M = 0.0,
        outputUsdPer1M = 0.0,
        enabled = true,
    )

    val pollinationsFree = LlmProviderConfig(
        id = POLLINATIONS_FREE_ID,
        name = "Pollinations Free",
        type = "openai",
        vendor = "pollinations",
        baseUrl = "https://text.pollinations.ai/openai/v1",
        model = "openai-fast",
        apiKey = "",
        apiKey2 = "",
        requiresApiKey = false,
        maxContextTokens = 128_000,
        maxOutputTokens = 2_048,
        temperature = 0.4,
        supportsStreaming = true,
        supportsTools = true,
        inputUsdPer1M = 0.0,
        outputUsdPer1M = 0.0,
        enabled = true,
    )

    val opencodeZen = LlmProviderConfig(
        id = OPENCODE_ID,
        name = "OpenCode Zen",
        type = "openai",
        vendor = "opencode",
        baseUrl = "https://opencode.ai/zen/v1",
        model = "deepseek-v4.1-flash",
        apiKey = "",
        apiKey2 = "",
        requiresApiKey = true,
        maxContextTokens = 128_000,
        maxOutputTokens = 2_048,
        temperature = 0.4,
        supportsStreaming = true,
        supportsTools = true,
        inputUsdPer1M = 0.30,
        outputUsdPer1M = 1.20,
        enabled = true,
    )
}

@Serializable
data class LlmConfig(
    val enabled: Boolean = true,
    val providers: List<LlmProviderConfig> = listOf(
        BuiltinProviders.kiloFree,
        BuiltinProviders.pollinationsFree,
        BuiltinProviders.opencodeZen,
        LlmProviderConfig(id = "mock", name = "Mock", type = "mock", vendor = "mock", model = "mock-core-1", enabled = true),
    ),
    val defaultProviderId: String = BuiltinProviders.KILO_FREE_ID,
    val fallbackProviderId: String? = BuiltinProviders.POLLINATIONS_FREE_ID,
    val taskProfiles: Map<String, String> = emptyMap(),
    val dailyLimitUsd: Double = 1.0,
    val monthlyLimitUsd: Double = 10.0,
    val userDailyLimitUsd: Double = 0.5,
    val backgroundDailyLimitUsd: Double = 0.5,
    val maxInputChars: Int = 8000,
    val maxOutputTokens: Int = 800,
    val temperature: Double = 0.4,
    val maxAgentIterations: Int = 6,
    val maxAgentToolCalls: Int = 8,
    val maxParallelTools: Int = 4,
    val agentTimeoutMs: Int = 120_000,
    /** One provider attempt is cancelled after this limit so the fallback can answer. */
    val attemptTimeoutMs: Int = 30_000,
    val maxToolResultChars: Int = 6000,
    val mode: String = "normal",
    val reasoningMode: String = "auto",
)

@Serializable
data class LlmToolCall(val id: String, val name: String, val argumentsJson: String)

@Serializable
data class LlmMessage(
    val role: String,
    val content: String,
    val name: String? = null,
    val toolCallId: String? = null,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val reasoningContent: String? = null,
)

data class LlmResponse(
    val text: String,
    val providerId: String,
    val model: String,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val costUsd: Double = 0.0,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val rawProvider: String = "",
    val reasoningContent: String? = null,
    val finishReason: String = "",
)

class LlmException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val retryAfterMs: Long? = null,
) : RuntimeException(message)

class LlmBudgetExceeded(message: String) : RuntimeException(message)

/** One provider attempt, safe for the diagnostics journal (no prompts/keys). */
data class LlmAttempt(
    val providerId: String,
    val model: String,
    val latencyMs: Double,
    val ok: Boolean,
    val code: String = "",
    val fallback: Boolean = false,
) {
    fun traceLabel(): String = buildString {
        append(providerId).append('/').append(model)
        append(' ').append(latencyMs.toLong()).append("ms")
        append(' ').append(if (ok) "ok" else code.ifBlank { "error" })
        if (fallback) append(" fallback")
    }.take(160)
}

/**
 * Immutable provider selection for one logical task. An agent must not switch
 * model/profile halfway through a tool protocol just because the global
 * selection changed. The key itself is never stored here; revocation is
 * checked against the live encrypted profile before every call.
 */
@Serializable
data class ProviderSnapshot(
    val providerId: String,
    val model: String,
    val vendor: String,
    val type: String,
    val baseUrl: String,
    val temperature: Double,
    val maxOutputTokens: Int,
    val maxContextTokens: Int,
    val reasoningEffort: String,
    val supportsStreaming: Boolean,
    val supportsTools: Boolean,
    val configVersion: String,
    val dailyLimitUsd: Double,
    val monthlyLimitUsd: Double,
    val userDailyLimitUsd: Double,
    val backgroundDailyLimitUsd: Double,
    val maxIterations: Int,
    val maxToolCalls: Int,
    val maxParallelTools: Int,
    val maxToolResultChars: Int,
    val agentTimeoutMs: Int,
    val attemptTimeoutMs: Int = 30_000,
    val fallbackAllowed: Boolean = true,
    val mode: String = "normal",
)

/**
 * Vendor-neutral cloud LLM gateway. One real OpenAI-compatible adapter, one
 * deterministic mock/test provider. Keys are encrypted in SQLite and are never
 * returned by the configuration API or written to logs.
 */
class LlmGateway(
    private val store: CoreStore,
    private val metrics: MetricsRegistry,
    private val log: StructuredLog? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    @Volatile private var config: LlmConfig = loadConfig()
    private val budget = BudgetManager(store)
    private val lastReasoning = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastUsage = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()
    private val keyStates = java.util.concurrent.ConcurrentHashMap<String, KeyState>()
    private val health = ProviderHealthTracker()
    private val lastResponses = java.util.concurrent.ConcurrentHashMap<String, LlmResponse>()
    private val attemptLog = java.util.concurrent.ConcurrentHashMap<String, MutableList<LlmAttempt>>()
    private val diagnosticWrites = java.util.concurrent.atomic.AtomicInteger()

    init {
        log?.info("llm_config", configSummary())
    }

    /** Privacy-safe provider configuration summary for diagnostics and error logs. */
    private fun configSummary(): Map<String, Any?> = mapOf(
        "enabled" to config.enabled,
        "defaultProviderId" to config.defaultProviderId,
        "fallbackProviderId" to config.fallbackProviderId.orEmpty(),
        "taskProfiles" to config.taskProfiles.entries.joinToString(",") { "${it.key}=${it.value}" },
        "mode" to config.mode,
        "reasoningMode" to config.reasoningMode,
        "agentTimeoutMs" to config.agentTimeoutMs,
        "attemptTimeoutMs" to config.attemptTimeoutMs,
        "providers" to config.providers.joinToString("; ") { p ->
            "${p.id}|${p.model}|enabled=${p.enabled}|key=${p.requiresApiKey}" +
                "|hasKey=${p.apiKey.isNotBlank() || p.apiKey2.isNotBlank()}|keys=${listOf(p.apiKey, p.apiKey2).count { it.isNotBlank() }}" +
                "|tools=${p.supportsTools}|last=${p.lastCheckStatus}"
        },
    )

    private data class KeyState(
        var active: Int = 0,
        val cooldownUntil: MutableMap<Int, Long> = java.util.concurrent.ConcurrentHashMap(),
    )

    private fun activeKeyIndex(profileId: String): Int =
        keyStates[profileId]?.active
            ?: store.getSetting("llm_key_active_$profileId")?.toIntOrNull()
            ?: 0

    /**
     * Cloud LLM calls must not inherit a stale phone-wide HTTP proxy. A direct
     * socket still uses the OS VPN/Wi-Fi path and normal TLS verification; it
     * only opts out of the HTTP proxy setting that pointed at the PC.
     */
    private fun directConnection(url: URL): HttpURLConnection =
        (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection)

    private fun HttpURLConnection.auth(p: LlmProviderConfig) {
        if (p.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${p.apiKey}")
    }

    fun currentConfig(): LlmConfig = config

    fun reasoningFor(requestId: String): String {
        val exact = lastReasoning[requestId]
        if (exact != null) return exact
        return lastReasoning.entries.firstOrNull { it.key.startsWith("$requestId#") }?.value.orEmpty()
    }

    /** Actual provider that produced the final text, not merely the configured default. */
    fun responseFor(requestId: String): LlmResponse? {
        lastResponses[requestId]?.let { return it }
        return lastResponses.entries
            .filter { it.key.startsWith("$requestId#") }
            .sortedBy { it.key }
            .lastOrNull()?.value
    }

    fun modelFor(requestId: String): String = responseFor(requestId)?.model.orEmpty()

    fun providerForTrace(requestId: String): String = responseFor(requestId)?.providerId.orEmpty()

    fun attemptsFor(requestId: String): List<LlmAttempt> {
        val out = mutableListOf<LlmAttempt>()
        synchronized(attemptLog) {
            out += attemptLog[requestId].orEmpty()
            attemptLog.entries
                .filter { it.key.startsWith("$requestId#") }
                .sortedBy { it.key }
                .forEach { out += it.value }
        }
        return out
    }

    /** Provider circuit state for the dashboard and the public status payload. */
    fun providerHealth(): Map<String, ProviderHealthTracker.State> = health.snapshot()

    /**
     * Opt-in free providers that may be tried automatically after a failure.
     * Paid/custom profiles stay out of the pool unless the owner explicitly
     * selects them; this prevents an unexpected bill.
     */
    private fun autoCandidates(primary: LlmProviderConfig, category: String): List<LlmProviderConfig> {
        val now = System.currentTimeMillis()
        return config.providers
            .asSequence()
            .filter { it.enabled && it.id != primary.id }
            .filter { it.id in AUTO_PROVIDER_IDS || !it.requiresApiKey }
            .filter { it.type == "openai" && hasCredentials(it) }
            .filter { category != "agent" || it.supportsTools }
            .filter { health.canAttempt(it.id, now) }
            .sortedByDescending { health.score(it.id, qualityFor(it.id), now) }
            .take(2)
            .toList()
    }

    private fun qualityFor(providerId: String): Double = when (providerId) {
        "groq" -> 0.95
        "opencode" -> 0.90
        "opencode-go" -> 0.85
        "openrouter-free" -> 0.75
        "kilo-free" -> 0.55
        "pollinations-free" -> 0.45
        else -> 0.50
    }

    /**
     * The profile a fresh task should use. A paid profile explicitly selected
     * as the default is honored even when Keyless free providers are healthy;
     * that is the owner's opt-in to a reliable connection. Otherwise the best
     * available free provider is used, with the configured profile as fallback.
     */
    private fun selectedProvider(category: String): LlmProviderConfig? {
        val configured = providerFor(category)
        val explicitPaid = configured != null &&
            configured.enabled && configured.type != "mock" && configured.type != "test" &&
            configured.id !in AUTO_PROVIDER_IDS &&
            configured.requiresApiKey && hasCredentials(configured) &&
            (category != "agent" || configured.supportsTools)
        return if (hasExplicitTaskProfile(category) || explicitPaid) configured
        else bestAutoProvider(category) ?: configured
    }

    private fun hasExplicitTaskProfile(category: String): Boolean =
        config.taskProfiles.containsKey(category) || config.taskProfiles.containsKey("default")

    /** Best available opted-in free provider for a fresh task. */
    private fun bestAutoProvider(category: String): LlmProviderConfig? {
        val now = System.currentTimeMillis()
        return config.providers
            .asSequence()
            .filter { it.enabled && it.id in AUTO_PROVIDER_IDS }
            .filter { it.type == "openai" && hasCredentials(it) }
            .filter { category != "agent" || it.supportsTools }
            .filter { health.canAttempt(it.id, now) }
            .maxByOrNull { health.score(it.id, qualityFor(it.id), now) }
    }

    private companion object {
        val AUTO_PROVIDER_IDS = setOf(
            "groq",
            "openrouter-free",
            "kilo-free",
            "pollinations-free",
        )
    }

    /**
     * Real provider probe for the four requested effort labels. It uses the
     * active profile/key but never changes it; each call is one small request.
     */
    suspend fun reasoningProbe(): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val prompt = "Ответь одним коротким предложением: почему небо синее?"
        val out = mutableListOf<Map<String, Any?>>()
        for (mode in listOf("off", "low", "medium", "high")) {
            val t0 = System.nanoTime()
            var firstToken: Long? = null
            var textChars = 0
            var reasoningChars = 0
            val requestId = "reasoning-probe-${mode}-${System.nanoTime()}"
            try {
                val response = complete(
                    messages = listOf(LlmMessage("user", prompt)),
                    requestId = requestId,
                    onDelta = { piece ->
                        if (firstToken == null) firstToken = (System.nanoTime() - t0) / 1_000_000
                        textChars += piece.length
                    },
                    onReasoning = { reasoningChars += it.length },
                    userId = null,
                    category = "dialog",
                    sessionId = "sess_reasoning_probe",
                    reasoningModeOverride = mode,
                    maxChars = 800,
                )
                out += linkedMapOf(
                    "mode" to mode,
                    "ok" to true,
                    "firstTokenMs" to firstToken,
                    "totalMs" to (System.nanoTime() - t0) / 1_000_000,
                    "tokensIn" to response.tokensIn,
                    "tokensOut" to response.tokensOut,
                    "textChars" to textChars,
                    "reasoningChars" to reasoningChars,
                    "finishReason" to response.finishReason,
                    "text" to response.text.take(180),
                )
            } catch (e: Throwable) {
                out += linkedMapOf(
                    "mode" to mode,
                    "ok" to false,
                    "totalMs" to (System.nanoTime() - t0) / 1_000_000,
                    "error" to (e.message ?: e.javaClass.simpleName).take(180),
                )
            }
        }
        out
    }

    fun usageFor(requestId: String): Pair<Int, Int> {
        val direct = lastUsage[requestId]
        if (direct != null) return direct
        var tin = 0
        var tout = 0
        for ((key, value) in lastUsage) {
            if (key == requestId || key.startsWith("$requestId#")) {
                tin += value.first
                tout += value.second
            }
        }
        return tin to tout
    }

    /** Internal legacy values are normalized; the product exposes three modes. */
    fun normalizedMode(raw: String = config.mode): String = when (raw) {
        "economy" -> "economy"
        "offline" -> "offline"
        "research", "normal" -> "normal"
        else -> "normal"
    }

    fun modeLabel(raw: String = config.mode): String = when (normalizedMode(raw)) {
        "economy" -> "Экономный"
        "offline" -> "Офлайн"
        else -> "Интеллектуальный"
    }

    fun isOffline(): Boolean = normalizedMode() == "offline"

    /** The profile used for free-form dialogue and the agent loop. */
    fun activeProvider(): LlmProviderConfig? = selectedProvider("agent")

    /**
     * User-facing LLM availability. It reports the last check with its
     * timestamp; it never claims a stale probe is a live connection.
     */
    fun userStatus(now: Long = System.currentTimeMillis()): JsonObject {
        val p = selectedProvider("agent")
        val today = runCatching { store.llmSpendToday() }.getOrDefault(0.0)
        val month = runCatching { store.llmSpendMonth() }.getOrDefault(0.0)
        val quota = config.dailyLimitUsd <= 0.0 || config.monthlyLimitUsd <= 0.0 ||
            today >= config.dailyLimitUsd || month >= config.monthlyLimitUsd
        val checkedAt = p?.lastCheckAt
        val fresh = checkedAt != null && now - checkedAt <= 10L * 60 * 1000
        val configured = p != null && config.enabled && p.enabled &&
            p.type != "mock" && p.type != "test" &&
            hasCredentials(p)
        val primaryHealth = p?.let { health.state(it.id) } ?: ProviderHealthTracker.State()
        val fallback = provider(config.fallbackProviderId)
        val fallbackHealth = fallback?.let { health.state(it.id) } ?: ProviderHealthTracker.State()
        val fallbackActive = primaryHealth.cooling(now) && fallback != null &&
            !fallbackHealth.cooling(now) && configured
        val state = when {
            isOffline() -> "offline"
            p == null -> "not_configured"
            p.type == "mock" || p.type == "test" -> "test"
            !configured -> "not_configured"
            quota -> "quota_exceeded"
            primaryHealth.cooling(now) -> "cooling"
            p.lastCheckStatus == "ok" && fresh -> "available"
            p.lastCheckStatus == "error" && fresh -> "unavailable"
            else -> "unknown"
        }
        return buildJsonObject {
            put("mode", normalizedMode())
            put("modeLabel", modeLabel())
            put("reasoningMode", config.reasoningMode)
            put("providerId", p?.id ?: "")
            put("model", p?.model ?: "")
            put("vendor", p?.vendor ?: "")
            put("autoSelect", p?.let { it.id in AUTO_PROVIDER_IDS || !it.requiresApiKey } == true)
            put("configured", configured)
            put("keyCount", listOf(p?.apiKey.orEmpty(), p?.apiKey2.orEmpty()).count { it.isNotBlank() })
            put("activeKeyIndex", ((p?.id?.let { activeKeyIndex(it) } ?: 0) + 1))
            put("state", state)
            put("checkedAt", checkedAt)
            put("lastError", p?.lastError?.take(200) ?: "")
            put("cooldownUntil", primaryHealth.cooldownUntil)
            put("cooldownRemainingS", primaryHealth.remainingMs(now) / 1000)
            put("consecutiveFailures", primaryHealth.failures)
            put("lastFailureCode", primaryHealth.lastCode)
            put("fallbackProviderId", fallback?.id ?: "")
            put("fallbackCooldownUntil", fallbackHealth.cooldownUntil)
            put("fallbackState", when {
                fallback == null -> "absent"
                fallbackHealth.cooling(now) -> "cooling"
                else -> "ready"
            })
            put("fallbackActive", fallbackActive)
            put("spendToday", today)
            put("spendMonth", month)
            put("dailyLimitUsd", config.dailyLimitUsd)
            put("monthlyLimitUsd", config.monthlyLimitUsd)
        }
    }

    /** A one-shot, budgeted check used by the settings button. */
    suspend fun checkActive(): Map<String, Any?> {
        val p = selectedProvider("agent")
            ?: return mapOf("ok" to false, "error" to "Модель не настроена")
        val result = testProfile(p.id, "Ответь одним словом: работает")
        return result + mapOf("mode" to normalizedMode(), "model" to p.model)
    }

    fun configVersion(): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(json.encodeToString(config.copy(providers = config.providers.map { it.copy(apiKey = "", apiKey2 = "") }))
            .toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)

    /** Captures the exact provider and limits for one logical task. */
    fun snapshot(
        category: String = "agent",
        profileOverride: String? = null,
        autoSelect: Boolean = false,
    ): ProviderSnapshot? {
        val configured = providerOverride(profileOverride) ?: providerFor(category) ?: return null
        val p = if (autoSelect && profileOverride == null) {
            selectedProvider(category) ?: configured
        } else configured
        return ProviderSnapshot(
            providerId = p.id, model = p.model, vendor = p.vendor, type = p.type,
            baseUrl = p.baseUrl.trimEnd('/'), temperature = p.temperature,
            maxOutputTokens = p.maxOutputTokens, maxContextTokens = p.maxContextTokens,
            reasoningEffort = p.reasoningEffort,
            supportsStreaming = p.supportsStreaming, supportsTools = p.supportsTools,
            configVersion = configVersion(),
            dailyLimitUsd = config.dailyLimitUsd, monthlyLimitUsd = config.monthlyLimitUsd,
            userDailyLimitUsd = config.userDailyLimitUsd,
            backgroundDailyLimitUsd = config.backgroundDailyLimitUsd,
            maxIterations = config.maxAgentIterations, maxToolCalls = config.maxAgentToolCalls,
            maxParallelTools = config.maxParallelTools, maxToolResultChars = config.maxToolResultChars,
            agentTimeoutMs = config.agentTimeoutMs, attemptTimeoutMs = config.attemptTimeoutMs,
            fallbackAllowed = true,
            mode = config.mode,
        )
    }

    fun reload() { config = loadConfig() }

    private fun loadConfig(): LlmConfig {
        val raw = store.loadLlmConfig()
        val parsed = if (raw == null) {
            LlmConfig()
        } else {
            try { json.decodeFromString<LlmConfig>(raw) } catch (_: Throwable) { LlmConfig() }
        }
        val merged = ensureBuiltinProvider(parsed)
        val normalized = merged.copy(
            mode = normalizedMode(merged.mode),
            reasoningMode = ReasoningPolicy.normalizedMode(merged.reasoningMode),
        )
        if (raw == null || normalized != parsed) {
            runCatching { store.saveLlmConfig(json.encodeToString(normalized)) }
        }
        return normalized
    }

    /**
     * Kilo Free is shipped, keyless and always available. It becomes the
     * default until the owner configures and selects another working provider.
     */
    private fun ensureBuiltinProvider(cfg: LlmConfig): LlmConfig {
        val providers = cfg.providers.toMutableList()
        if (providers.none { it.id == BuiltinProviders.KILO_FREE_ID }) {
            providers.add(BuiltinProviders.kiloFree)
        }
        if (providers.none { it.id == BuiltinProviders.POLLINATIONS_FREE_ID }) {
            providers.add(BuiltinProviders.pollinationsFree)
        }
        if (providers.none { it.id == BuiltinProviders.OPENCODE_ID }) {
            providers.add(BuiltinProviders.opencodeZen)
        }
        if (providers.isEmpty()) providers.add(BuiltinProviders.kiloFree)
        val selected = providers.firstOrNull { it.id == cfg.defaultProviderId && it.enabled }
        val selectedUsable = selected != null &&
            selected.type != "mock" && selected.type != "test" &&
            (!selected.requiresApiKey || selected.apiKey.isNotBlank() || selected.apiKey2.isNotBlank())
        val defaultId = if (selectedUsable) cfg.defaultProviderId else BuiltinProviders.KILO_FREE_ID
        val tasks = cfg.taskProfiles.mapValues { (_, id) ->
            if (id == "mock" || providers.none { it.id == id }) defaultId else id
        }
        val fallback = when {
            cfg.fallbackProviderId == null || cfg.fallbackProviderId == "mock" ->
                BuiltinProviders.POLLINATIONS_FREE_ID
            providers.any { it.id == cfg.fallbackProviderId } -> cfg.fallbackProviderId
            else -> BuiltinProviders.POLLINATIONS_FREE_ID
        }
        return cfg.copy(
            providers = providers,
            defaultProviderId = defaultId,
            fallbackProviderId = fallback,
            taskProfiles = tasks,
        )
    }

    fun updateConfig(newConfig: LlmConfig) {
        require(newConfig.providers.isNotEmpty()) { "at least one provider is required" }
        require(newConfig.providers.map { it.id }.toSet().size == newConfig.providers.size) { "duplicate provider id" }
        val incoming = ensureBuiltinProvider(newConfig)
        require(incoming.providers.any { it.id == incoming.defaultProviderId }) { "default provider not found" }
        require(incoming.providers.all { it.type in setOf("openai", "mock", "test") }) { "unsupported provider protocol" }
        require(incoming.mode in setOf("economy", "normal", "research", "offline")) { "unsupported assistant mode" }
        require(ReasoningPolicy.normalizedMode(incoming.reasoningMode) in
            setOf("auto", "off", "low", "medium", "high")) { "unsupported reasoning mode" }
        require(incoming.taskProfiles.values.all { id -> incoming.providers.any { it.id == id } }) { "task profile not found" }
        val normalized = incoming.copy(
            mode = normalizedMode(incoming.mode),
            reasoningMode = ReasoningPolicy.normalizedMode(incoming.reasoningMode),
        )
        config = normalized
        store.saveLlmConfig(json.encodeToString(normalized))
        metrics.inc("llm.config_updates")
        log?.info("llm_config_changed", configSummary())
    }

    fun publicConfig(): JsonObject = buildJsonObject {
        put("enabled", config.enabled)
        put("defaultProviderId", config.defaultProviderId)
        put("fallbackProviderId", config.fallbackProviderId)
        put("taskProfiles", buildJsonObject { for ((k, v) in config.taskProfiles) put(k, v) })
        put("dailyLimitUsd", config.dailyLimitUsd)
        put("monthlyLimitUsd", config.monthlyLimitUsd)
        put("userDailyLimitUsd", config.userDailyLimitUsd)
        put("backgroundDailyLimitUsd", config.backgroundDailyLimitUsd)
        put("maxInputChars", config.maxInputChars)
        put("maxOutputTokens", config.maxOutputTokens)
        put("temperature", config.temperature)
        put("maxAgentIterations", config.maxAgentIterations)
        put("maxAgentToolCalls", config.maxAgentToolCalls)
        put("maxParallelTools", config.maxParallelTools)
        put("agentTimeoutMs", config.agentTimeoutMs)
        put("attemptTimeoutMs", config.attemptTimeoutMs)
        put("maxToolResultChars", config.maxToolResultChars)
        put("mode", config.mode)
        put("reasoningMode", config.reasoningMode)
        put("providers", buildJsonArray {
            for (p in config.providers) add(buildJsonObject {
                put("id", p.id); put("name", p.name); put("type", p.type); put("vendor", p.vendor)
                put("baseUrl", p.baseUrl); put("model", p.model); put("enabled", p.enabled)
                put("requiresApiKey", p.requiresApiKey)
                put("autoSelect", p.id in AUTO_PROVIDER_IDS || !p.requiresApiKey)
                put("apiKeyConfigured", p.apiKey.isNotBlank())
                put("apiKey2Configured", p.apiKey2.isNotBlank())
                put("keyCount", listOf(p.apiKey, p.apiKey2).count { it.isNotBlank() })
                put("activeKeyIndex", activeKeyIndex(p.id) + 1)
                put("headerNames", buildJsonArray { p.headers.keys.forEach { add(JsonPrimitive(it)) } })
                put("maxContextTokens", p.maxContextTokens); put("maxOutputTokens", p.maxOutputTokens)
                put("temperature", p.temperature); put("reasoningEffort", p.reasoningEffort)
                put("supportsStreaming", p.supportsStreaming); put("supportsTools", p.supportsTools)
                put("supportsStructuredOutput", p.supportsStructuredOutput)
                put("connectTimeoutMs", p.connectTimeoutMs); put("readTimeoutMs", p.readTimeoutMs)
                put("usageUrl", p.usageUrl)
                put("inputUsdPer1M", p.inputUsdPer1M); put("outputUsdPer1M", p.outputUsdPer1M)
                put("lastCheckStatus", p.lastCheckStatus); put("lastCheckAt", p.lastCheckAt)
                put("lastError", p.lastError.take(300))
                val ph = health.state(p.id)
                put("cooldownUntil", ph.cooldownUntil)
                put("consecutiveFailures", ph.failures)
                put("lastFailureCode", ph.lastCode)
            })
        })
    }

    private fun provider(id: String?): LlmProviderConfig? =
        id?.let { pid -> config.providers.firstOrNull { it.id == pid && it.enabled } }

    private fun providerFor(task: String): LlmProviderConfig? {
        val id = config.taskProfiles[task]
            ?: config.taskProfiles["default"]
            ?: config.defaultProviderId
        return provider(id) ?: provider(config.defaultProviderId)
    }

    fun addProfile(profile: LlmProviderConfig): LlmProviderConfig {
        val id = profile.id.trim()
        require(id.isNotBlank()) { "profile id required" }
        require(config.providers.none { it.id == id }) { "profile id already exists" }
        require(profile.type in setOf("openai", "mock", "test")) { "unsupported protocol" }
        require(profile.baseUrl.startsWith("https://") || profile.baseUrl.startsWith("http://")) { "base URL must be http(s)" }
        val saved = profile.copy(id = id, name = profile.name.ifBlank { id })
        persist(config.copy(providers = config.providers + saved))
        return saved
    }

    fun updateProfile(id: String, incoming: LlmProviderConfig): LlmProviderConfig {
        val old = config.providers.firstOrNull { it.id == id } ?: error("profile not found")
        require(incoming.type in setOf("openai", "mock", "test")) { "unsupported protocol" }
        val sameEndpoint = old.baseUrl.trimEnd('/') == incoming.baseUrl.trimEnd('/')
        val key = when {
            incoming.apiKey.isNotBlank() -> incoming.apiKey
            sameEndpoint -> old.apiKey
            else -> "" // never send an old key to a changed base URL implicitly
        }
        val key2 = when {
            incoming.apiKey2.isNotBlank() -> incoming.apiKey2
            sameEndpoint -> old.apiKey2
            else -> ""
        }
        val saved = incoming.copy(
            id = id, name = incoming.name.ifBlank { old.name.ifBlank { id } }, apiKey = key, apiKey2 = key2,
            requiresApiKey = incoming.requiresApiKey && old.requiresApiKey,
            lastCheckStatus = "untested", lastCheckAt = null, lastError = "",
        )
        persist(config.copy(providers = config.providers.map { if (it.id == id) saved else it }))
        health.reset(id)
        return saved
    }

    /** Installs a second encrypted key for the active profile. */
    fun setSecondaryKey(key: String, profileId: String? = null): Boolean {
        val id = profileId ?: config.defaultProviderId
        val trimmed = key.trim()
        if (trimmed.isBlank()) return false
        val exists = config.providers.any { it.id == id }
        if (!exists) return false
        persist(config.copy(providers = config.providers.map {
            if (it.id == id) it.copy(apiKey2 = trimmed, lastCheckStatus = "untested", lastCheckAt = null, lastError = "") else it
        }))
        keyStates[id] = KeyState()
        store.setSetting("llm_key_active_$id", "0")
        health.reset(id)
        metrics.inc("llm.key2_installed")
        return true
    }

    fun duplicateProfile(id: String): LlmProviderConfig {
        val old = config.providers.firstOrNull { it.id == id } ?: error("profile not found")
        val newId = "$id-copy-" + UUID.randomUUID().toString().take(6)
        val copy = old.copy(id = newId, name = old.name.ifBlank { id } + " copy")
        persist(config.copy(providers = config.providers + copy))
        return copy
    }

    fun deleteProfile(id: String) {
        val remaining = config.providers.filterNot { it.id == id }
        require(remaining.isNotEmpty()) { "cannot delete the last profile" }
        val default = if (config.defaultProviderId == id) remaining.first().id else config.defaultProviderId
        val fallback = config.fallbackProviderId?.takeIf { it != id && remaining.any { p -> p.id == it } }
        val tasks = config.taskProfiles.filterValues { it != id }
        persist(config.copy(providers = remaining, defaultProviderId = default, fallbackProviderId = fallback, taskProfiles = tasks))
        health.reset(id)
    }

    fun selectDefault(id: String) {
        require(config.providers.any { it.id == id }) { "profile not found" }
        persist(config.copy(defaultProviderId = id))
    }

    fun selectFallback(id: String?) {
        if (id != null) require(config.providers.any { it.id == id }) { "profile not found" }
        persist(config.copy(fallbackProviderId = id))
    }

    fun assignTask(task: String, id: String?) {
        if (id != null) require(config.providers.any { it.id == id }) { "profile not found" }
        val map = config.taskProfiles.toMutableMap()
        if (id == null) map.remove(task) else map[task] = id
        persist(config.copy(taskProfiles = map))
    }

    private fun persist(next: LlmConfig) {
        updateConfig(next)
    }

    suspend fun testProfile(id: String, prompt: String = "Ответь одним словом: работает", stream: Boolean = false): Map<String, Any?> {
        val p = providerOverride(id) ?: return mapOf("ok" to false, "error" to "profile not found")
        val t0 = System.nanoTime()
        var firstDeltaAt = 0L
        var chunks = 0
        var chunksChars = 0
        val onDelta: ((String) -> Unit)? = if (stream && p.supportsStreaming) { piece ->
            if (firstDeltaAt == 0L) firstDeltaAt = System.nanoTime()
            chunks++
            chunksChars += piece.length
        } else null
        return try {
            val response = complete(listOf(LlmMessage("user", prompt)), "probe-" + UUID.randomUUID(),
                category = "probe", profileOverride = id, sessionId = "probe-${p.vendor}-${p.id}",
                onDelta = onDelta, allowFallback = false, bypassCooldown = true)
            health.markSuccess(id)
            val latency = (System.nanoTime() - t0) / 1e6
            updateCheck(id, "ok", null)
            mapOf("ok" to true, "latencyMs" to latency, "providerId" to id, "model" to p.model,
                "text" to response.text.take(120), "tokensIn" to response.tokensIn, "tokensOut" to response.tokensOut,
                "streamed" to (onDelta != null), "chunks" to chunks, "chunkChars" to chunksChars,
                "firstDeltaMs" to if (firstDeltaAt == 0L) null else (firstDeltaAt - t0) / 1e6,
                "reasoningChars" to (response.reasoningContent?.length ?: 0),
                "finishReason" to response.finishReason)
        } catch (e: Throwable) {
            val latency = (System.nanoTime() - t0) / 1e6
            val msg = (e.message ?: e.javaClass.simpleName).take(300)
            updateCheck(id, "error", msg)
            mapOf("ok" to false, "latencyMs" to latency, "providerId" to id, "error" to msg)
        }
    }

    private fun updateCheck(id: String, status: String, error: String?) {
        val now = System.currentTimeMillis()
        persist(config.copy(providers = config.providers.map {
            if (it.id == id) it.copy(lastCheckStatus = status, lastCheckAt = now, lastError = error ?: "") else it
        }))
    }

    suspend fun listModels(id: String): List<String> = withContext(Dispatchers.IO) {
        val p = providerOverride(id) ?: error("profile not found")
        if (p.type == "mock" || p.type == "test") return@withContext listOf(p.model)
        val conn = directConnection(URL(p.baseUrl.trimEnd('/') + "/models")).apply {
            requestMethod = "GET"; connectTimeout = p.connectTimeoutMs; readTimeout = p.readTimeoutMs
            setRequestProperty("User-Agent", "AfinaPersonalAssistant/2.2")
            for ((k, v) in p.headers) if (k.lowercase() !in setOf("authorization", "user-agent")) setRequestProperty(k, v)
            auth(p)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw LlmException("http_$code", "models HTTP $code")
            val root = json.parseToJsonElement(conn.inputStream.bufferedReader().use { it.readText() }).jsonObject
            val data = root["data"]?.jsonArray ?: root["models"]?.jsonArray ?: return@withContext emptyList()
            data.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }.take(200)
        } finally { try { conn.disconnect() } catch (_: Throwable) {} }
    }

    suspend fun providerUsage(id: String): JsonObject = withContext(Dispatchers.IO) {
        val p = providerOverride(id) ?: error("profile not found")
        val url = p.usageUrl.ifBlank {
            if (p.vendor == "opencode_go") "https://opencode.ai/inference/go/v1/usage" else ""
        }
        if (url.isBlank()) throw LlmException("usage_unsupported", "usage endpoint is not configured")
        val conn = directConnection(URL(url)).apply {
            requestMethod = "GET"; connectTimeout = p.connectTimeoutMs; readTimeout = p.readTimeoutMs
            setRequestProperty("User-Agent", "AfinaPersonalAssistant/2.2")
            auth(p)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw LlmException("http_$code", "usage HTTP $code")
            json.parseToJsonElement(conn.inputStream.bufferedReader().use { it.readText() }).jsonObject
        } finally { try { conn.disconnect() } catch (_: Throwable) {} }
    }

    fun isCloudConfigured(task: String = "dialog"): Boolean {
        val p = selectedProvider(task)
        return config.enabled && p != null && p.enabled && p.type != "mock" && p.type != "test" &&
            hasCredentials(p) &&
            (p.supportsTools || task != "agent")
    }

    private fun hasCredentials(p: LlmProviderConfig): Boolean =
        p.apiKey.isNotBlank() || p.apiKey2.isNotBlank() || !p.requiresApiKey

    fun currentProfileId(task: String = "dialog"): String? = providerFor(task)?.id

    suspend fun complete(
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata> = emptyList(),
        onDelta: ((String) -> Unit)? = null,
        onReasoning: ((String) -> Unit)? = null,
        maxChars: Int = config.maxInputChars,
        userId: String? = null,
        category: String = "dialog",
        sessionId: String? = null,
        profileOverride: String? = null,
        snapshot: ProviderSnapshot? = null,
        reasoningModeOverride: String? = null,
        allowFallback: Boolean = true,
        bypassCooldown: Boolean = false,
    ): LlmResponse {
        if (!config.enabled) throw LlmException("llm_disabled", "LLM gateway is disabled")
        val effectiveConfig = if (snapshot != null) config.copy(
            dailyLimitUsd = snapshot.dailyLimitUsd, monthlyLimitUsd = snapshot.monthlyLimitUsd,
            userDailyLimitUsd = snapshot.userDailyLimitUsd,
            backgroundDailyLimitUsd = snapshot.backgroundDailyLimitUsd,
            maxOutputTokens = snapshot.maxOutputTokens,
            attemptTimeoutMs = snapshot.attemptTimeoutMs,
        ) else config
        checkBudget(effectiveConfig)
        val configuredFallback = if (allowFallback) {
            provider(config.fallbackProviderId)?.takeIf { category != "agent" || it.supportsTools }
        } else null
        val primary = try {
            if (snapshot != null) resolveSnapshot(snapshot)
            else {
                providerOverride(profileOverride) ?: selectedProvider(category)
                    ?: throw LlmException("provider_missing", "no provider configured for $category")
            }
        } catch (e: LlmException) {
            // A revoked snapshot must not turn an otherwise usable task into a
            // hard failure when a free fallback is allowed.
            if (configuredFallback != null && configuredFallback.id != snapshot?.providerId) configuredFallback else throw e
        }
        val profileChars = (primary.maxContextTokens * 4).coerceAtLeast(1_000)
        val limit = minOf(maxChars, profileChars)
        val trimmed = if (category == "agent") trimAgentMessages(messages, limit) else trimMessages(messages, limit)
        val reasoningText = trimmed.lastOrNull { it.role == "user" }?.content.orEmpty()
        val reasoning = ReasoningPolicy.choose(
            reasoningText, category, reasoningModeOverride ?: config.reasoningMode, primary.reasoningEffort,
        )
        lastReasoning[requestId] = reasoning
        val primaryForCall = primary.copy(reasoningEffort = reasoning)
        val fallbacks = if (allowFallback) {
            buildList {
                configuredFallback?.let { add(it) }
                // Paid/custom profiles never join automatically; configured
                // fallback and opted-in free providers do, even for a snapshot
                // with an explicit task profile.
                addAll(autoCandidates(primaryForCall, category))
            }
                .filter { it.id != primaryForCall.id }
                .distinctBy { it.id }
                .sortedByDescending { health.score(it.id, qualityFor(it.id), System.currentTimeMillis()) }
                .take(3)
                .map { it.copy(reasoningEffort = reasoning) }
        } else emptyList()
        val planNow = System.currentTimeMillis()
        log?.info("llm_fallback_plan", mapOf(
            "primaryId" to primaryForCall.id,
            "primaryModel" to primaryForCall.model,
            "primaryState" to health.state(primaryForCall.id).let { s ->
                if (s.cooling(planNow)) "cooling:${s.remainingMs(planNow)}ms" else "ready"
            },
            "snapshot" to (snapshot != null),
            "configuredFallbackId" to configuredFallback?.id.orEmpty(),
            "fallbackIds" to fallbacks.joinToString(",") { f ->
                "${f.id}:${health.state(f.id).let { s ->
                    if (s.cooling(planNow)) "cooling:${s.remainingMs(planNow)}ms" else "ready"
                }}"
            },
            "allProviders" to config.providers.joinToString(",") { p ->
                "${p.id}:enabled=${p.enabled}:key=${p.requiresApiKey}:creds=${hasCredentials(p)}"
            },
        ), requestId)
        val estimate = estimatedCost(trimmed, primaryForCall, effectiveConfig)
        if (!budget.reserve(requestId, userId, category, estimate, effectiveConfig)) {
            metrics.inc("llm.budget_reservation_denied")
            throw LlmBudgetExceeded("LLM budget reservation denied")
        }
        val response = try {
            callWithFallback(
                primary = primaryForCall,
                fallbacks = fallbacks,
                messages = trimmed,
                requestId = requestId,
                tools = tools,
                onDelta = onDelta,
                onReasoning = onReasoning,
                userId = userId,
                category = category,
                sessionId = sessionId,
                cfg = effectiveConfig,
                bypassCooldown = bypassCooldown,
            )
        } catch (e: Throwable) {
            budget.release(requestId)
            throw e
        }
        lastUsage[requestId] = response.tokensIn to response.tokensOut
        budget.settle(requestId, response.costUsd)
        lastResponses[requestId] = response
        pruneDiagnostics()
        log?.info("llm_answered", mapOf(
            "providerId" to response.providerId,
            "model" to response.model,
            "configuredProviderId" to primary.id,
            "fallback" to (response.providerId != primary.id),
            "attempts" to attemptsFor(requestId).joinToString("; ") { it.traceLabel() },
        ), requestId)
        return response
    }

    private class AttemptState {
        var visibleChars: Int = 0
        var streamedTool: Boolean = false
        val partialVisible: Boolean get() = visibleChars > 0 || streamedTool
    }

    /**
     * One logical completion with a bounded, health-aware provider fallback.
     * A fallback is used only before any visible text or tool call, so a broken
     * stream can never be glued to a second answer or repeat an action.
     */
    private suspend fun callWithFallback(
        primary: LlmProviderConfig,
        fallbacks: List<LlmProviderConfig>,
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        userId: String?,
        category: String,
        sessionId: String?,
        cfg: LlmConfig,
        bypassCooldown: Boolean,
    ): LlmResponse {
        val now = System.currentTimeMillis()
        val usableFallbacks = fallbacks
            .filter { it.id != primary.id && (bypassCooldown || health.canAttempt(it.id, now)) }
            .distinctBy { it.id }
            .take(3)
        val primaryCooling = !bypassCooldown && health.state(primary.id).cooling(now)
        if (primaryCooling) {
            val remaining = health.state(primary.id).remainingMs(now)
            metrics.inc("llm.primary_cooling_skips")
            log?.warn("llm_primary_cooling", mapOf(
                "providerId" to primary.id,
                "model" to primary.model,
                "cooldownRemainingMs" to remaining,
                "fallback" to usableFallbacks.joinToString(",") { it.id },
            ), requestId)
            if (usableFallbacks.isNotEmpty()) {
                Log.w("LlmGateway", "provider=${primary.id} cooling; trying ${usableFallbacks.joinToString { it.id }}")
                return tryFallbacks(
                    usableFallbacks, messages, requestId, tools, onDelta, onReasoning,
                    userId, category, sessionId, cfg, primary.id,
                )
            }
            log?.warn("llm_no_available_fallback", mapOf(
                "providerId" to primary.id,
                "model" to primary.model,
                "cooldownRemainingMs" to remaining,
                "reason" to "primary cooling and no fallback is ready",
            ), requestId)
            throw LlmException(
                "provider_cooling",
                "provider ${primary.id} is cooling down for ${remaining / 1000}s",
                retryable = true,
            )
        }

        val state = AttemptState()
        try {
            return callTracked(
                primary, messages, requestId, tools, onDelta, onReasoning,
                userId, category, sessionId, cfg, fallback = false, state = state,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            metrics.inc("llm.primary_failures")
            if (state.partialVisible) {
                metrics.inc("llm.fallback_blocked_partial")
                throw LlmException(
                    "llm_stream_interrupted",
                    "provider ${primary.id} stopped after visible output",
                    retryable = true,
                )
            }
            log?.warn("llm_primary_failed", mapOf(
                "providerId" to primary.id,
                "model" to primary.model,
                "code" to ((e as? LlmException)?.code ?: "error"),
                "error" to (e.message ?: e.javaClass.simpleName).take(200),
                "partialVisible" to state.partialVisible,
                "fallback" to usableFallbacks.joinToString(",") { it.id },
            ), requestId)
            if (usableFallbacks.isNotEmpty()) {
                Log.w(
                    "LlmGateway",
                    "provider=${primary.id} failed; trying ${usableFallbacks.joinToString { it.id }}: ${e.message}",
                )
                return tryFallbacks(
                    usableFallbacks, messages, requestId, tools, onDelta, onReasoning,
                    userId, category, sessionId, cfg, primary.id,
                )
            }
            throw if (e is LlmException) e
            else LlmException("llm_unavailable", e.message ?: "provider failed", retryable = true)
        }
    }

    private suspend fun tryFallbacks(
        fallbacks: List<LlmProviderConfig>,
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        userId: String?,
        category: String,
        sessionId: String?,
        cfg: LlmConfig,
        primaryId: String,
    ): LlmResponse {
        var last: Throwable? = null
        for (provider in fallbacks) {
            metrics.inc("llm.fallback_used")
            log?.info("llm_fallback_started", mapOf(
                "providerId" to provider.id,
                "model" to provider.model,
                "primaryId" to primaryId,
            ), requestId)
            try {
                return callTracked(
                    provider, messages, requestId, tools, onDelta, onReasoning,
                    userId, category, sessionId, cfg, fallback = true, state = AttemptState(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                last = e
                metrics.inc("llm.fallback_failures")
                log?.warn("llm_fallback_failed", mapOf(
                    "providerId" to provider.id,
                    "model" to provider.model,
                    "primary" to primaryId,
                    "code" to ((e as? LlmException)?.code ?: "error"),
                    "error" to (e.message ?: e.javaClass.simpleName).take(200),
                ), requestId)
            }
        }
        throw LlmException(
            "llm_unavailable",
            "primary and ${fallbacks.size} fallback(s) failed: " +
                (last?.message ?: last?.javaClass?.simpleName ?: "no usable provider"),
            retryable = true,
        )
    }

    private suspend fun callTracked(
        p: LlmProviderConfig,
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        userId: String?,
        category: String,
        sessionId: String?,
        cfg: LlmConfig,
        fallback: Boolean,
        state: AttemptState,
    ): LlmResponse {
        val started = System.nanoTime()
        var firstDeltaAt = 0L
        val trackedDelta: ((String) -> Unit)? = onDelta?.let { callback ->
            { piece ->
                if (piece.isNotEmpty()) {
                    if (firstDeltaAt == 0L) {
                        firstDeltaAt = System.nanoTime()
                        metrics.observe("llm.first_delta_ms", (firstDeltaAt - started) / 1e6)
                    }
                    state.visibleChars += piece.length
                    callback(piece)
                }
            }
        }
        val attemptTimeoutMs = minOf(
            p.readTimeoutMs.toLong().coerceAtLeast(5_000L),
            cfg.attemptTimeoutMs.toLong().coerceIn(5_000L, 300_000L),
        )
        try {
            val response = withTimeout(attemptTimeoutMs) {
                callProvider(
                    p, messages, requestId, tools, trackedDelta, onReasoning,
                    userId, category, sessionId, cfg,
                    onToolSeen = { state.streamedTool = true },
                )
            }
            health.markSuccess(
                p.id,
                if (firstDeltaAt > 0L) (firstDeltaAt - started) / 1e6 else null,
            )
            recordAttempt(requestId, p, started, true, "", fallback)
            log?.info("llm_attempt", mapOf(
                "providerId" to p.id,
                "model" to p.model,
                "latencyMs" to ((System.nanoTime() - started) / 1e6).toLong(),
                "ok" to true,
                "fallback" to fallback,
            ), requestId)
            return response
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                val ex = LlmException(
                    "llm_timeout",
                    "provider ${p.id} timed out after ${attemptTimeoutMs}ms",
                    retryable = true,
                )
                health.markFailure(p.id, ex.code, ex.message.orEmpty(), ex.retryAfterMs)
                metrics.inc("llm.attempt_failures")
                recordAttempt(requestId, p, started, false, ex.code, fallback)
                log?.warn("llm_attempt_failed", mapOf(
                    "providerId" to p.id,
                    "model" to p.model,
                    "latencyMs" to ((System.nanoTime() - started) / 1e6).toLong(),
                    "code" to ex.code,
                    "error" to ex.message.orEmpty().take(200),
                    "fallback" to fallback,
                    "partialVisible" to state.partialVisible,
                ), requestId)
                throw ex
            }
            throw e
        } catch (e: Throwable) {
            val ex = e as? LlmException
                ?: LlmException("llm_unavailable", e.message ?: "provider failed", retryable = true)
            health.markFailure(p.id, ex.code, ex.message.orEmpty(), ex.retryAfterMs)
            metrics.inc("llm.attempt_failures")
            recordAttempt(requestId, p, started, false, ex.code, fallback)
            log?.warn("llm_attempt_failed", mapOf(
                "providerId" to p.id,
                "model" to p.model,
                "latencyMs" to ((System.nanoTime() - started) / 1e6).toLong(),
                "code" to ex.code,
                "error" to (ex.message ?: e.javaClass.simpleName).take(200),
                "fallback" to fallback,
                "partialVisible" to state.partialVisible,
            ), requestId)
            throw ex
        }
    }

    private fun recordAttempt(
        requestId: String,
        p: LlmProviderConfig,
        startedNs: Long,
        ok: Boolean,
        code: String,
        fallback: Boolean,
    ) {
        val attempt = LlmAttempt(
            providerId = p.id,
            model = p.model,
            latencyMs = (System.nanoTime() - startedNs) / 1e6,
            ok = ok,
            code = code.take(60),
            fallback = fallback,
        )
        val list = attemptLog.computeIfAbsent(requestId) {
            java.util.concurrent.CopyOnWriteArrayList()
        }
        list.add(attempt)
        pruneDiagnostics()
    }

    private fun pruneDiagnostics() {
        if (diagnosticWrites.incrementAndGet() % 32 != 0) return
        if (lastResponses.size > 256) {
            lastResponses.keys.take(lastResponses.size - 192).forEach { lastResponses.remove(it) }
        }
        if (attemptLog.size > 256) {
            val keys = synchronized(attemptLog) { attemptLog.keys.toList() }
            keys.take(keys.size - 192).forEach { attemptLog.remove(it) }
        }
        if (lastUsage.size > 512) lastUsage.keys.take(lastUsage.size - 384).forEach { lastUsage.remove(it) }
        if (lastReasoning.size > 512) lastReasoning.keys.take(lastReasoning.size - 384).forEach { lastReasoning.remove(it) }
    }

    /** Resolve a snapshot against the live encrypted config, never against a new profile. */
    private fun resolveSnapshot(s: ProviderSnapshot): LlmProviderConfig {
        val current = config.providers.firstOrNull { it.id == s.providerId }
            ?: throw LlmException("provider_revoked", "snapshot provider is no longer configured")
        if (!current.enabled) throw LlmException("provider_revoked", "snapshot provider is disabled")
        if (current.baseUrl.trimEnd('/') != s.baseUrl.trimEnd('/')) {
            throw LlmException("provider_endpoint_changed", "snapshot provider base URL changed")
        }
        if (current.type != "mock" && current.type != "test" &&
            !hasCredentials(current)) {
            throw LlmException("provider_revoked", "snapshot provider key was revoked")
        }
        return current.copy(
            model = s.model, temperature = s.temperature, maxOutputTokens = s.maxOutputTokens,
            maxContextTokens = s.maxContextTokens, reasoningEffort = s.reasoningEffort,
            supportsStreaming = s.supportsStreaming, supportsTools = s.supportsTools,
        )
    }

    private fun providerOverride(id: String?): LlmProviderConfig? =
        if (id == null) null else config.providers.firstOrNull { it.id == id && it.enabled }

    private fun estimatedCost(messages: List<LlmMessage>, p: LlmProviderConfig, cfg: LlmConfig = config): Double {
        val chars = messages.sumOf { it.content.length }
        val inputTokens = (chars / 4).coerceAtLeast(1)
        return inputTokens / 1_000_000.0 * p.inputUsdPer1M +
            p.maxOutputTokens.coerceAtMost(cfg.maxOutputTokens) / 1_000_000.0 * p.outputUsdPer1M
    }

    private fun keyLimit(e: LlmException): Boolean {
        val code = e.code.lowercase()
        val message = e.message.orEmpty().lowercase()
        return code in setOf("http_401", "http_402", "http_403", "http_429") ||
            listOf("quota", "limit", "credit", "insufficient", "rate limit", "too many requests").any {
                message.contains(it)
            }
    }

    /**
     * Runs one provider call with automatic API-key rotation. The first key is
     * sticky; a 401/402/403/429 or quota message puts it on a 15-minute
     * cooldown and the second key is tried immediately.
     */
    private suspend fun callProvider(
        p: LlmProviderConfig,
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)? = null,
        userId: String? = null,
        category: String = "dialog",
        sessionId: String? = null,
        cfg: LlmConfig = config,
        onToolSeen: (() -> Unit)? = null,
    ): LlmResponse {
        if (p.type == "mock" || p.type == "test") {
            return callProviderOnce(p, messages, requestId, tools, onDelta, onReasoning, userId, category, sessionId, cfg, onToolSeen)
        }
        val keys = listOf(p.apiKey, p.apiKey2).map { it.trim() }.filter { it.isNotBlank() }
        if (keys.isEmpty() && !p.requiresApiKey) {
            return callProviderOnce(
                p, messages, requestId, tools, onDelta, onReasoning, userId, category, sessionId, cfg, onToolSeen,
            )
        }
        if (keys.isEmpty()) throw LlmException("provider_revoked", "no API key configured")
        val state = keyStates.getOrPut(p.id) {
            KeyState(active = store.getSetting("llm_key_active_${p.id}")?.toIntOrNull() ?: 0)
        }
        val now = System.currentTimeMillis()
        val order = keys.indices.sortedBy { (it - state.active + keys.size) % keys.size }
        var last: Throwable? = null
        var attempted = false
        for (index in order) {
            val cooling = (state.cooldownUntil[index] ?: 0L) > now
            if (cooling && keys.size > 1) continue
            attempted = true
            try {
                val response = callProviderOnce(
                    p.copy(apiKey = keys[index]), messages, requestId, tools,
                    onDelta, onReasoning, userId, category, sessionId, cfg, onToolSeen,
                )
                if (state.active != index) {
                    state.active = index
                    store.setSetting("llm_key_active_${p.id}", index.toString())
                }
                state.cooldownUntil.remove(index)
                return response
            } catch (e: LlmException) {
                last = e
                if (keyLimit(e)) {
                    state.cooldownUntil[index] = now + 15 * 60_000L
                    metrics.inc("llm.key_limited")
                    if (keys.size > 1 && index != order.last()) {
                        metrics.inc("llm.key_switch")
                        Log.w("LlmGateway", "key limit on profile=${p.id} index=$index code=${e.code}; rotating")
                        continue
                    }
                }
                throw e
            }
        }
        if (!attempted) {
            val index = order.first()
            return callProviderOnce(
                p.copy(apiKey = keys[index]), messages, requestId, tools,
                onDelta, onReasoning, userId, category, sessionId, cfg, onToolSeen,
            )
        }
        throw last ?: LlmException("provider_revoked", "no usable API key")
    }

    private suspend fun callProviderOnce(
        p: LlmProviderConfig,
        messages: List<LlmMessage>,
        requestId: String,
        tools: List<ToolMetadata>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)? = null,
        userId: String? = null,
        category: String = "dialog",
        sessionId: String? = null,
        cfg: LlmConfig = config,
        onToolSeen: (() -> Unit)? = null,
    ): LlmResponse {
        val t0 = System.nanoTime()
        val response = when (p.type) {
            "mock", "test" -> MockProvider(p).complete(messages, tools)
            else -> OpenAiProvider(p, json, cfg, sessionId).complete(messages, tools, onDelta, onReasoning, onToolSeen)
        }
        val ms = (System.nanoTime() - t0) / 1e6
        val cost = response.tokensIn / 1_000_000.0 * p.inputUsdPer1M +
            response.tokensOut / 1_000_000.0 * p.outputUsdPer1M
        store.recordLlm(p.id, p.model, response.tokensIn, response.tokensOut, cost, requestId, userId, category)
        metrics.observe("llm.latency", ms)
        metrics.inc("llm.calls")
        metrics.inc("llm.tokens_in", response.tokensIn.toLong())
        metrics.inc("llm.tokens_out", response.tokensOut.toLong())
        return response.copy(providerId = p.id, model = p.model, costUsd = cost)
    }

    private fun checkBudget(cfg: LlmConfig = config) {
        val today = store.llmSpendToday()
        val month = store.llmSpendMonth()
        if (today >= cfg.dailyLimitUsd) {
            metrics.inc("llm.budget_exceeded")
            throw LlmBudgetExceeded("daily LLM budget exceeded: ${"%.4f".format(today)} / ${cfg.dailyLimitUsd} USD")
        }
        if (month >= cfg.monthlyLimitUsd) {
            metrics.inc("llm.budget_exceeded")
            throw LlmBudgetExceeded("monthly LLM budget exceeded: ${"%.4f".format(month)} / ${cfg.monthlyLimitUsd} USD")
        }
    }

    private fun trimMessages(messages: List<LlmMessage>, maxChars: Int): List<LlmMessage> {
        var budget = maxChars
        val out = mutableListOf<LlmMessage>()
        for (m in messages.asReversed()) {
            if (budget <= 0) break
            val content = if (m.content.length <= budget) m.content else m.content.take(budget)
            out.add(0, m.copy(content = content))
            budget -= content.length
        }
        return out.ifEmpty { listOf(LlmMessage("user", "")) }
    }

    /**
     * Optional cloud classification for ambiguous utterances. The model must
     * return strict JSON; an invalid answer is treated as "no decision".
     */
    suspend fun classifyIntent(text: String, skills: List<SkillMetadata>, requestId: String): String? {
        if (!isCloudConfigured()) return null
        val prompt = "Классифицируй запрос в один из skillId: ${skills.joinToString { it.id }}. " +
            "Верни только JSON {\"skillId\":\"...\",\"confidence\":0..1}. Запрос: $text"
        return try {
            val r = complete(listOf(LlmMessage("system", "Return strict JSON only."), LlmMessage("user", prompt)), requestId)
            val obj = json.parseToJsonElement(r.text).jsonObject
            val id = obj["skillId"]?.jsonPrimitive?.content
            val confidence = obj["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            if (confidence >= 0.7 && skills.any { it.id == id }) id else null
        } catch (_: Throwable) { null }
    }

    private fun toolSpecs(tools: List<ToolMetadata>): JsonArray = buildJsonArray {
        for (t in tools) add(buildJsonObject {
            put("type", "function")
            put("function", buildJsonObject {
                put("name", t.functionName)
                put("description", buildString {
                    append(t.description)
                    if (t.examples.isNotEmpty()) append(" Examples: ").append(t.examples.joinToString("; "))
                    if (t.sideEffects) append(" Side effects: yes.")
                })
                val schema = try {
                    if (t.jsonSchema.isNotBlank()) json.parseToJsonElement(t.jsonSchema).jsonObject else null
                } catch (_: Throwable) { null }
                put("parameters", schema ?: buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        for (p in t.parameters) put(p.name, buildJsonObject {
                            put("type", if (p.type == "integer") "integer" else if (p.type == "boolean") "boolean" else "string")
                            put("description", p.description)
                            if (p.enumValues.isNotEmpty()) put("enum", buildJsonArray { p.enumValues.forEach { add(JsonPrimitive(it)) } })
                        })
                    })
                    put("required", buildJsonArray { for (p in t.parameters) if (p.required) add(JsonPrimitive(p.name)) })
                })
            })
        })
    }

    private inner class MockProvider(private val p: LlmProviderConfig) {
        suspend fun complete(messages: List<LlmMessage>, tools: List<ToolMetadata>): LlmResponse {
            val last = messages.lastOrNull { it.role == "user" }?.content.orEmpty()
            if (last.contains("MOCK_BAD_JSON")) {
                return LlmResponse("not a json", p.id, p.model, 12, 4)
            }
            val hasToolResult = messages.any { it.role == "tool" }
            if (hasToolResult) {
                return LlmResponse("Инструмент выполнен. Итог: ${messages.lastOrNull { it.role == "tool" }?.content?.take(300)}",
                    p.id, p.model, 10, 20)
            }
            if (last.contains("MOCK_TOOL") && tools.isNotEmpty()) {
                val call = LlmToolCall(
                    id = "call_${System.currentTimeMillis()}",
                    name = tools.first().id.replace('.', '_'),
                    argumentsJson = """{"level":30}""",
                )
                return LlmResponse("", p.id, p.model, 20, 6, toolCalls = listOf(call))
            }
            if (last.contains("MOCK_FORBIDDEN_TOOL") && tools.isNotEmpty()) {
                return LlmResponse("", p.id, p.model, 20, 6, toolCalls = listOf(
                    LlmToolCall("call_forbidden", "shell_exec", """{"command":"id"}"""),
                ))
            }
            if (last.contains("MOCK_ECHO")) {
                return LlmResponse(last.substringAfter("MOCK_ECHO").trim(), p.id, p.model, last.length / 4, 12)
            }
            val answer = when {
                last.contains("MOCK_CLASSIFY") -> """{"skillId":"time","confidence":0.95}"""
                last.contains("привет", true) -> "Здравствуйте. Это тестовый ответ mock-провайдера."
                else -> "Тестовый ответ mock-провайдера. Облачная модель не настроена; локальные скиллы работают независимо."
            }
            return LlmResponse(answer, p.id, p.model, (last.length / 4).coerceAtLeast(1), (answer.length / 4).coerceAtLeast(1))
        }
    }

    /**
     * Parses a Retry-After header only for rate limits. Both delta-seconds and
     * an HTTP date are accepted; anything else falls back to the tracker's
     * default. The value is bounded so a broken header cannot park a provider.
     */
    private fun retryAfterMs(raw: String?, code: Int): Long? {
        if (code != 429 || raw.isNullOrBlank()) return null
        raw.trim().toLongOrNull()?.let { return (it * 1000).coerceIn(1_000, 15 * 60_000) }
        return try {
            val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                .parse(raw)
            ((date?.time ?: return null) - System.currentTimeMillis()).coerceIn(1_000, 15 * 60_000)
        } catch (_: Throwable) {
            null
        }
    }

    private inner class OpenAiProvider(
        private val p: LlmProviderConfig,
        private val json: Json,
        private val config: LlmConfig,
        private val sessionId: String? = null,
    ) {
        suspend fun complete(
            messages: List<LlmMessage>,
            tools: List<ToolMetadata>,
            onDelta: ((String) -> Unit)?,
            onReasoning: ((String) -> Unit)? = null,
            onToolSeen: (() -> Unit)? = null,
        ): LlmResponse = withContext(Dispatchers.IO) {
            val url = URL(p.baseUrl.trimEnd('/') + "/chat/completions")
            val conn = directConnection(url).apply {
                requestMethod = "POST"
                connectTimeout = p.connectTimeoutMs
                readTimeout = p.readTimeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "AfinaPersonalAssistant/2.2")
                for ((k, v) in p.headers) if (k.lowercase() !in setOf("authorization", "user-agent", "content-type")) {
                    setRequestProperty(k, v)
                }
                openCodeSessionHeader(p.vendor, sessionId, p.headers)?.let { setRequestProperty("x-opencode-session", it) }
                auth(p)
            }
            val streaming = onDelta != null && p.supportsStreaming
            val body = buildJsonObject {
                put("model", p.model)
                put("messages", buildJsonArray {
                    for (m in messages) add(buildJsonObject {
                        put("role", m.role)
                        if (m.content.isNotBlank() || m.toolCalls.isEmpty()) put("content", m.content)
                        m.name?.let { put("name", it) }
                        m.toolCallId?.let { put("tool_call_id", it) }
                        m.reasoningContent?.let { put("reasoning_content", it) }
                        if (m.toolCalls.isNotEmpty()) put("tool_calls", buildJsonArray {
                            for (tc in m.toolCalls) add(buildJsonObject {
                                put("id", tc.id); put("type", "function")
                                put("function", buildJsonObject { put("name", tc.name); put("arguments", tc.argumentsJson) })
                            })
                        })
                    })
                })
                put("temperature", p.temperature)
                put("max_tokens", p.maxOutputTokens.coerceAtMost(config.maxOutputTokens))
                if (tools.isNotEmpty()) put("tools", toolSpecs(tools))
                if (streaming) put("stream", true)
                ReasoningPolicy.requestEffort(p.vendor, p.model, p.reasoningEffort)?.let {
                    put("reasoning_effort", it)
                }
            }
            val job = currentCoroutineContext()[kotlinx.coroutines.Job]
            job?.invokeOnCompletion {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
            try {
                conn.outputStream.use { it.write(json.encodeToString(JsonObject.serializer(), body).toByteArray()) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val error = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty().take(500)
                    throw LlmException(
                        "http_$code", "LLM HTTP $code: $error",
                        retryable = code >= 500 || code == 429,
                        retryAfterMs = retryAfterMs(conn.getHeaderField("Retry-After"), code),
                    )
                }
                if (streaming) readStream(conn, onDelta!!, onReasoning, onToolSeen) else readJson(conn)
            } finally {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        }

        private fun readJson(conn: HttpURLConnection): LlmResponse {
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val root = json.parseToJsonElement(text).jsonObject
            val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            val message = choice?.get("message")?.jsonObject
            val content = message?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            val reasoning = message?.get("reasoning_content")?.jsonPrimitive?.contentOrNull
            val calls = message?.get("tool_calls")?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                val fn = o["function"]?.jsonObject ?: return@mapNotNull null
                LlmToolCall(
                    id = o["id"]?.jsonPrimitive?.contentOrNull ?: "call",
                    name = fn["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    argumentsJson = fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}",
                )
            } ?: emptyList()
            val usage = root["usage"]?.jsonObject
            return LlmResponse(
                text = content, providerId = p.id, model = p.model,
                tokensIn = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: estimate(messagesLength = content.length),
                tokensOut = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: (content.length / 4),
                toolCalls = calls, rawProvider = text.take(1000),
                reasoningContent = reasoning,
                finishReason = choice?.get("finish_reason")?.jsonPrimitive?.contentOrNull ?: "",
            )
        }

        private fun readStream(
            conn: HttpURLConnection,
            onDelta: (String) -> Unit,
            onReasoning: ((String) -> Unit)?,
            onToolSeen: (() -> Unit)? = null,
        ): LlmResponse {
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            val text = StringBuilder()
            val reasoning = StringBuilder()
            val calls = linkedMapOf<Int, Triple<String, String, StringBuilder>>()
            var tokensIn = 0
            var tokensOut = 0
            var finishReason = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") break
                try {
                    val root = json.parseToJsonElement(data).jsonObject
                    val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                    if (choice != null) {
                        val delta = choice["delta"]?.jsonObject
                        if (delta != null) {
                            delta["content"]?.jsonPrimitive?.contentOrNull?.let { piece ->
                                text.append(piece); onDelta(piece)
                            }
                            delta["reasoning_content"]?.jsonPrimitive?.contentOrNull?.let {
                                reasoning.append(it); onReasoning?.invoke(it)
                            }
                            delta["reasoning"]?.jsonPrimitive?.contentOrNull?.let {
                                reasoning.append(it); onReasoning?.invoke(it)
                            }
                            delta["tool_calls"]?.jsonArray?.forEach { el ->
                                onToolSeen?.invoke()
                                val o = el.jsonObject
                                val idx = o["index"]?.jsonPrimitive?.intOrNull ?: 0
                                val fn = o["function"]?.jsonObject
                                val prev = calls[idx]
                                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: prev?.first ?: "call"
                                val name = fn?.get("name")?.jsonPrimitive?.contentOrNull ?: prev?.second ?: ""
                                val args = StringBuilder(prev?.third ?: StringBuilder())
                                fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { args.append(it) }
                                calls[idx] = Triple(id, name, args)
                            }
                        }
                        choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { finishReason = it }
                    }
                    root["usage"]?.jsonObject?.let { u ->
                        tokensIn = u["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: tokensIn
                        tokensOut = u["completion_tokens"]?.jsonPrimitive?.intOrNull ?: tokensOut
                    }
                } catch (_: Throwable) {}
            }
            if (tokensOut == 0) tokensOut = text.length / 4
            return LlmResponse(
                text.toString(), p.id, p.model, tokensIn, tokensOut,
                toolCalls = calls.map { (_, v) -> LlmToolCall(v.first, v.second, v.third.toString()) },
                reasoningContent = reasoning.toString().takeIf { it.isNotEmpty() },
                finishReason = finishReason,
            )
        }

        private fun estimate(messagesLength: Int): Int = messagesLength / 4
    }
}

/** Keep the instructions, current request and every tool_call_id together.
 * Spend spare space on recent history only after reserving the active turn.
 *
 * Priority: current request -> core system rules -> tool-call/result pairs ->
 * allowed memory context -> recent history. Secondary memory context is
 * trimmed before short tool results can be reduced to an unreadable prefix. */
internal fun trimAgentMessages(messages: List<LlmMessage>, maxChars: Int): List<LlmMessage> {
    val user = messages.indexOfLast { it.role == "user" }
    if (user < 1 || messages.first().role != "system") throw LlmException("agent_context", "missing system or user")
    val system = messages.first()
    val current = messages[user]
    val steps = messages.drop(user + 1)
    var budget = maxChars - current.content.length
    if (budget < 1) throw LlmException("agent_context", "request exceeds agent context")

    val marker = dev.afina.core.personality.AssistantPrompt.CONTEXT_MARKER
    val markerAt = system.content.indexOf(marker)
    val fullCore = if (markerAt >= 0) system.content.substring(0, markerAt) else system.content
    val contextData = if (markerAt >= 0) system.content.substring(markerAt + marker.length) else null
    val coreFits: Boolean
    if (contextData != null) {
        // Memory context is expendable: keep the full rule block and preserve
        // meaningful room for the active tool result before trimming context.
        val minStepReserve = steps.sumOf { minOf(it.content.length, STEP_MIN_CHARS) }
        coreFits = fullCore.length + minStepReserve <= budget
    } else {
        coreFits = fullCore.length <= budget - steps.size
    }
    val coreLimit = when {
        coreFits -> fullCore.length
        steps.isEmpty() -> budget
        else -> maxOf(1, budget * 2 / 3)
    }
    val core = fullCore.take(coreLimit)
    val coreTruncated = core.length < fullCore.length
    budget -= core.length

    // Give tool results and tool-call steps meaningful space before optional memory context.
    val stepBudget = minOf(steps.sumOf { it.content.length }, budget)
    val stepLimits = allocateStepLimits(steps, stepBudget)
    val reduced = steps.mapIndexed { index, step ->
        val limit = stepLimits[index]
        step.copy(content = if (limit >= step.content.length) step.content else clipMiddle(step.content, limit))
    }
    budget -= reduced.sumOf { it.content.length }

    val systemContent = buildString {
        append(core)
        if (!coreTruncated && contextData != null && budget > 0) {
            val tailMatch = TOOL_COUNTER_REGEX.find(contextData)
            val tail = tailMatch?.value ?: ""
            val body = if (tailMatch != null) contextData.removeSuffix(tail) else contextData
            val overhead = marker.length + tail.length
            if (budget > overhead) {
                val bodyBudget = budget - overhead
                append(marker)
                append(body.take(bodyBudget))
                append(tail)
            }
        }
    }
    val contextSpent = systemContent.length - core.length
    budget -= contextSpent

    val history = mutableListOf<LlmMessage>()
    for (i in user - 1 downTo 1) {
        if (budget <= 0) break
        val message = messages[i]
        val text = message.content.take(minOf(budget, message.content.length))
        history += message.copy(content = text)
        budget -= text.length
    }
    return listOf(system.copy(content = systemContent)) + history.asReversed() + current + reduced
}

private const val STEP_MIN_CHARS = 32
private val TOOL_COUNTER_REGEX = Regex("\\nTool calls used: \\d+/\\d+\\.$")

/** Fairly distributes a step-content budget: short results stay intact, long ones split evenly. */
private fun allocateStepLimits(steps: List<LlmMessage>, budget: Int): IntArray {
    val limits = IntArray(steps.size)
    var remaining = budget.coerceAtLeast(0)
    val active = steps.indices.filter { steps[it].content.isNotEmpty() }.toMutableList()
    while (remaining > 0 && active.isNotEmpty()) {
        val share = remaining / active.size
        if (share == 0) {
            var i = 0
            while (remaining > 0 && i < active.size) {
                limits[active[i]]++
                remaining--
                i++
            }
            break
        }
        for (idx in active) {
            val need = steps[idx].content.length - limits[idx]
            val add = minOf(need, share)
            if (add > 0) {
                limits[idx] += add
                remaining -= add
            }
        }
        active.removeAll { limits[it] >= steps[it].content.length }
    }
    return limits
}

/** Keeps both ends of a clipped result so IDs and final status survive. */
private fun clipMiddle(text: String, limit: Int): String {
    if (limit >= text.length) return text
    if (limit <= 0) return ""
    if (limit == 1) return text.take(1)
    val head = (limit - 1) / 2
    val tail = limit - 1 - head
    return text.take(head) + "…" + text.takeLast(tail)
}
