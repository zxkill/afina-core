package dev.afina.core.integrations

import android.content.Context
import dev.afina.core.BuildConfig
import dev.afina.core.model.CatalogModuleDto
import dev.afina.core.model.CatalogResponse
import dev.afina.core.model.InstallResponse
import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL

/**
 * Official/third-party registry browser. Supported sources are HTTPS JSON
 * registries; installing from a URL is restricted to public hosts (no LAN or
 * localhost) to avoid SSRF through the module catalog.
 */
class RegistryService(
    private val context: Context,
    private val store: CoreStore,
    private val installer: ModuleInstaller,
    private val runtime: ToolRuntime,
) {
    private val json = ModuleManifests.json
    private val defaultRegistry =
        "https://raw.githubusercontent.com/${BuildConfig.RELEASE_REPOSITORY}/main/modules/registry.json"
    @Volatile private var cache: Pair<Long, CatalogResponse>? = null

    fun catalog(userId: String, force: Boolean = false): CatalogResponse {
        val cached = cache
        if (!force && cached != null && System.currentTimeMillis() - cached.first < 5 * 60_000) {
            return cached.second.forUser(userId)
        }
        val url = store.getSetting("integration_registry_url")?.takeIf { it.isNotBlank() } ?: defaultRegistry
        val response = try {
            val root = fetchJson(url, 512 * 1024)
                ?: (if (url == defaultRegistry) context.assets.open("registry.json").bufferedReader().use {
                    json.parseToJsonElement(it.readText()).jsonObject
                } else null)
                ?: return CatalogResponse(
                    updatedAt = "",
                    modules = emptyList(),
                    message = "Не удалось получить реестр $url. Проверьте интернет или добавьте свой реестр.",
                )
            val modules = (root["modules"] as? JsonArray)?.mapNotNull { element ->
                val metadata = element as? JsonObject ?: return@mapNotNull null
                val release = metadata["executable"] as? JsonObject
                val o = if (release != null) JsonObject(metadata + release) else metadata
                val id = o.string("id")
                CatalogModuleDto(
                    id = id,
                    name = o.string("name"),
                    version = o.string("version"),
                    author = o.string("author"),
                    description = o.string("description"),
                    category = o.string("category").ifBlank { "other" },
                    permissions = (o["permissions"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                    official = o["official"]?.jsonPrimitive?.contentOrNull == "true",
                    installed = false,
                    manifestUrl = o.string("manifestUrl").ifBlank { null },
                    packageUrl = o.string("packageUrl").ifBlank { null },
                    sha256 = o.string("sha256").ifBlank { null },
                    signature = o.string("signature").ifBlank { null },
                    minServerVersion = o.string("minServerVersion").ifBlank { null },
                    repositoryUrl = o.string("repositoryUrl").ifBlank { null },
                )
            }.orEmpty()
            CatalogResponse(
                name = root.string("name").ifBlank { "Афина" },
                updatedAt = root.string("updatedAt"),
                modules = modules,
            )
        } catch (e: Throwable) {
            CatalogResponse(
                updatedAt = "",
                modules = emptyList(),
                message = "Реестр недоступен: ${e.message ?: "сеть"}",
            )
        }
        cache = System.currentTimeMillis() to response
        return response.forUser(userId)
    }

    private fun CatalogResponse.forUser(userId: String) =
        copy(modules = modules.map {
            val installed = runtime.isInstalledFor(userId, it.id)
            val installedVersion = runtime.module(it.id)?.manifest?.version?.takeIf { installed }
            it.copy(installed = installed, installedVersion = installedVersion,
                updateAvailable = installedVersion != null && compareModuleVersions(installedVersion, it.version) < 0)
        })

    fun installFromCatalog(userId: String, moduleId: String, preserveEnabled: Boolean = false): InstallResponse {
        // Always refresh before installing: a 5-minute cache must not reinstall
        // the previous version right after a module release.
        val item = catalog(userId, force = true).modules.firstOrNull { it.id == moduleId }
            ?: return InstallResponse(false, "Модуля нет в каталоге.")
        val manifest = item.manifestUrl ?: return InstallResponse(false, "В каталоге отсутствует манифест.")
        return installFromUrl(userId, manifest, item.packageUrl, item.sha256, item.signature, item.official,
            expectedId = item.id, expectedVersion = item.version, enable = !preserveEnabled && !item.installed)
    }

    fun addRegistry(url: String): Boolean {
        val trimmed = url.trim()
        if (!isSafeUrl(trimmed)) return false
        store.setSetting("integration_registry_url", trimmed)
        cache = null
        return true
    }

    fun installFromUrl(
        userId: String,
        manifestUrl: String,
        packageUrl: String?,
        sha256: String?,
        signature: String?,
        official: Boolean,
        expectedId: String? = null,
        expectedVersion: String? = null,
        enable: Boolean = true,
    ): InstallResponse {
        if (!isSafeUrl(manifestUrl)) {
            return InstallResponse(false, "manifestUrl должен быть публичным https-адресом.")
        }
        val manifestBytes = fetchBytes(manifestUrl, 256 * 1024, redirects = 3)
            ?: return InstallResponse(false, "Не удалось скачать манифест.")
        val packageBytes = if (!packageUrl.isNullOrBlank()) {
            if (!isSafeUrl(packageUrl)) return InstallResponse(false, "packageUrl должен быть публичным https-адресом.")
            val bytes = fetchBytes(packageUrl, MAX_PACKAGE_BYTES, redirects = 3)
                ?: return InstallResponse(false, "Не удалось скачать пакет.")
            if (!sha256.isNullOrBlank()) {
                if (!shaMatches(bytes, sha256)) {
                    return InstallResponse(false, "SHA-256 пакета не совпадает.")
                }
            }
            bytes
        } else null
        val result = if (packageBytes != null) {
            installer.installFromZip(packageBytes, official, signature, userId, manifestBytes, expectedId, expectedVersion, enable)
        } else {
            if (!sha256.isNullOrBlank() && !shaMatches(manifestBytes, sha256)) {
                return InstallResponse(false, "SHA-256 манифеста не совпадает.")
            }
            installer.installFromManifest(manifestBytes, official, signature, userId, expectedId, expectedVersion)
        }
        return InstallResponse(
            installed = result.ok,
            message = result.message,
            moduleId = result.manifest?.id,
            signatureOk = result.signatureOk,
        )
    }

    private fun shaMatches(bytes: ByteArray, expected: String): Boolean =
        sha256(bytes).equals(expected, ignoreCase = true)

    private fun fetchJson(url: String, limit: Int): JsonObject? {
        val text = fetchText(url, limit) ?: return null
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun fetchText(url: String, limit: Int): String? {
        val bytes = fetchBytes(url, limit) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun fetchBytes(url: String, limit: Int, redirects: Int = 0): ByteArray? {
        if (!isSafeUrl(url)) return null
        return try {
            val conn = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 7_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/json, application/zip, */*")
            conn.instanceFollowRedirects = false
            try {
                val code = conn.responseCode
                if (code in 300..399 && redirects > 0) {
                    val location = conn.getHeaderField("Location") ?: return null
                    return fetchBytes(URL(URL(url), location).toString(), limit, redirects - 1)
                }
                if (code !in 200..299 || conn.contentLengthLong > limit) return null
                conn.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        if (out.size() + read > limit) return null
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            } finally { conn.disconnect() }
        } catch (_: Throwable) {
            null
        }
    }

    /** Rejects localhost, private, link-local and metadata endpoints. */
    fun isSafeUrl(raw: String): Boolean {
        val url = runCatching { URL(raw) }.getOrNull() ?: return false
        if (url.protocol != "https" || url.userInfo != null) return false
        val host = url.host.lowercase()
        if (host == "localhost" || host.endsWith(".local") || host == "0.0.0.0") return false
        val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
        for (address in addresses) {
            if (address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isAnyLocalAddress ||
                address.isMulticastAddress
            ) return false
        }
        return true
    }

    private fun JsonObject.string(name: String): String =
        (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
}
