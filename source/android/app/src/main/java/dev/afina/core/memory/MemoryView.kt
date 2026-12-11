package dev.afina.core.memory

import dev.afina.core.integrations.MemoryExtension

/**
 * Core-facing view of the module-owned memory repository. The core no longer
 * keeps a fallback database: if the module is absent, memory operations return
 * empty results instead of silently reading a second source of truth.
 */
class MemoryView(private val extension: MemoryExtension?) {
    private val module: MemoryExtension?
        get() = extension?.takeIf { it.ownsRepository }

    fun policy(userId: String, space: String, category: String): Triple<Boolean, Boolean, Boolean> =
        module?.policy(userId, space, category) ?: Triple(false, false, false)

    fun item(id: String): MemoryItem? = module?.item(id)

    fun insertItem(item: MemoryItem): String = module?.insertItem(item) ?: item.id

    fun addSource(userId: String?, type: String, refId: String?): String =
        module?.addSource(userId, type, refId).orEmpty()

    fun isTombstoned(userId: String, key: String, content: String): Boolean =
        module?.isTombstoned(userId, key, content) ?: false

    fun upsertAttribute(attribute: ProfileAttribute) {
        module?.upsertAttribute(attribute)
    }

    fun upsertProject(project: ProjectItem): String =
        module?.upsertProject(project) ?: project.id

    fun deleteCascade(recordId: String, userId: String): Boolean =
        module?.deleteCascade(recordId, userId) ?: false

    fun items(space: String, ownerUserId: String?, statuses: Set<MemoryStatus>, limit: Int): List<MemoryItem> =
        module?.listItems(space, ownerUserId, statuses, limit).orEmpty()

    fun countJobs(): Int = module?.countJobs() ?: 0
    fun countEmbeddings(model: String): Int = module?.countEmbeddings(model) ?: 0

    fun candidates(userId: String, limit: Int = 100): List<MemoryCandidate> =
        module?.candidates(userId, limit).orEmpty()

    fun candidate(candidateId: String, userId: String): MemoryCandidate? =
        module?.candidate(candidateId, userId)

    fun deleteCandidate(candidateId: String, userId: String): Boolean =
        module?.deleteCandidate(candidateId, userId) ?: false

    fun conflicts(userId: String, limit: Int = 50): List<Map<String, String>> =
        module?.conflicts(userId, limit).orEmpty()

    fun setPolicy(
        userId: String,
        space: String,
        category: String,
        contextAllowed: Boolean,
        cloudAllowed: Boolean,
        autoExtract: Boolean,
    ) {
        module?.setPolicy(userId, space, category, contextAllowed, cloudAllowed, autoExtract)
    }

    fun attributes(userId: String): List<ProfileAttribute> =
        module?.attributes(userId).orEmpty()

    fun projects(userId: String): List<ProjectItem> =
        module?.projects(userId).orEmpty()

    fun projectSourceRecord(projectId: String): String? =
        module?.projectSourceRecord(projectId)

    fun summaries(userId: String, limit: Int): List<Triple<String, String, String>> =
        module?.summaries(userId, limit).orEmpty()
}
