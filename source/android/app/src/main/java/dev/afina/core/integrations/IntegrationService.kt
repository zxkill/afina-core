package dev.afina.core.integrations

import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.CatalogResponse
import dev.afina.core.model.IntegrationDto
import dev.afina.core.model.IntegrationHealthDto
import dev.afina.core.model.ToolInfoDto
import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.OffsetDateTime

/**
 * Per-user view of installed modules. Builtin modules are in the package and
 * cannot be removed; users may disable them and the tool runtime stops exposing
 * them to the assistant. The administrator never sees another user's modules.
 */
class IntegrationService(
    private val store: CoreStore,
    private val runtime: ToolRuntime,
    private val oauth: OAuthService? = null,
) {

    fun ensureDefaults(userId: String) {
        for (module in runtime.modules().filter { runtime.isInstalledFor(userId, it.manifest.id) }) {
            store.ensureUserIntegration(
                userId, module.manifest.id, module.manifest.version, module.manifest.defaultEnabled,
            )
        }
    }

    fun list(userId: String): List<IntegrationDto> {
        ensureDefaults(userId)
        val rows = store.listUserIntegrations(userId).associateBy { it.moduleId }
        return runtime.modules().filter { runtime.isInstalledFor(userId, it.manifest.id) }.map { module ->
            val manifest = module.manifest
            val row = rows[manifest.id]
            val enabled = row?.enabled ?: true
            IntegrationDto(
                id = manifest.id,
                name = manifest.name,
                version = manifest.version,
                author = manifest.author,
                description = manifest.description,
                category = manifest.category,
                type = manifest.type,
                permissions = (manifest.permissions + module.tools.flatMap { it.permissions }).distinct(),
                enabled = enabled,
                status = when {
                    !enabled -> "disabled"
                    !row?.lastError.isNullOrBlank() -> "error"
                    else -> "connected"
                },
                lastError = row?.lastError,
                official = manifest.official,
                installed = true,
                tools = module.tools.map { it.tool.name },
                settingsSchema = manifest.settings,
                settings = row?.settingsJson?.let { parseObject(it) },
                secretFields = secretFields(userId, manifest.id),
                oauthSupported = manifest.auth != null,
                authorized = oauth?.isAuthorized(userId, manifest.id) ?: false,
                canRemove = manifest.type in setOf("http", "dex"),
            )
        }
    }

    fun setEnabled(userId: String, moduleId: String, enabled: Boolean): IntegrationDto? {
        if (!runtime.isInstalledFor(userId, moduleId)) return null
        store.ensureUserIntegration(userId, moduleId, runtime.module(moduleId)!!.manifest.version)
        store.updateUserIntegration(
            userId, moduleId,
            enabled = enabled,
            status = if (enabled) "connected" else "disabled",
            clearError = enabled,
        )
        return list(userId).firstOrNull { it.id == moduleId }
    }

    suspend fun health(userId: String, moduleId: String): IntegrationHealthDto? {
        if (!runtime.isInstalledFor(userId, moduleId)) return null
        val module = runtime.module(moduleId) ?: return null
        store.ensureUserIntegration(userId, moduleId, module.manifest.version)
        val enabled = store.getUserIntegration(userId, moduleId)?.enabled ?: true
        if (!enabled) {
            store.updateUserIntegration(userId, moduleId, status = "disabled", clearError = true)
            return IntegrationHealthDto(moduleId, false, "disabled", "Модуль отключён пользователем")
        }
        val result = module.builtin?.health()
            ?: ToolCallResult(false, "Модуль этого типа пока не поддерживается.", errorCode = "module_error")
        store.updateUserIntegration(
            userId, moduleId,
            status = if (result.ok) "connected" else "error",
            lastError = if (result.ok) null else result.text.take(300),
            clearError = result.ok,
        )
        return IntegrationHealthDto(moduleId, result.ok, if (result.ok) "connected" else "error", result.text)
    }

    /**
     * Saves module settings. Fields marked `"format": "password"` in the
     * manifest schema are moved into the encrypted per-user secrets blob and
     * never stored in settings_json or returned to the client.
     */
    fun updateSettings(userId: String, moduleId: String, incoming: kotlinx.serialization.json.JsonObject): IntegrationDto? {
        if (!runtime.isInstalledFor(userId, moduleId)) return null
        val module = runtime.module(moduleId) ?: return null
        store.ensureUserIntegration(userId, moduleId, module.manifest.version)
        val passwordNames = passwordFieldNames(module.manifest)
        val nonSecret = kotlinx.serialization.json.JsonObject(
            incoming.filterKeys { it !in passwordNames },
        )
        val current = store.getUserIntegration(userId, moduleId)
        val merged = kotlinx.serialization.json.JsonObject(
            (parseObject(current?.settingsJson).orEmpty() + nonSecret),
        )
        store.updateUserIntegration(userId, moduleId, settingsJson = merged.toString())

        val passwordValues = incoming.filterKeys { it in passwordNames && it.isNotBlank() }
        if (passwordValues.isNotEmpty()) {
            val existingSecrets = parseObject(store.loadIntegrationSecrets(userId, moduleId)).orEmpty().toMutableMap()
            existingSecrets.putAll(passwordValues)
            store.saveIntegrationSecrets(
                userId, moduleId,
                kotlinx.serialization.json.JsonObject(existingSecrets).toString(),
            )
        }
        return list(userId).firstOrNull { it.id == moduleId }
    }

    private fun passwordFieldNames(manifest: ModuleManifest): Set<String> {
        val schema = manifest.settings as? kotlinx.serialization.json.JsonObject ?: return emptySet()
        val properties = schema["properties"] as? kotlinx.serialization.json.JsonObject ?: return emptySet()
        return properties.entries.mapNotNull { (name, value) ->
            val format = (value as? kotlinx.serialization.json.JsonObject)
                ?.get("format")
                ?.jsonPrimitive
                ?.contentOrNull
            if (format == "password") name else null
        }.toSet()
    }

    private fun secretFields(userId: String, moduleId: String): List<String> =
        parseObject(store.loadIntegrationSecrets(userId, moduleId))?.keys?.sorted().orEmpty()

    private fun parseObject(raw: String?): kotlinx.serialization.json.JsonObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            ModuleManifests.json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject
        }.getOrNull()
    }

    fun tools(principal: AuthenticatedPrincipal, userId: String?, deviceId: String): List<ToolInfoDto> =
        runtime.available(principal, userId, deviceId, directClient = true).map { descriptor ->
            ToolInfoDto(
                id = descriptor.id,
                moduleId = descriptor.moduleId,
                name = descriptor.tool.name,
                description = descriptor.tool.description,
                permissions = descriptor.permissions,
                confirmation = descriptor.tool.confirmation,
                risk = descriptor.risk.name.lowercase(),
                enabled = runtime.isToolAllowed(userId, descriptor.id),
                args = descriptor.tool.args,
            )
        }

    /**
     * The official registry fills this at stage 3. Until then the catalog is
     * intentionally empty: installing arbitrary HTTP modules before the runtime
     * verifies signatures would violate the security rules.
     */
    fun catalog(): CatalogResponse = CatalogResponse(
        updatedAt = OffsetDateTime.now().toString(),
        modules = emptyList(),
        message = "Каталог модулей появится в следующем обновлении. Сейчас доступны встроенные модули.",
    )
}
