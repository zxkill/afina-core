package dev.afina.core.integrations

import dev.afina.core.storage.CoreStore
import dev.afina.core.storage.InstalledModuleRow
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class InstallResult(
    val ok: Boolean,
    val message: String,
    val manifest: ModuleManifest? = null,
    val signatureOk: Boolean = false,
)

/** Installs a verified Afina module or an HTTP integration. */
class ModuleInstaller(
    private val store: CoreStore,
    private val runtime: ToolRuntime,
    private val filesDir: File,
    private val officialKey: String,
    private val loadCode: (ModuleManifest, ByteArray) -> BuiltinModule,
    private val serverVersion: () -> String,
) {
    private val root = File(filesDir, "integrations")
    private var backgroundActive = false

    @Synchronized
    fun setBackgroundActive(active: Boolean) {
        backgroundActive = active
        for (module in runtime.modules()) {
            val lifecycle = module.builtin as? ModuleLifecycle ?: continue
            if (active) lifecycle.start() else lifecycle.stop()
        }
    }

    @Synchronized
    fun loadInstalled() {
        val latest = store.listInstalledModules().groupBy { it.moduleId }.values.mapNotNull { rows ->
            rows.maxWithOrNull { a, b -> compareModuleVersions(a.version, b.version) }
        }
        for (row in latest) {
            if (row.type !in setOf("http", "dex") || !row.enabled) continue
            val manifest = runCatching {
                ModuleManifests.parse(row.manifestJson)
            }.getOrNull() ?: continue
            if (!ModuleManifests.validate(manifest).ok || manifest.type != row.type || manifest.id != row.moduleId) continue
            if (runtime.module(manifest.id) == null) {
                val adapter = runCatching {
                    if (row.type == "http") HttpModule(manifest) else {
                        val file = File(requireNotNull(row.packagePath))
                        require(file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
                        require(file.length() in 1..MAX_PACKAGE_BYTES.toLong())
                        val bundle = readPackage(file.readBytes())
                        require(bundle.manifest.toString(Charsets.UTF_8) == row.manifestJson)
                        requireCompatible(manifest)
                        loadCode(manifest, verifyModuleDex(manifest, bundle, officialKey))
                    }
                }.getOrNull()
                if (adapter != null) register(adapter, null)
            }
        }
        ModuleRegistryHolder.update(runtime.modules().map { it.manifest })
    }

    fun installFromZip(
        bytes: ByteArray,
        official: Boolean,
        signatureBase64: String?,
        userId: String,
        expectedManifest: ByteArray? = null,
        expectedId: String? = null,
        expectedVersion: String? = null,
        enable: Boolean = true,
    ): InstallResult {
        val bundle = try { readPackage(bytes) } catch (e: Exception) {
            return InstallResult(false, "Не удалось распаковать пакет: ${e.message ?: "zip"}")
        }
        val raw = bundle.manifest
        if (expectedManifest != null && !expectedManifest.contentEquals(raw)) {
            return InstallResult(false, "Манифест пакета отличается от опубликованного.")
        }
        val manifest = try {
            ModuleManifests.parse(String(raw, Charsets.UTF_8))
        } catch (e: Throwable) {
            return InstallResult(false, "Манифест не читается: ${e.message ?: "json"}")
        }
        if (expectedId != null && (manifest.id != expectedId || manifest.version != expectedVersion)) {
            return InstallResult(false, "Загруженный модуль не совпадает с записью каталога.")
        }
        return install(manifest, raw, bytes, official, signatureBase64, userId, bundle, enable)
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
    fun removeFor(userId: String, moduleId: String): Boolean? {
        if (!runtime.isInstalledFor(userId, moduleId)) return null
        store.deleteIntegrationSecrets(userId, moduleId)
        store.deleteUserIntegration(userId, moduleId)
        if (runtime.module(moduleId)?.manifest?.type == "dex") {
            store.setSetting("catalog_installed:$userId:$moduleId", "0")
        }
        if (store.listUsers().any { runtime.isInstalledFor(it.userId, moduleId) }) return false
        return remove(moduleId)
    }

    private fun remove(moduleId: String): Boolean {
        val module = runtime.module(moduleId) ?: return false
        if (module.manifest.type == "builtin" || module.manifest.type == "device") return false
        runtime.unregister(moduleId)
        (module.builtin as? ModuleLifecycle)?.stop()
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
        bundle: ModulePackage? = null,
        enable: Boolean = true,
    ): InstallResult {
        val validation = ModuleManifests.validate(manifest)
        if (!validation.ok) {
            return InstallResult(false, "Манифест отклонён: ${validation.errors.joinToString(", ")}")
        }
        if (manifest.type !in setOf("http", "dex")) {
            return InstallResult(false, "Для этого типа интеграции нужен новый пакет из каталога.")
        }
        // A DEX module may migrate data from core.db. Merge the WAL first so
        // the module sees one consistent main file and never touches live
        // SQLite lock files.
        runCatching {
            store.writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null)
                .use { it.moveToFirst() }
        }
        val previous = runtime.module(manifest.id)
        val previousManifest = previous?.manifest
        if (previousManifest != null && previousManifest.type != manifest.type) {
            return InstallResult(false, "Модуль ${manifest.id} уже встроен в сервер.")
        }
        val lastVersion = store.listInstalledModules().filter { it.moduleId == manifest.id && it.type == manifest.type }
            .map { it.version }.maxWithOrNull(::compareModuleVersions)
        if (lastVersion != null && compareModuleVersions(manifest.version, lastVersion) < 0) {
            return InstallResult(false, "Установлена более новая версия этого модуля.")
        }
        try {
            requireCompatible(manifest)
            val signatureOk: Boolean
            val adapter: BuiltinModule
            if (manifest.type == "dex") {
                val dex = verifyModuleDex(manifest, requireNotNull(bundle) { "Нужен пакет с кодом модуля." }, officialKey)
                adapter = previous?.builtin?.takeIf { previousManifest == manifest } ?: loadCode(manifest, dex)
                signatureOk = true
            } else {
                val publicKey = store.getSetting("registry_public_key")?.takeIf { it.isNotBlank() } ?: officialKey
                signatureOk = !signatureBase64.isNullOrBlank() && SignatureVerifier.verify(publicKey, rawManifest, signatureBase64)
                require(!(official || manifest.official) || signatureOk) { "Официальный модуль не подписан или подпись неверна." }
                adapter = HttpModule(manifest)
            }
            val dir = File(root, manifest.id).resolve(manifest.version)
            dir.mkdirs()
            val savedPackage = packageBytes?.let { bytes ->
                val file = File(dir, "${sha256(bytes)}.zip")
                if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                    val temp = File.createTempFile("package-", ".tmp", dir)
                    try {
                        temp.writeBytes(bytes)
                        check(temp.renameTo(file)) { "Не удалось сохранить пакет." }
                    } finally { temp.delete() }
                }
                file
            }
            store.upsertInstalledModule(InstalledModuleRow(
                moduleId = manifest.id,
                version = manifest.version,
                type = manifest.type,
                manifestJson = String(rawManifest, Charsets.UTF_8),
                packagePath = savedPackage?.absolutePath,
                installedAt = System.currentTimeMillis(),
                official = official || manifest.type == "dex",
                signatureOk = signatureOk,
                enabled = true,
            ))
            store.ensureUserIntegration(userId, manifest.id, manifest.version)
            if (enable) store.updateUserIntegration(userId, manifest.id, enabled = true, status = "connected", clearError = true)
            if (manifest.type == "dex") store.setSetting("catalog_installed:$userId:${manifest.id}", "1")
            if (previous?.builtin !== adapter) register(adapter, previous)
            ModuleRegistryHolder.update(runtime.modules().map { it.manifest })
            return InstallResult(true, "Модуль «${manifest.name}» установлен.", manifest, signatureOk)
        } catch (e: Throwable) {
            return InstallResult(false, "Установка не удалась: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun register(adapter: BuiltinModule, previous: RegisteredModule?) {
        runtime.register(adapter, replace = previous != null)
        (previous?.builtin as? ModuleLifecycle)?.stop()
        if (backgroundActive) (adapter as? ModuleLifecycle)?.start()
    }

    private fun requireCompatible(manifest: ModuleManifest) {
        val minimum = manifest.minServerVersion ?: return
        require(compareModuleVersions(serverVersion(), minimum) >= 0) { "Нужен сервер $minimum или новее." }
    }

}

internal fun compareModuleVersions(current: String, minimum: String): Int {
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

internal const val MAX_PACKAGE_BYTES = 5 * 1024 * 1024

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal data class ModulePackage(val manifest: ByteArray, val signature: String?, val dex: ByteArray?)

internal fun verifyModuleDex(manifest: ModuleManifest, bundle: ModulePackage, officialKey: String): ByteArray {
    require(manifest.type == "dex" && manifest.official &&
        SignatureVerifier.verify(officialKey, bundle.manifest, bundle.signature.orEmpty())) {
        "Подпись пакета модуля отсутствует или неверна."
    }
    require(ModuleManifests.parse(bundle.manifest.toString(Charsets.UTF_8)) == manifest) {
        "Проверяемый манифест отличается от подписанного."
    }
    val dex = requireNotNull(bundle.dex) { "В пакете нет classes.dex." }
    require(sha256(dex) == manifest.dexSha256) { "SHA-256 кода модуля не совпадает." }
    return dex
}

internal fun readPackage(bytes: ByteArray): ModulePackage {
    require(bytes.size in 1..MAX_PACKAGE_BYTES) { "Пакет пуст или больше 5 МБ." }
    val files = mutableMapOf<String, ByteArray>()
    var inflated = 0
    ZipInputStream(bytes.inputStream()).use { zip ->
        val buffer = ByteArray(8192)
        while (true) {
            val entry = zip.nextEntry ?: break
            val name = entry.name.replace('\\', '/')
            val key = when {
                name == "manifest.json" || name.endsWith("/manifest.json") -> "manifest.json"
                name == "manifest.sig" || name == "classes.dex" -> name
                else -> null
            }
            val output = if (key == null) null else java.io.ByteArrayOutputStream()
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                inflated += n
                require(inflated <= MAX_PACKAGE_BYTES) { "Содержимое пакета больше 5 МБ." }
                output?.write(buffer, 0, n)
            }
            if (key != null && output != null) {
                require(files.putIfAbsent(key, output.toByteArray()) == null) { "Файл $key повторяется." }
            }
        }
    }
    val manifest = requireNotNull(files["manifest.json"]) { "В пакете нет manifest.json." }
    require(manifest.size <= 256 * 1024) { "Манифест слишком большой." }
    return ModulePackage(manifest, files["manifest.sig"]?.toString(Charsets.US_ASCII)?.trim(), files["classes.dex"])
}
