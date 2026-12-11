package dev.afina.core.memory

import dev.afina.core.model.AuthLevel
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.Role
import dev.afina.core.storage.CoreStore

/**
 * The only path that builds cloud-LLM context. Every item is checked for its
 * source record, current cloud policy and purpose before text leaves the phone.
 */
class ContextBuilder(
    private val store: CoreStore,
    private val repo: MemoryRepository,
    private val memoryExtension: (String) -> dev.afina.core.integrations.MemoryExtension?,
) {
    suspend fun build(
        request: CoreRequest,
        purpose: String = "dialog",
        maxChars: Int = 2400,
        now: Long = System.currentTimeMillis(),
    ): ContextBundle {
        val principal = request.principal
        if (principal.role == Role.GUEST) return ContextBundle("", emptyList(), listOf("guest"))
        if (principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) {
            return ContextBundle("", emptyList(), listOf("identity_assurance"))
        }
        // A logged-in USER session may include both typed and spoken turns.
        // Voice recognition alone (DEVICE/VOICE assurance) is still blocked
        // above because it does not reach this branch.
        val userId = principal.userId ?: return ContextBundle("", emptyList(), listOf("no_user"))
        val view = MemoryView(memoryExtension(userId), repo)

        val excluded = mutableListOf<String>()
        val items = mutableListOf<ContextItem>()
        val seen = mutableSetOf<String>()
        val normalCloud = view.policy(userId, "personal", "NORMAL").second
        val dialogueCloud = view.policy(userId, "personal", "DIALOGUE").second && normalCloud
        val projectCloud = view.policy(userId, "personal", "PROJECT").second && normalCloud
        val profileCloud = normalCloud
        val conv = store.conversationForSession(request.sessionId, userId, request.deviceId)
        val recentDialogue = conv?.let { store.recentMessages(it, userId, 6) } ?: emptyList()

        fun cloudAllowed(space: String, sensitivity: MemorySensitivity, sourceId: String?): Boolean {
            if (purpose != "cloud") return true
            val p = view.policy(userId, space, sensitivity.name)
            if (!p.first || !p.second) return false
            if (sensitivity != MemorySensitivity.NORMAL) return false
            if (space == "personal") {
                if (sourceId != null) {
                    val source = view.item(sourceId) ?: return false
                    if (source.ownerUserId != null && source.ownerUserId != userId) return false
                    if (!source.contextAllowed || !source.cloudAllowed) return false
                    if (source.sensitivity != MemorySensitivity.NORMAL) return false
                    val sp = view.policy(userId, source.space, source.sensitivity.name)
                    if (!sp.first || !sp.second) return false
                }
            }
            return true
        }

        // Recent own dialogue: owner-checked, opt-out-aware and sensitivity-scanned.
        if (conv != null && store.getSetting("memory_optout:$conv") != "1") {
            for ((role, text) in recentDialogue) {
                if (text.isBlank()) continue
                if (purpose == "cloud" && (!dialogueCloud || !MemoryPrivacyFilter.safeForCloud(text))) {
                    excluded += "dialogue_cloud_disabled"
                    continue
                }
                val safe = if (purpose == "cloud") MemoryPrivacyFilter.redact(text) else text
                val who = if (role == "user") "Пользователь" else "Помощник"
                items += ContextItem("recent:${items.size}", "$who: ${safe.take(400)}",
                    "dialogue:$role", now, 0.9f, "recent_dialogue")
            }
        } else if (conv != null) {
            excluded += "dialogue_optout"
        }

        val retrieval = memoryExtension(userId)
        if (retrieval != null) {
            // Relevant memories; retrieval already filters owner/space.
            val memories = retrieval.search(userId, request.content, "personal", 8, includeFamily = true, now = now)
            for (r in memories) {
                val m = r.item
                if (!m.contextAllowed) { excluded += "context_disabled:${m.id}"; continue }
                if (purpose == "cloud" && (!m.cloudAllowed || !cloudAllowed(m.space, m.sensitivity, m.id))) {
                    excluded += "cloud_disabled:${m.id}"
                    continue
                }
                if (m.space == "personal" && m.ownerUserId != userId) { excluded += "owner_mismatch:${m.id}"; continue }
                if (m.sensitivity == MemorySensitivity.SECRET) { excluded += "secret:${m.id}"; continue }
                if (purpose == "cloud" && !MemoryPrivacyFilter.safeForCloud(m.content)) {
                    excluded += "memory_sensitive:${m.id}"
                    continue
                }
                val key = "mem:${m.id}"
                if (seen.add(key)) {
                    items += ContextItem(m.id, m.content.take(400),
                        "memory:${m.recordKey}:${m.sourceId ?: "unknown"}", m.updatedAt, m.confidence, r.reason)
                }
            }

            // Profile attributes must still be allowed through their source record.
            for (a in view.attributes(userId).take(12)) {
                if (purpose == "cloud") {
                    if (!profileCloud || a.confidence < 0.55f) { excluded += "profile_cloud_disabled:${a.id}"; continue }
                    val source = a.sourceRecordId?.let { view.item(it) }
                    if (source == null) { excluded += "profile_source_missing:${a.id}"; continue }
                    if (!source.contextAllowed || !source.cloudAllowed || source.sensitivity != MemorySensitivity.NORMAL) {
                        excluded += "profile_source_policy:${a.id}"
                        continue
                    }
                    if (!MemoryPrivacyFilter.safeForCloud("${a.key}: ${a.value}")) {
                        excluded += "profile_sensitive:${a.id}"
                        continue
                    }
                    val sp = view.policy(userId, source.space, source.sensitivity.name)
                    if (!sp.first || !sp.second) { excluded += "profile_policy:${a.id}"; continue }
                }
                val key = "profile:${a.key}:${a.value}"
                if (seen.add(key)) {
                    items += ContextItem(a.id, "${a.key}: ${a.value}".take(300),
                        "profile:${a.sourceRecordId ?: "unknown"}", now, a.confidence, "profile")
                }
            }

            // Active projects have their own cloud policy and source-memory restriction.
            for (p in view.projects(userId).filter { it.status == "active" }.take(4)) {
                if (purpose == "cloud") {
                    if (!projectCloud) { excluded += "project_cloud_disabled:${p.id}"; continue }
                    val sourceId = view.projectSourceRecord(p.id)
                    if (sourceId == null) { excluded += "project_source_missing:${p.id}"; continue }
                    val source = view.item(sourceId)
                    if (source == null || !source.contextAllowed || !source.cloudAllowed ||
                        source.sensitivity != MemorySensitivity.NORMAL) {
                        excluded += "project_source_policy:${p.id}"
                        continue
                    }
                    val sp = view.policy(userId, source.space, source.sensitivity.name)
                    if (!sp.first || !sp.second) { excluded += "project_policy:${p.id}"; continue }
                    if (!MemoryPrivacyFilter.safeForCloud("${p.name} ${p.goal} ${p.description}")) {
                        excluded += "project_sensitive:${p.id}"
                        continue
                    }
                }
                val key = "project:${p.id}"
                if (seen.add(key)) {
                    items += ContextItem(p.id, "Проект «${p.name}»: ${p.goal} ${p.description}".take(400),
                        "project", p.updatedAt, 0.8f, "active_project")
                }
            }

            // Summaries are derived from conversation text and require dialogue policy.
            for (s in view.summaries(userId, 2)) {
                val convId = s.first
                if (purpose == "cloud" && (!dialogueCloud || store.getSetting("memory_optout:$convId") == "1")) {
                    excluded += "summary_cloud_disabled:$convId"
                    continue
                }
                if (purpose == "cloud" && !MemoryPrivacyFilter.safeForCloud(s.third)) {
                    excluded += "summary_sensitive:$convId"
                    continue
                }
                val key = "summary:${s.second}"
                if (seen.add(key)) items += ContextItem(s.second, s.third.take(500), "summary", now, 0.75f, "conversation_summary")
            }
        }

        if (items.isEmpty()) return ContextBundle("", emptyList(), excluded)
        val text = StringBuilder()
        for (item in items) {
            val block = "[${item.id.take(24)}] ${item.text}\n"
            if (text.length + block.length > maxChars) break
            text.append(block)
        }
        return ContextBundle(text.toString(), items, excluded, maxChars)
    }
}
