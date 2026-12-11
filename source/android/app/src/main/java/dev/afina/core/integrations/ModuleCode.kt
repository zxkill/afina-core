package dev.afina.core.integrations

import android.content.Context
import dalvik.system.InMemoryDexClassLoader
import dev.afina.core.events.EventBus
import dev.afina.core.llm.LlmGateway
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.memory.MemoryItem
import dev.afina.core.memory.MemoryRepository
import dev.afina.core.memory.RetrievedMemory
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.security.PermissionManager
import dev.afina.core.storage.CoreStore
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.nio.ByteBuffer

/** Module SDK v1, available only to packages signed with Afina's catalog key. */
interface ModuleFactory {
    fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule
}

class ModuleHost(
    val context: Context,
    /** Deprecated escape hatch for modules released before SDK 2. Use [data]. */
    @Deprecated("Use ModuleHost.data instead of the core store")
    val store: CoreStore,
    val data: ModuleData,
    val permissionManager: PermissionManager,
    val oauth: OAuthService,
    val memoryRepository: MemoryRepository,
    val events: EventBus,
    val metrics: MetricsRegistry,
    val llm: LlmGateway,
    val scope: CoroutineScope,
    val isEnabled: (userId: String, moduleId: String) -> Boolean,
) {
    /**
     * Namespaced storage for one module and one user. Values never enter the
     * core settings or another module's directory. Modules should keep their
     * own database/cache under [ModuleStorage.file].
     */
    fun storage(moduleId: String, userId: String): ModuleStorage =
        FileModuleStorage(java.io.File(context.filesDir, "module-data/$moduleId/$userId"))

    private class FileModuleStorage(private val root: java.io.File) : ModuleStorage {
        private val values = java.io.File(root, "values")

        private fun keyFile(key: String): java.io.File {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return java.io.File(values, "$digest.txt")
        }

        override fun getString(key: String): String? = runCatching {
            keyFile(key).takeIf { it.isFile }?.readText(Charsets.UTF_8)
        }.getOrNull()

        override fun putString(key: String, value: String) {
            values.mkdirs()
            val target = keyFile(key)
            val tmp = java.io.File.createTempFile("value-", ".tmp", values)
            try {
                tmp.writeText(value, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } finally {
                tmp.delete()
            }
        }

        override fun remove(key: String) {
            keyFile(key).delete()
        }

        override fun file(name: String): java.io.File {
            val clean = name.replace('\\', '/').trimStart('/')
            require(clean.isNotBlank() && !clean.contains("..")) { "bad module file name" }
            return java.io.File(root, clean).also { it.parentFile?.mkdirs() }
        }
    }
}

interface ModuleLifecycle {
    fun start()
    fun stop()
}

interface WeatherExtension {
    suspend fun snapshot(city: String): WeatherSnapshot
}

data class WeatherSnapshot(
    val city: String,
    val temperature: Int,
    val feelsLike: Int?,
    val condition: String,
    val windMs: Int?,
    val minToday: Int?,
    val maxToday: Int?,
    val precipitationChance: Int?,
    val updatedAt: Long,
    val latitude: Double,
    val longitude: Double,
    val text: String,
)

data class MemoryApplyResult(val recordId: String?, val action: String, val conflictId: String? = null, val reason: String = "")

interface MemoryExtension {
    val embeddingId: String
    fun apply(userId: String, candidate: MemoryCandidate): MemoryApplyResult
    fun resolveConflict(userId: String, conflictId: String, keep: String): MemoryApplyResult
    fun enqueue(userId: String, conversationId: String): String?
    suspend fun processDue(): Int
    suspend fun index(item: MemoryItem)
    suspend fun indexAll(userId: String, space: String)
    suspend fun search(userId: String, query: String, space: String, limit: Int,
                       includeFamily: Boolean = false, now: Long = System.currentTimeMillis()): List<RetrievedMemory>
}

internal class ModuleCodeLoader(private val host: ModuleHost) {
    fun load(manifest: ModuleManifest, dex: ByteArray): BuiltinModule {
        val buffer = ByteBuffer.allocateDirect(dex.size).apply {
            put(dex)
            flip()
        }
        val loader = InMemoryDexClassLoader(buffer.asReadOnlyBuffer(), ModuleFactory::class.java.classLoader)
        val entry = loader.loadClass(requireNotNull(manifest.entryPoint)).asSubclass(ModuleFactory::class.java)
        require(entry.classLoader === loader) { "Точка входа отсутствует в пакете модуля." }
        val module = entry.getConstructor().newInstance().create(host, manifest)
        require(module.manifest == manifest) { "Код модуля вернул другой манифест." }
        return module
    }
}
