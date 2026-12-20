package dev.afina.core.integrations

import android.content.Context
import dalvik.system.InMemoryDexClassLoader
import dev.afina.core.events.EventBus
import dev.afina.core.llm.LlmGateway
import dev.afina.core.memory.ContextBundle
import dev.afina.core.memory.MemoryCandidate
import dev.afina.core.model.CoreRequest
import dev.afina.core.memory.MemoryItem
import dev.afina.core.memory.MemoryStatus
import dev.afina.core.memory.ProfileAttribute
import dev.afina.core.memory.ProjectItem
import dev.afina.core.memory.RetrievedMemory
import dev.afina.core.observability.MetricsRegistry
import dev.afina.core.security.PermissionManager
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.nio.ByteBuffer

/** Module SDK v1, available only to packages signed with Afina's catalog key. */
interface ModuleFactory {
    fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule
}

class ModuleHost(
    val context: Context,
    val data: ModuleData,
    val permissionManager: PermissionManager,
    val oauth: OAuthService,
    val events: EventBus,
    val metrics: MetricsRegistry,
    val llm: LlmGateway,
    val scope: CoroutineScope,
    val isEnabled: (userId: String, moduleId: String) -> Boolean,
    val scheduler: ModuleScheduler = UnavailableModuleScheduler,
    /** Real device lock state. Fail-closed by default for hosts without a lock. */
    val accessLocked: () -> Boolean = { true },
    /** Optional host bridge to the module that owns the memory diary (Core 0.7.32). */
    val diary: ModuleDiaryBridge = UnavailableModuleDiaryBridge,
    /** Optional host bridge to the module that owns initiatives (Core 0.7.32). */
    val initiatives: ModuleInitiativeBridge = UnavailableModuleInitiativeBridge,
    /** Optional memory-observation bridge (Core 0.7.33). */
    val observations: ModuleObservationBridge = UnavailableModuleObservationBridge,
) {
    // Kept outside the constructor to preserve the v1 binary signature.
    var feeds: ModuleFeeds = ModuleFeeds { _,_,_,_ -> null }
        internal set
    /** Optional project handoff bridge (Core 0.8.1, additive getter). */
    var projectBridge: ModuleProjectBridge = UnavailableModuleProjectBridge
        internal set
    /** Optional visual avatar/room scene provider (Core 0.9.0, additive getter). */
    var visualBridge: ModuleVisualBridge = UnavailableModuleVisualBridge
        internal set
    internal var feedRouter: RuntimeFeeds? = null
    internal fun scoped(manifest: ModuleManifest): ModuleHost {
        val router = feedRouter ?: return this
        return ModuleHost(context,data,permissionManager,oauth,events,metrics,llm,scope,isEnabled,
            scheduler,accessLocked,diary,initiatives,observations).also {
            it.feeds = router.forModule(manifest)
            it.projectBridge = projectBridge
            it.visualBridge = visualBridge
        }
    }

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

data class MemoryApplyResult(val recordId: String?, val action: String, val conflictId: String? = null, val reason: String = "")

interface MemoryExtension {
    val embeddingId: String

    /**
     * True when the module owns the memory repository. Until then the core
     * keeps its legacy repository as a fallback for old module packages.
     */
    val ownsRepository: Boolean get() = false

    fun apply(userId: String, candidate: MemoryCandidate): MemoryApplyResult
    fun resolveConflict(userId: String, conflictId: String, keep: String): MemoryApplyResult
    fun enqueue(userId: String, conversationId: String): String?
    suspend fun processDue(): Int
    suspend fun index(item: MemoryItem)
    suspend fun indexAll(userId: String, space: String)
    suspend fun search(userId: String, query: String, space: String, limit: Int,
                       includeFamily: Boolean = false, now: Long = System.currentTimeMillis()): List<RetrievedMemory>

    /** Owner/cloud-policy filtered context for the LLM. */
    suspend fun context(
        request: CoreRequest,
        purpose: String,
        maxChars: Int,
        now: Long = System.currentTimeMillis(),
    ): ContextBundle = ContextBundle("", emptyList(), listOf("memory_context_unavailable"))

    // Repository contract for modules that set ownsRepository = true.
    fun item(id: String): MemoryItem? = null
    fun insertItem(item: MemoryItem): String = item.id
    fun addSource(userId: String?, type: String, refId: String?): String = ""
    fun isTombstoned(userId: String, key: String, content: String): Boolean = false
    fun upsertAttribute(attribute: ProfileAttribute) = Unit
    fun upsertProject(project: ProjectItem): String = project.id
    fun deleteCascade(recordId: String, userId: String): Boolean = false
    fun listItems(
        space: String,
        ownerUserId: String?,
        statuses: Set<MemoryStatus>,
        limit: Int,
    ): List<MemoryItem> = emptyList()

    fun countJobs(): Int = 0
    fun countEmbeddings(model: String): Int = 0
    fun candidates(userId: String, limit: Int): List<MemoryCandidate> = emptyList()
    fun candidate(candidateId: String, userId: String): MemoryCandidate? = null
    fun deleteCandidate(candidateId: String, userId: String): Boolean = false
    fun conflicts(userId: String, limit: Int): List<Map<String, String>> = emptyList()
    fun attributes(userId: String): List<ProfileAttribute> = emptyList()
    fun projects(userId: String): List<ProjectItem> = emptyList()
    fun projectSourceRecord(projectId: String): String? = null
    fun policy(userId: String, space: String, category: String): Triple<Boolean, Boolean, Boolean> =
        Triple(false, false, false)
    fun setPolicy(
        userId: String,
        space: String,
        category: String,
        contextAllowed: Boolean,
        cloudAllowed: Boolean,
        autoExtract: Boolean,
    ) = Unit
    fun summaries(userId: String, limit: Int): List<Triple<String, String, String>> = emptyList()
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
        val module = entry.getConstructor().newInstance().create(host.scoped(manifest), manifest)
        require(module.manifest == manifest) { "Код модуля вернул другой манифест." }
        return module
    }
}
