package dev.afina.core.integrations

import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.InstalledModuleRow
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.zip.ZipInputStream

data class InstallResult(
    val ok: Boolean,
    val message: String,
    val manifest: ModuleManifest? = null,
    val signatureOk: Boolean = false,
)

/**
 * Installs HTTP module packages. A package is a zip with manifest.json at the
 * root; executable native code is never accepted. Official modules must be
 * Ed25519-signed, third-party modules are installed only after the user sees
 * their permissions.
 */
class ModuleInstaller(
    private val store: CoreStore,
    private val runtime: ToolRuntime,
    private val filesDir: File,
    private val officialKey: String,
    private val hostAdapter: (ModuleManifest) -> BuiltinModule?,
    private val serverVersion: () -> String,
) {
    private val root = File(filesDir, "integrations")

    fun loadInstalled() {
        for (row in store.listInstalledModules()) {
            if (row.type !in setOf("http", "host") || !row.enabled) continue
            val manifest = runCatching {
                ModuleManifests.parse(row.manifestJson)
            }.getOrNull() ?: continue
            if (!ModuleManifests.validate(manifest).ok || manifest.type != row.type || manifest.id != row.moduleId) continue
            if (row.type == "host" && !row.signatureOk) continue
            if (runtime.module(manifest.id) == null) {
                createAdapter(manifest)?.let { runtime.register(it) }
            }
        }
        ModuleRegistryHolder.update(runtime.modules().map { it.manifest })
    }

    fun installFromZip(
        bytes: ByteArray,
        official: Boolean,
        signatureBase64: String?,
        userId: String,
    ): InstallResult {
        if (bytes.isEmpty()) return InstallResult(false, "Пустой пакет модуля.")
        if (bytes.size > 5 * 1024 * 1024) return InstallResult(false, "Пакет больше 5 МБ.")
        var manifestBytes: ByteArray? = null
        try {
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/')
                    if (name == "manifest.json" || name.endsWith("/manifest.json")) {
                        manifestBytes = zip.readBytes()
                        if (name == "manifest.json") break
                    }
                }
            }
        } catch (e: Throwable) {
            return InstallResult(false, "Не удалось распаковать пакет: ${e.message ?: "zip"}")
        }
        val raw = manifestBytes ?: return InstallResult(false, "В пакете нет manifest.json.")
        val manifest = try {
            ModuleManifests.parse(String(raw, Charsets.UTF_8))
        } catch (e: Throwable) {
            return InstallResult(false, "Манифест не читается: ${e.message ?: "json"}")
        }
        return install(manifest, raw, bytes, official, signatureBase64, userId)
    }

    fun installFromManifest(
        raw: ByteArray,
        official: Boolean,
        signatureBase64: String?,
        userId: String,
        expectedId: String? = null,
        expectedVersion: String? = null,
    ): InstallResult {
        val manifest = runCatching { ModuleManifests.parse(raw.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return InstallResult(false, "Манифест не читается.")
        if (expectedId != null && (manifest.id != expectedId || manifest.version != expectedVersion)) {
            return InstallResult(false, "Загруженный модуль не совпадает с записью каталога.")
        }
        return install(manifest, raw, null, official, signatureBase64, userId)
    }

    @Synchronized
    fun remove(moduleId: String): Boolean {
        val module = runtime.module(moduleId) ?: return false
        if (module.manifest.type == "builtin" || module.manifest.type == "device") return false
        runtime.unregister(moduleId)
        store.deleteInstalledModule(moduleId)
        File(root, moduleId).deleteRecursively()
        ModuleRegistryHolder.update(runtime.modules().map { it.manifest })
        return true
    }

    @Synchronized
    private fun install(
        manifest: ModuleManifest,
        rawManifest: ByteArray,
        packageBytes: ByteArray?,
        official: Boolean,
        signatureBase64: String?,
        userId: String,
    ): InstallResult {
        val validation = ModuleManifests.validate(manifest)
        if (!validation.ok) {
            return InstallResult(false, "Манифест отклонён: ${validation.errors.joinToString(", ")}")
        }
        val adapter = createAdapter(manifest)
            ?: return InstallResult(false, "Этот тип модуля или адаптер не поддерживается.")
        if (manifest.type == "host" && packageBytes != null) {
            return InstallResult(false, "Системный адаптер устанавливается по подписанному манифесту.")
        }
        val previous = runtime.module(manifest.id)?.manifest
        if (previous != null && (previous.type in setOf("builtin", "device") || previous.type != manifest.type)) {
            return InstallResult(false, "Модуль ${manifest.id} уже встроен в сервер.")
        }
        if (previous != null && compareVersions(manifest.version, previous.version) < 0) {
            return InstallResult(false, "Установлена более новая версия этого модуля.")
        }
        manifest.minServerVersion?.let { min ->
            if (compareVersions(serverVersion(), min) < 0) {
                return InstallResult(false, "Нужен сервер $min или новее.")
            }
        }
        val publicKey = if (manifest.type == "host") officialKey else
            store.getSetting("registry_public_key")?.takeIf { it.isNotBlank() } ?: officialKey
        val signatureOk = if (!signatureBase64.isNullOrBlank()) {
            SignatureVerifier.verify(publicKey, rawManifest, signatureBase64)
        } else false
        if ((official || manifest.official || manifest.type == "host") && !signatureOk) {
            return InstallResult(false, "Официальный модуль не подписан или подпись неверна.")
        }

        val dir = File(root, manifest.id).resolve(manifest.version)
        try {
            dir.mkdirs()
            File(dir, "manifest.json").writeBytes(rawManifest)
            if (packageBytes != null) File(dir, "package.zip").writeBytes(packageBytes)
            store.upsertInstalledModule(InstalledModuleRow(
                moduleId = manifest.id,
                version = manifest.version,
                type = manifest.type,
                manifestJson = String(rawManifest, Charsets.UTF_8),
                packagePath = File(dir, "package.zip").takeIf { it.isFile }?.absolutePath,
                installedAt = System.currentTimeMillis(),
                official = official,
                signatureOk = signatureOk,
                enabled = true,
            ))
            runtime.register(adapter, replace = previous != null)
            store.ensureUserIntegration(userId, manifest.id, manifest.version)
            store.updateUserIntegration(userId, manifest.id, enabled = true, status = "connected", clearError = true)
            if (manifest.type == "host") store.setSetting("catalog_installed:$userId:${manifest.id}", "1")
            ModuleRegistryHolder.update(runtime.modules().map { it.manifest })
            return InstallResult(true, "Модуль «${manifest.name}» установлен.", manifest, signatureOk)
        } catch (e: Throwable) {
            return InstallResult(false, "Установка не удалась: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun createAdapter(manifest: ModuleManifest): BuiltinModule? = when (manifest.type) {
        "http" -> HttpModule(manifest)
        "host" -> hostAdapter(manifest)
        else -> null
    }

    private fun compareVersions(current: String, minimum: String): Int {
        fun parts(value: String) = value.substringBefore('-').substringBefore('+')
            .split('.').mapNotNull { it.toIntOrNull() }
        val a = parts(current)
        val b = parts(minimum)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
