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

    fun attributes(userId: String): List<ProfileAttribute> =
        module?.attributes(userId) ?: fallback.listAttributes(userId)

    fun projects(userId: String): List<ProjectItem> =
        module?.projects(userId) ?: fallback.listProjects(userId)

    fun projectSourceRecord(projectId: String): String? =
        module?.projectSourceRecord(projectId) ?: fallback.projectSourceRecord(projectId)

    fun summaries(userId: String, limit: Int): List<Triple<String, String, String>> =
        module?.summaries(userId, limit) ?: fallback.listSummariesDetailed(userId, limit)
}
