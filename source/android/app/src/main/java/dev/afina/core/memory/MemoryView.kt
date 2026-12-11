package dev.afina.core.memory

import dev.afina.core.integrations.MemoryExtension

/**
 * Transitional adapter between the module-owned memory repository and the
 * legacy core repository. New module packages set `ownsRepository = true`;
 * old packages keep working through the fallback until the next patch.
 */
class MemoryView(
    private val extension: MemoryExtension?,
    private val fallback: MemoryRepository,
) {
    private val module: MemoryExtension?
        get() = extension?.takeIf { it.ownsRepository }

    fun policy(userId: String, space: String, category: String): Triple<Boolean, Boolean, Boolean> =
        module?.policy(userId, space, category) ?: fallback.getPolicy(userId, space, category)

    fun item(id: String): MemoryItem? =
        module?.item(id) ?: fallback.getItem(id)

    fun insertItem(item: MemoryItem): String =
        module?.insertItem(item) ?: fallback.insertItem(item)

    fun addSource(userId: String?, type: String, refId: String?): String =
        module?.addSource(userId, type, refId) ?: fallback.addSource(userId, type, refId)

    fun isTombstoned(userId: String, key: String, content: String): Boolean =
        module?.isTombstoned(userId, key, content) ?: fallback.isTombstoned(userId, key, content)

    fun upsertAttribute(attribute: ProfileAttribute) {
        val target = module
        if (target != null) target.upsertAttribute(attribute) else fallback.upsertAttribute(attribute)
    }

    fun upsertProject(project: ProjectItem): String =
        module?.upsertProject(project) ?: fallback.upsertProject(project)

    fun deleteCascade(recordId: String, userId: String): Boolean =
        module?.deleteCascade(recordId, userId) ?: fallback.deleteCascade(recordId, userId)

    fun items(space: String, ownerUserId: String?, statuses: Set<MemoryStatus>, limit: Int): List<MemoryItem> =
        module?.listItems(space, ownerUserId, statuses, limit)
            ?: fallback.listItems(space, ownerUserId, statuses, limit)

    fun countJobs(): Int = module?.countJobs() ?: fallback.countJobs()
    fun countEmbeddings(model: String): Int = module?.countEmbeddings(model) ?: fallback.countEmbeddings(model)

    fun candidates(userId: String, limit: Int = 100): List<MemoryCandidate> =
        module?.candidates(userId, limit) ?: fallback.listCandidates(userId, limit)

    fun candidate(candidateId: String, userId: String): MemoryCandidate? =
        module?.candidate(candidateId, userId) ?: fallback.getCandidate(candidateId, userId)

    fun deleteCandidate(candidateId: String, userId: String): Boolean =
        module?.deleteCandidate(candidateId, userId) ?: fallback.deleteCandidate(candidateId, userId)

    fun conflicts(userId: String, limit: Int = 50): List<Map<String, String>> =
        module?.conflicts(userId, limit) ?: fallback.listConflicts(userId, limit)

    fun setPolicy(
        userId: String,
        space: String,
        category: String,
        contextAllowed: Boolean,
        cloudAllowed: Boolean,
        autoExtract: Boolean,
    ) {
        val target = module
        if (target != null) {
            target.setPolicy(userId, space, category, contextAllowed, cloudAllowed, autoExtract)
        } else {
            fallback.setPolicy(userId, space, category, contextAllowed, cloudAllowed, autoExtract)
        }
    }

    fun attributes(userId: String): List<ProfileAttribute> =
        module?.attributes(userId) ?: fallback.listAttributes(userId)

    fun projects(userId: String): List<ProjectItem> =
        module?.projects(userId) ?: fallback.listProjects(userId)

    fun projectSourceRecord(projectId: String): String? =
        module?.projectSourceRecord(projectId) ?: fallback.projectSourceRecord(projectId)

    fun summaries(userId: String, limit: Int): List<Triple<String, String, String>> =
        module?.summaries(userId, limit) ?: fallback.listSummariesDetailed(userId, limit)
}
