package dev.afina.core.memory

import dev.afina.core.model.Role
import dev.afina.core.storage.CoreStore
import kotlinx.serialization.json.*
import java.util.Base64

data class BackupResult(val bytes: ByteArray, val sha256: String, val counts: Map<String, Int>)

/**
 * User and system memory archives. Only memory/profile/project/shopping/
 * reminder/history data is exported: no auth tokens, PINs, API keys, speaker
 * templates or device secrets.
 */
class MemoryBackupService(private val store: CoreStore, private val viewFor: (String) -> MemoryView) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun exportUser(userId: String, password: String): BackupResult {
        checkUser(userId)
        val payload = buildPayload("user", userId)
        val bytes = PortableBackup.encrypt(payload.toString(), password)
        return BackupResult(bytes, store.sha256Hex(bytes), counts(payload))
    }

    fun exportSystem(adminId: String, password: String): BackupResult {
        val admin = store.getUser(adminId) ?: error("admin not found")
        require(admin.role == Role.ADMIN) { "admin role required" }
        val payload = buildPayload("system", null)
        val bytes = PortableBackup.encrypt(payload.toString(), password)
        return BackupResult(bytes, store.sha256Hex(bytes), counts(payload))
    }

    fun importUser(userId: String, bytes: ByteArray, password: String): Map<String, Int> {
        checkUser(userId)
        val root = parse(bytes, password)
        val kind = root["kind"]?.jsonPrimitive?.content
        val owner = root["ownerUserId"]?.jsonPrimitive?.contentOrNull
        require(kind == "user" && owner == userId) { "archive belongs to another user or is a system archive" }
        return importPayload(root, userId, false)
    }

    fun importSystem(adminId: String, bytes: ByteArray, password: String): Map<String, Int> {
        val admin = store.getUser(adminId) ?: error("admin not found")
        require(admin.role == Role.ADMIN) { "admin role required" }
        val root = parse(bytes, password)
        require(root["kind"]?.jsonPrimitive?.content == "system") { "system archive required" }
        return importPayload(root, adminId, true)
    }

    private fun buildPayload(kind: String, userId: String?): JsonObject {
        // A system archive intentionally excludes every user's personal space:
        // the admin must not be able to read private conversations or personal
        // memory by exporting the system. Personal recovery uses the owner's own
        // password-protected archive. Family/assistant shared memory is included.
        val users = if (kind == "system") emptyList() else listOfNotNull(userId?.let { store.getUser(it) })
        val memory = mutableListOf<MemoryItem>()
        for (u in users) {
            val view = viewFor(u.userId)
            memory += view.items("personal", u.userId, MemoryStatus.values().toSet(), 100_000)
        }
        if (kind == "system") {
            val shared = viewFor("")
            memory += shared.items("family", null, MemoryStatus.values().toSet(), 100_000)
            memory += shared.items("assistant", null, MemoryStatus.values().toSet(), 100_000)
        }
        val shopping = mutableListOf<JsonObject>()
        val reminders = mutableListOf<JsonObject>()
        val profiles = mutableListOf<JsonObject>()
        val projects = mutableListOf<JsonObject>()
        val conversations = mutableListOf<JsonObject>()
        for (u in users) {
            val view = viewFor(u.userId)
            for (i in store.listShopping("personal", u.userId, includeDone = true)) {
                shopping += buildJsonObject {
                    put("owner", u.userId); put("scope", i.scope); put("name", i.name)
                    put("quantity", i.quantity); put("done", i.done)
                }
            }
            for (t in store.listTasks(u.userId, "reminder", activeOnly = false)) {
                reminders += buildJsonObject {
                    put("owner", u.userId); put("payload", t.payload)
                    put("scheduledAt", t.scheduledAt); put("status", t.status)
                }
            }
            for (a in view.attributes(u.userId)) {
                profiles += buildJsonObject {
                    put("owner", u.userId); put("key", a.key); put("value", a.value)
                    put("type", a.valueType); put("confidence", a.confidence)
                    put("sourceRecordId", a.sourceRecordId); put("version", a.version)
                }
            }
            for (p in view.projects(u.userId)) {
                projects += buildJsonObject {
                    put("owner", u.userId); put("name", p.name); put("description", p.description)
                    put("goal", p.goal); put("status", p.status)
                }
            }
            for (m in store.exportMessages(u.userId)) {
                conversations += buildJsonObject {
                    put("owner", u.userId); put("conversation", m["conversationId"].toString())
                    put("role", m["role"].toString()); put("content", m["content"].toString())
                    put("createdAt", (m["createdAt"] as? Long) ?: 0L)
                }
            }
        }
        if (kind == "system") {
            for (i in store.listShopping("family", null, includeDone = true)) {
                shopping += buildJsonObject {
                    put("owner", "family"); put("scope", "family"); put("name", i.name)
                    put("quantity", i.quantity); put("done", i.done)
                }
            }
        }
        return buildJsonObject {
            put("format", "F5CB-memory")
            put("version", 1)
            put("kind", kind)
            put("ownerUserId", userId)
            put("exportedAt", System.currentTimeMillis())
            put("users", buildJsonArray {
                for (u in users) add(buildJsonObject {
                    put("userId", u.userId); put("displayName", u.displayName); put("role", u.role.name)
                })
            })
            put("memory", buildJsonArray { for (m in memory) add(json.encodeToJsonElement(MemoryItem.serializer(), m)) })
            put("shopping", buildJsonArray { for (s in shopping) add(s) })
            put("reminders", buildJsonArray { for (r in reminders) add(r) })
            put("profile", buildJsonArray { for (p in profiles) add(p) })
            put("projects", buildJsonArray { for (p in projects) add(p) })
            put("conversations", buildJsonArray { for (c in conversations) add(c) })
        }
    }

    private fun parse(bytes: ByteArray, password: String): JsonObject =
        json.parseToJsonElement(PortableBackup.decrypt(bytes, password)).jsonObject

    private fun importPayload(root: JsonObject, actorId: String, system: Boolean): Map<String, Int> {
        var memories = 0
        var shopping = 0
        var reminders = 0
        var profiles = 0
        var projects = 0
        root["memory"]?.jsonArray?.forEach { el ->
            val item = json.decodeFromJsonElement(MemoryItem.serializer(), el)
            val owner = if (item.space == "personal") (item.ownerUserId ?: actorId) else null
            if (!system && owner != actorId) return@forEach
            val target = viewFor(owner ?: actorId)
            val copy = item.copy(
                id = "mem_" + store.random(12),
                ownerUserId = owner,
                status = if (item.status == MemoryStatus.DELETED) MemoryStatus.DELETED else MemoryStatus.ACTIVE,
                sourceId = item.sourceId ?: target.addSource(owner, "portable_backup", null),
            )
            if (!target.isTombstoned(owner ?: actorId, copy.recordKey, copy.content)) {
                target.insertItem(copy)
                memories++
            }
        }
        root["shopping"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val owner = o["owner"]?.jsonPrimitive?.contentOrNull ?: actorId
            if (!system && owner != actorId) return@forEach
            val item = store.addShoppingItem(
                o["scope"]?.jsonPrimitive?.content ?: "personal",
                if (owner == "family") null else owner,
                o["name"]?.jsonPrimitive?.content ?: return@forEach,
                o["quantity"]?.jsonPrimitive?.contentOrNull,
            )
            if (o["done"]?.jsonPrimitive?.booleanOrNull == true) store.markShoppingItem(item.scope, item.ownerUserId, item.name, true)
            shopping++
        }
        root["reminders"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val owner = o["owner"]?.jsonPrimitive?.contentOrNull ?: actorId
            if (!system && owner != actorId) return@forEach
            val payload = o["payload"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            store.scheduleTask(owner, "reminder", payload, 3,
                o["scheduledAt"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(), null, 3)
            reminders++
        }
        root["profile"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val owner = o["owner"]?.jsonPrimitive?.contentOrNull ?: actorId
            if (!system && owner != actorId) return@forEach
            viewFor(owner).upsertAttribute(ProfileAttribute(
                id = "attr_" + store.random(12), userId = owner,
                key = o["key"]?.jsonPrimitive?.content ?: return@forEach,
                value = o["value"]?.jsonPrimitive?.content ?: "",
                valueType = o["type"]?.jsonPrimitive?.content ?: "text",
                confidence = o["confidence"]?.jsonPrimitive?.floatOrNull ?: 1.0f,
                sourceRecordId = o["sourceRecordId"]?.jsonPrimitive?.contentOrNull,
                status = "active", version = o["version"]?.jsonPrimitive?.intOrNull ?: 1,
            ))
            profiles++
        }
        root["projects"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val owner = o["owner"]?.jsonPrimitive?.contentOrNull ?: actorId
            if (!system && owner != actorId) return@forEach
            val now = System.currentTimeMillis()
            viewFor(owner).upsertProject(ProjectItem(
                id = "prj_" + store.random(12), userId = owner,
                name = o["name"]?.jsonPrimitive?.content ?: return@forEach,
                description = o["description"]?.jsonPrimitive?.content ?: "",
                goal = o["goal"]?.jsonPrimitive?.content ?: "",
                status = o["status"]?.jsonPrimitive?.content ?: "active",
                createdAt = now, updatedAt = now,
            ))
            projects++
        }
        // Conversations are restored as episodic messages only for the same owner.
        val convMap = mutableMapOf<String, String>()
        root["conversations"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val owner = o["owner"]?.jsonPrimitive?.contentOrNull ?: actorId
            if (!system && owner != actorId) return@forEach
            val sourceConv = o["conversation"]?.jsonPrimitive?.content ?: "portable"
            val conv = convMap.getOrPut("$owner:$sourceConv") {
                store.createConversation(null, owner)
            }
            val content = o["content"]?.jsonPrimitive?.content ?: ""
            val role = o["role"]?.jsonPrimitive?.content ?: "user"
            if (content.isNotBlank()) store.appendMessage(conv, owner, role, content)
        }
        return mapOf(
            "memory" to memories, "shopping" to shopping, "reminders" to reminders,
            "profile" to profiles, "projects" to projects,
        )
    }

    private fun counts(payload: JsonObject): Map<String, Int> = mapOf(
        "memory" to (payload["memory"]?.jsonArray?.size ?: 0),
        "shopping" to (payload["shopping"]?.jsonArray?.size ?: 0),
        "reminders" to (payload["reminders"]?.jsonArray?.size ?: 0),
        "profile" to (payload["profile"]?.jsonArray?.size ?: 0),
        "projects" to (payload["projects"]?.jsonArray?.size ?: 0),
        "conversations" to (payload["conversations"]?.jsonArray?.size ?: 0),
    )

    private fun checkUser(userId: String) { require(store.getUser(userId) != null) { "unknown user" } }

    fun encodeForApi(result: BackupResult): String = Base64.getEncoder().encodeToString(result.bytes)
    fun decodeFromApi(text: String): ByteArray = Base64.getDecoder().decode(text)
}
