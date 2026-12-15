package dev.afina.core.integrations

import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.Operation
import dev.afina.core.model.PermissionDecision
import dev.afina.core.model.ResourceRef
import dev.afina.core.model.Risk
import dev.afina.core.security.PermissionManager
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Arguments and identity for one tool call. Secrets never enter this object. */
data class ToolCallContext(
    val requestId: String,
    val principal: AuthenticatedPrincipal,
    val userId: String?,
    val deviceId: String,
    val request: CoreRequest?,
    val sessionId: String?,
    val args: JsonObject,
    val intent: String? = null,
    val confirmed: Boolean = false,
    val cloudTarget: Boolean = false,
    /** Sends a device tool call to the connected client and waits for its result. */
    val clientTool: (suspend (deviceId: String, tool: String, args: JsonObject, timeoutMs: Long) -> JsonObject?)? = null,
    /** Non-secret module settings for the current user. */
    val settings: JsonObject? = null,
    /** Decrypted module secrets for the current user. Never log or return them. */
    val secrets: JsonObject? = null,
)

data class ToolCallResult(
    val ok: Boolean,
    val text: String,
    val data: JsonElement? = null,
    /** Long text for the chat; [text] stays the short spoken phrase. */
    val displayText: String? = null,
    /** Tool result for the model (may include ids the user must not see). */
    val modelText: String? = null,
    val errorCode: String? = null,
    val needsConfirmation: Boolean = false,
    val confirmationPrompt: String? = null,
) {
    /**
     * Binary compatibility for modules built against SDK v1 before 0.7.5.
     * Hidden from Kotlin sources; the JVM constructor stays for old DEX files.
     */
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        ok: Boolean,
        text: String,
        data: JsonElement? = null,
        errorCode: String? = null,
        needsConfirmation: Boolean = false,
        confirmationPrompt: String? = null,
    ) : this(ok, text, data, null, null, errorCode, needsConfirmation, confirmationPrompt)

    /** Binary compatibility for modules built before 0.7.10 (with displayText). */
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        ok: Boolean,
        text: String,
        data: JsonElement? = null,
        displayText: String? = null,
        errorCode: String? = null,
        needsConfirmation: Boolean = false,
        confirmationPrompt: String? = null,
    ) : this(ok, text, data, displayText, null, errorCode, needsConfirmation, confirmationPrompt)

    companion object {
        fun failure(code: String, text: String) = ToolCallResult(false, text, errorCode = code)
        fun confirmation(prompt: String) =
            ToolCallResult(false, prompt, errorCode = "confirmation_required", needsConfirmation = true, confirmationPrompt = prompt)
    }
}

/**
 * A module that runs in the core process. HTTP/MCP modules are added by the
 * integration package at a later stage; the builtin modules cover time, weather
 * and memory from day one.
 */
interface BuiltinModule {
    val manifest: ModuleManifest

    /** Module-specific authorization (ownership, scopes, step-up). */
    suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? = null

    fun confirmationPrompt(context: ToolCallContext, tool: ToolManifest): String =
        "Подтвердите действие «${tool.description.ifBlank { tool.name }}»."

    suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult

    suspend fun health(): ToolCallResult = ToolCallResult(true, "ok")
}

data class ToolDescriptor(
    val moduleId: String,
    val tool: ToolManifest,
    val manifest: ModuleManifest,
    val risk: Risk,
    val timeoutMs: Long,
    val sideEffects: Boolean,
) {
    /** Stable internal id: module:tool. */
    val id: String get() = "$moduleId:${tool.name}"
    val functionName: String get() = tool.name.replace('.', '_')
    val permissions: List<String>
        get() = (manifest.permissions + tool.permissions).distinct()
}

data class RegisteredModule(
    val manifest: ModuleManifest,
    val builtin: BuiltinModule?,
    val tools: List<ToolDescriptor>,
)

/**
 * The only path from the assistant to a tool.
 *
 * Order of checks: registry -> module enabled -> per-user tool permission ->
 * generic permission policy -> module authorization -> JSON Schema -> timeout ->
 * audit. Errors are returned as codes, never as exceptions, so the dialog can
 * explain what happened without leaking arguments or secrets.
 */
class ToolRuntime(
    private val store: CoreStore,
    private val permissions: PermissionManager,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val accessLocked: () -> Boolean = { false },
) {
    @Volatile private var modules: Map<String, RegisteredModule> = emptyMap()
    private val windows = ConcurrentHashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun register(module: BuiltinModule, replace: Boolean = false) {
        val manifest = ModuleManifests.requireValid(module.manifest)
        require(replace || !modules.containsKey(manifest.id)) { "module already registered: ${manifest.id}" }
        val descriptors = manifest.tools.map { tool ->
            val scopes = tool.permissions
            val risk = when {
                scopes.any { it.contains("delete") } -> dev.afina.core.model.Risk.MEDIUM
                scopes.any { it.contains("write") || it.contains("control") } -> dev.afina.core.model.Risk.MEDIUM
                else -> dev.afina.core.model.Risk.LOW
            }
            ToolDescriptor(
                moduleId = manifest.id,
                tool = tool,
                manifest = manifest,
                risk = risk,
                timeoutMs = (tool.timeoutMs ?: 5000).coerceIn(500, 30_000),
                sideEffects = tool.confirmation != "never" || scopes.any {
                    it.contains("write") || it.contains("delete") || it.contains("control")
                },
            )
        }
        modules = modules + (manifest.id to RegisteredModule(manifest, module, descriptors))
    }

    fun module(id: String): RegisteredModule? = modules[id]
    fun modules(): List<RegisteredModule> = modules.values.toList()
    fun descriptors(): List<ToolDescriptor> = modules.values.flatMap { it.tools }

    @Synchronized
    fun unregister(moduleId: String) {
        modules = modules - moduleId
    }

    fun descriptor(toolId: String): ToolDescriptor? =
        modules.values.asSequence().flatMap { it.tools.asSequence() }.firstOrNull { it.id == toolId }

    /** Human title from the manifest; old modules fall back to their module name. */
    fun titleFor(toolRef: String): String? {
        val descriptor = descriptors().firstOrNull { d ->
            d.id == toolRef || d.tool.name == toolRef || d.functionName == toolRef ||
                d.tool.title == toolRef || "${d.manifest.name}: ${d.tool.name}" == toolRef
        } ?: return null
        return toolTitle(descriptor.manifest, descriptor.tool)
    }

    /** Tools that need a signed-in user: new flag or legacy personal scopes. */
    private fun needsUser(descriptor: ToolDescriptor): Boolean =
        toolRequiresUser(descriptor.manifest, descriptor.permissions)

    /** Tools the current user/device may call; used to build the LLM tool list. */
    fun available(
        principal: AuthenticatedPrincipal, userId: String?, deviceId: String, directClient: Boolean = false,
    ): List<ToolDescriptor> {
        // One denied-tool query and one module-enabled check per module keep the
        // selection linear in the number of tools. Execution repeats the full
        // permission check, so a cached list never authorizes an actual call.
        val denied = userId?.let { store.deniedToolIds(it) }.orEmpty()
        val enabled = HashMap<String, Boolean>()
        return descriptors().filter { d ->
            if (!directClient && "client.direct" in d.permissions) return@filter false
            val moduleEnabled = enabled.getOrPut(d.moduleId) { isModuleEnabled(userId, d.moduleId) }
            if (!moduleEnabled) return@filter false
            if (d.id in denied) return@filter false
            if (needsUser(d) && userId == null) return@filter false
            if (d.permissions.any { it.startsWith("device.") } && deviceId.isBlank()) return@filter false
            if (d.manifest.type == "device") {
                val module = module(d.moduleId)?.builtin as? DeviceModule
                if (module?.supportsDevice(deviceId, d.tool.name) != true) return@filter false
            }
            val decision = permissions.check(
                principal, null, Operation.EXECUTE,
                ResourceRef("tool", deviceId = deviceId, risk = d.risk),
            )
            decision.allowed || decision.requiresConfirmation
        }
    }

    fun isModuleEnabled(userId: String?, moduleId: String): Boolean {
        val manifest = module(moduleId)?.manifest ?: return false
        val effectiveUser = userId ?: when (manifest.type) {
            "builtin", "device" -> return manifest.defaultEnabled
            "dex" -> if (manifest.permissions.all { it == "public" }) store.firstAdmin()?.userId else null
            else -> null
        } ?: return false
        if (!isInstalledFor(effectiveUser, moduleId)) return false
        return store.getUserIntegration(effectiveUser, moduleId)?.enabled ?: manifest.defaultEnabled
    }

    fun isInstalledFor(userId: String, moduleId: String): Boolean =
        when (module(moduleId)?.manifest?.type) {
            "builtin", "device" -> true
            "dex" -> store.getSetting("catalog_installed:$userId:$moduleId") == "1"
            "http" -> store.getUserIntegration(userId, moduleId) != null
            else -> false
        }

    fun isToolAllowed(userId: String?, toolId: String): Boolean {
        if (userId == null) return true
        return store.isToolAllowed(userId, toolId)
    }

    suspend fun execute(
        principal: AuthenticatedPrincipal,
        toolId: String,
        args: JsonObject,
        requestId: String,
        request: CoreRequest? = null,
        sessionId: String? = null,
        intent: String? = null,
        confirmed: Boolean = false,
        cloudTarget: Boolean = false,
        directClient: Boolean = false,
        clientTool: (suspend (deviceId: String, tool: String, args: JsonObject, timeoutMs: Long) -> JsonObject?)? = null,
    ): ToolCallResult {
        val started = clock()
        val descriptor = descriptor(toolId)
            ?: return ToolCallResult.failure("tool_not_registered", "Инструмент не зарегистрирован.")
        val module = modules[descriptor.moduleId]
            ?: return ToolCallResult.failure("tool_not_registered", "Модуль не зарегистрирован.")
        val userId = principal.userId ?: request?.effectiveUserId
        if (accessLocked()) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("locked", "Афина заблокирована. Разблокируйте её на дашборде."), args)
        }
        if (needsUser(descriptor) && userId == null) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("user_required", "Войдите в аккаунт, чтобы работать с личными данными."), args)
        }
        if ("client.direct" in descriptor.permissions && (!directClient || request != null || cloudTarget)) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("permission_denied", "Требуется прямой вызов из клиента."), args)
        }
        if (!isModuleEnabled(userId, descriptor.moduleId)) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("permission_denied", "Модуль «${descriptor.manifest.name}» отключён."), args)
        }
        if (!isToolAllowed(userId, descriptor.id)) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("permission_denied", "Инструмент отключён в настройках."), args)
        }
        if (!allowCall("${userId ?: principal.deviceId}:${descriptor.id}")) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("rate_limited", "Слишком много вызовов инструмента. Подождите минуту."), args)
        }

        val generic = permissions.check(
            principal, request?.speakerIdentity?.status, Operation.EXECUTE,
            ResourceRef("tool", deviceId = principal.deviceId, risk = descriptor.risk),
        )
        if (!generic.allowed) {
            if (generic.requiresConfirmation && !confirmed) {
                return audit(descriptor, principal, userId, requestId, started,
                    ToolCallResult.confirmation("Подтвердите действие на авторизованном клиенте."), args)
            }
            if (!generic.requiresConfirmation) {
                return audit(descriptor, principal, userId, requestId, started,
                    ToolCallResult.failure("permission_denied", "Недостаточно прав для этого инструмента."), args)
            }
        }

        val context = ToolCallContext(
            requestId = requestId,
            principal = principal,
            userId = userId,
            deviceId = principal.deviceId,
            request = request,
            sessionId = sessionId,
            args = args,
            intent = intent,
            confirmed = confirmed,
            cloudTarget = cloudTarget,
            clientTool = clientTool,
            settings = userId?.let { store.getUserIntegration(it, descriptor.moduleId)?.settingsJson }
                ?.let { parseObject(it) },
            secrets = userId?.let { store.loadIntegrationSecrets(it, descriptor.moduleId) }
                ?.let { parseObject(it) },
        )

        val builtin = module.builtin
            ?: return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("module_error", "Модуль этого типа пока не поддерживается."), args)

        val authorized = try {
            builtin.authorize(context, descriptor.tool)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("authorization_failed", "Не удалось проверить доступ к инструменту."), args)
        }
        if (authorized != null && !authorized.allowed) {
            if (authorized.requiresConfirmation && !confirmed) {
                return audit(descriptor, principal, userId, requestId, started,
                    ToolCallResult.confirmation(builtin.confirmationPrompt(context, descriptor.tool)), args)
            }
            if (!authorized.requiresConfirmation) {
                return audit(descriptor, principal, userId, requestId, started,
                    ToolCallResult.failure("permission_denied", "Недостаточно прав для этого действия."), args)
            }
        }
        if (descriptor.tool.confirmation == "always" && !confirmed) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.confirmation(builtin.confirmationPrompt(context, descriptor.tool)), args)
        }

        val validated = JsonSchema.validate(args, descriptor.tool.args)
        if (!validated.ok) {
            return audit(descriptor, principal, userId, requestId, started,
                ToolCallResult.failure("invalid_args", "Неверный параметр: ${validated.error}"), args)
        }
        val safeContext = context.copy(args = validated.value as? JsonObject ?: args)

        var attempt = 0
        val attempts = if (descriptor.sideEffects) 1 else 2
        var last: ToolCallResult
        while (true) {
            attempt++
            last = try {
                withTimeout(descriptor.timeoutMs) { builtin.execute(safeContext, descriptor.tool) }
            } catch (e: TimeoutCancellationException) {
                ToolCallResult.failure("timeout", "Инструмент не ответил вовремя.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ToolCallResult.failure("module_error", (e.message ?: e.javaClass.simpleName).take(300))
            }
            if (last.ok || last.needsConfirmation || attempt >= attempts) break
            delay(120)
        }
        return audit(descriptor, principal, userId, requestId, started, last, args)
    }

    private fun audit(
        descriptor: ToolDescriptor,
        principal: AuthenticatedPrincipal,
        userId: String?,
        requestId: String,
        started: Long,
        result: ToolCallResult,
        args: JsonObject,
    ): ToolCallResult {
        try {
            store.toolAudit(
                userId = userId,
                deviceId = principal.deviceId,
                moduleId = descriptor.moduleId,
                toolId = descriptor.id,
                requestId = requestId,
                startedAt = started,
                finishedAt = clock(),
                ok = result.ok,
                errorCode = result.errorCode,
                argsHash = sha256(args.toString()),
            )
        } catch (_: Throwable) {
            // Audit must never break a tool call; the failure is visible in logs
            // if the database is unavailable for a longer period.
        }
        return result
    }

    private fun allowCall(key: String, limit: Int = 30, windowMs: Long = 60_000): Boolean {
        val now = clock()
        val deque = windows.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            while (deque.isNotEmpty() && now - deque.first() > windowMs) deque.removeFirst()
            if (deque.size >= limit) return false
            deque.addLast(now)
            return true
        }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun parseObject(raw: String): JsonObject? =
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    /** Number of tool calls recorded since the given epoch millisecond. */
    fun callsSince(since: Long): Int = store.countToolAudit(since)

    fun recentAudit(limit: Int = 50): List<Map<String, Any?>> = store.listToolAudit(limit)

    /** Helper for HTTP-facing tools: read an optional string argument. */
    fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (this[name] as? JsonPrimitive)?.content

    fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.content?.toLongOrNull()

    fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.content?.toIntOrNull()
}
