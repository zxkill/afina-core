package dev.afina.core.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.afina.core.model.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class TokenRecord(
    val tokenId: String,
    val kind: String,
    val userId: String?,
    val deviceId: String?,
    val expiresAt: Long,
    val role: Role,
)

data class ShoppingItem(
    val id: String,
    val scope: String,
    val ownerUserId: String?,
    val name: String,
    val quantity: String?,
    val done: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** One user's installation/settings row for a module. */
data class UserIntegrationRow(
    val userId: String,
    val moduleId: String,
    val version: String,
    val enabled: Boolean,
    val settingsJson: String?,
    val secretsRef: String?,
    val status: String,
    val lastError: String?,
    val lastSync: Long?,
    val installedAt: Long,
)

/** Device row with client runtime information reported via capabilities. */
data class DeviceRuntimeRow(
    val deviceId: String,
    val name: String,
    val role: Role,
    val ownerUserId: String?,
    val appVersion: String?,
    val lastSeen: Long?,
    val capabilitiesJson: String?,
)

/** Installed module package on the server. */
data class InstalledModuleRow(
    val moduleId: String,
    val version: String,
    val type: String,
    val manifestJson: String,
    val packagePath: String?,
    val installedAt: Long,
    val official: Boolean,
    val signatureOk: Boolean,
    val enabled: Boolean,
)

data class TaskRecord(
    val taskId: String,
    val ownerUserId: String?,
    val type: String,
    val payload: String,
    val priority: Int,
    val scheduledAt: Long,
    val deadline: Long?,
    val status: String,
    val attempts: Int,
    val maxAttempts: Int,
)

data class PendingConfirmation(
    val id: String,
    val requestId: String,
    val userId: String,
    val deviceId: String,
    val prompt: String,
    val payload: String,
    val expiresAt: Long,
)

/**
 * SQLite storage for CORE-002. Sensitive content (memory text, speaker
 * templates, LLM credentials) is encrypted with Android Keystore AES-GCM.
 * Tokens and PINs are stored as salted hashes only.
 */
class CoreStore(context: Context) : SQLiteOpenHelper(context, "core.db", null, 8) {
    companion object {
        const val DB_NAME = "core.db"
        const val SCHEMA_VERSION = 8
    }

    private val appContext = context.applicationContext
    private val crypto = CryptoBox(appContext)
    private val rng = SecureRandom()
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE schema_version(version INTEGER NOT NULL)")
        db.insert("schema_version", null, ContentValues().apply { put("version", SCHEMA_VERSION) })

        db.execSQL("CREATE TABLE users(user_id TEXT PRIMARY KEY, display_name TEXT, role TEXT, pin_hash BLOB, pin_salt BLOB, created_at INTEGER, disabled INTEGER DEFAULT 0, failed_attempts INTEGER DEFAULT 0, lock_until INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE devices(device_id TEXT PRIMARY KEY, name TEXT, owner_user_id TEXT, role TEXT, created_at INTEGER, revoked INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE auth_tokens(token_hash TEXT PRIMARY KEY, token_id TEXT, kind TEXT, user_id TEXT, device_id TEXT, role TEXT, created_at INTEGER, expires_at INTEGER, revoked INTEGER DEFAULT 0, last_used INTEGER)")
        db.execSQL("CREATE TABLE sessions(session_id TEXT PRIMARY KEY, device_id TEXT, user_id TEXT, auth_level TEXT, identity_status TEXT, created_at INTEGER, last_seen INTEGER, expires_at INTEGER)")
        db.execSQL("CREATE TABLE conversations(conversation_id TEXT PRIMARY KEY, session_id TEXT, user_id TEXT, created_at INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE messages(message_id TEXT PRIMARY KEY, conversation_id TEXT, role TEXT, content BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_spaces(space_id TEXT PRIMARY KEY, kind TEXT, owner_user_id TEXT, name TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE memory_records(record_id TEXT PRIMARY KEY, space_id TEXT, owner_user_id TEXT, type TEXT, content BLOB, source TEXT, confidence REAL, created_at INTEGER, updated_at INTEGER, expires_at INTEGER, status TEXT, version INTEGER, record_key TEXT, valid_from INTEGER, valid_to INTEGER, last_verified INTEGER, salience REAL DEFAULT 0.5, sensitivity TEXT DEFAULT 'normal', origin TEXT DEFAULT 'user_stated', context_allowed INTEGER DEFAULT 1, cloud_allowed INTEGER DEFAULT 1, structured BLOB, source_id TEXT)")
        db.execSQL("CREATE TABLE speaker_templates(id INTEGER PRIMARY KEY AUTOINCREMENT, user_id TEXT, model TEXT, vector BLOB, created_at INTEGER)")
        db.execSQL("CREATE TABLE shopping_items(item_id TEXT PRIMARY KEY, scope TEXT, owner_user_id TEXT, name BLOB, quantity BLOB, done INTEGER, created_at INTEGER, updated_at INTEGER)")
        db.execSQL("CREATE TABLE tasks(task_id TEXT PRIMARY KEY, owner_user_id TEXT, type TEXT, payload BLOB, priority INTEGER, scheduled_at INTEGER, deadline INTEGER, status TEXT, attempts INTEGER, max_attempts INTEGER, created_at INTEGER, updated_at INTEGER, last_error TEXT)")
        db.execSQL("CREATE TABLE events(event_id TEXT PRIMARY KEY, type TEXT, payload BLOB, created_at INTEGER, persistent INTEGER, request_id TEXT)")
        db.execSQL("CREATE TABLE execution_records(execution_id TEXT PRIMARY KEY, request_id TEXT, session_id TEXT, user_id TEXT, skill_id TEXT, status TEXT, started_at INTEGER, finished_at INTEGER, error BLOB)")
        db.execSQL("CREATE TABLE audit_records(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, request_id TEXT, device_id TEXT, user_id TEXT, action TEXT, resource TEXT, decision TEXT, details TEXT)")
        db.execSQL("CREATE TABLE llm_usage(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, provider TEXT, model TEXT, tokens_in INTEGER, tokens_out INTEGER, cost REAL, request_id TEXT, user_id TEXT, category TEXT)")
        db.execSQL("CREATE TABLE llm_config(id INTEGER PRIMARY KEY CHECK(id=1), config BLOB, updated_at INTEGER)")
        db.execSQL("CREATE TABLE personality_config(id INTEGER PRIMARY KEY CHECK(id=1), name TEXT, config_json TEXT, updated_at INTEGER)")
        db.execSQL("CREATE TABLE nonces(device_id TEXT, nonce TEXT, created_at INTEGER, PRIMARY KEY(device_id, nonce))")
        db.execSQL("CREATE TABLE confirmations(confirmation_id TEXT PRIMARY KEY, request_id TEXT, user_id TEXT, device_id TEXT, prompt TEXT, payload BLOB, created_at INTEGER, expires_at INTEGER, used INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER)")
        createV4Tables(db)
        createV5Tables(db)
        createV6Tables(db)
        createV7Tables(db)
        createV8Tables(db)
        addDeviceRuntimeColumns(db)
        db.execSQL("CREATE INDEX idx_memory_space ON memory_records(space_id, owner_user_id, status)")
        db.execSQL("CREATE INDEX idx_auth_expiry ON auth_tokens(expires_at, revoked)")
        db.execSQL("CREATE INDEX idx_sessions_expiry ON sessions(expires_at)")
        db.execSQL("CREATE INDEX idx_shopping_scope ON shopping_items(scope, owner_user_id, done)")
        db.execSQL("CREATE INDEX idx_tasks_due ON tasks(status, scheduled_at)")
        db.execSQL("CREATE INDEX idx_messages_conversation ON messages(conversation_id, created_at)")
        db.execSQL("PRAGMA user_version=$SCHEMA_VERSION")
        seed(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            fun table(sql: String) { try { db.execSQL(sql) } catch (_: Throwable) {} }
            table("ALTER TABLE users ADD COLUMN failed_attempts INTEGER DEFAULT 0")
            table("ALTER TABLE users ADD COLUMN lock_until INTEGER DEFAULT 0")
            table("CREATE TABLE IF NOT EXISTS shopping_items(item_id TEXT PRIMARY KEY, scope TEXT, owner_user_id TEXT, name TEXT, quantity TEXT, done INTEGER, created_at INTEGER, updated_at INTEGER)")
            table("CREATE TABLE IF NOT EXISTS llm_config(id INTEGER PRIMARY KEY CHECK(id=1), config BLOB, updated_at INTEGER)")
            table("CREATE TABLE IF NOT EXISTS nonces(device_id TEXT, nonce TEXT, created_at INTEGER, PRIMARY KEY(device_id, nonce))")
            table("CREATE TABLE IF NOT EXISTS confirmations(confirmation_id TEXT PRIMARY KEY, request_id TEXT, user_id TEXT, device_id TEXT, prompt TEXT, payload BLOB, created_at INTEGER, expires_at INTEGER, used INTEGER DEFAULT 0)")
            table("CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT, updated_at INTEGER)")
            table("ALTER TABLE tasks ADD COLUMN last_error TEXT")
            table("CREATE INDEX IF NOT EXISTS idx_shopping_scope ON shopping_items(scope, owner_user_id, done)")
            table("CREATE INDEX IF NOT EXISTS idx_tasks_due ON tasks(status, scheduled_at)")
        }
        if (oldVersion < 4) migrateToV4(db)
        if (oldVersion < 5) migrateToV5(db)
        if (oldVersion < 6) migrateToV6(db)
        if (oldVersion < 7) migrateToV7(db)
        if (oldVersion < 8) migrateToV8(db)
        try { db.execSQL("UPDATE schema_version SET version=$SCHEMA_VERSION") } catch (_: Throwable) {}
        try { db.execSQL("PRAGMA user_version=$SCHEMA_VERSION") } catch (_: Throwable) {}
    }

    /**
     * Encrypts all previously plaintext user content and creates the CORE-002
     * tables. The whole DDL/data copy runs in the SQLiteOpenHelper transaction;
     * a failure rolls back to the CORE-001 schema. A pre-migration copy is kept
     * in files/core-pre-v4.db for manual recovery.
     */
    private fun migrateToV4(db: SQLiteDatabase) {
        try {
            val dbFile = appContext.getDatabasePath(DB_NAME)
            if (dbFile.isFile) {
                val target = File(appContext.filesDir, "core-pre-v4.db")
                val tmp = File(appContext.filesDir, "core-pre-v4.db.tmp")
                dbFile.inputStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                android.util.Log.i("CoreStore", "pre-v4 copy: ${target.absolutePath} ${target.length()}")
            }
        } catch (e: Throwable) {
            android.util.Log.e("CoreStore", "pre-v4 copy failed", e)
        }
        val t = { sql: String -> db.execSQL(sql) }

        // messages
        t("CREATE TABLE messages_v4(message_id TEXT PRIMARY KEY, conversation_id TEXT, role TEXT, content BLOB, created_at INTEGER)")
        db.rawQuery("SELECT message_id,conversation_id,role,content,created_at FROM messages", null).use { c ->
            while (c.moveToNext()) {
                val content = c.getString(3) ?: ""
                db.execSQL("INSERT INTO messages_v4(message_id,conversation_id,role,content,created_at) VALUES(?,?,?,?,?)",
                    arrayOf(c.getString(0), c.getString(1), c.getString(2), crypto.encrypt(content.toByteArray(Charsets.UTF_8)), c.getLong(4)))
            }
        }
        t("DROP TABLE messages"); t("ALTER TABLE messages_v4 RENAME TO messages")
        t("CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, created_at)")

        // shopping items
        t("CREATE TABLE shopping_v4(item_id TEXT PRIMARY KEY, scope TEXT, owner_user_id TEXT, name BLOB, quantity BLOB, done INTEGER, created_at INTEGER, updated_at INTEGER)")
        db.rawQuery("SELECT item_id,scope,owner_user_id,name,quantity,done,created_at,updated_at FROM shopping_items", null).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(3) ?: ""
                val qty = if (c.isNull(4)) null else c.getString(4)
                db.execSQL("INSERT INTO shopping_v4(item_id,scope,owner_user_id,name,quantity,done,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2),
                        crypto.encrypt(name.toByteArray(Charsets.UTF_8)),
                        qty?.let { crypto.encrypt(it.toByteArray(Charsets.UTF_8)) },
                        c.getInt(5), c.getLong(6), c.getLong(7)))
            }
        }
        t("DROP TABLE shopping_items"); t("ALTER TABLE shopping_v4 RENAME TO shopping_items")

        // tasks
        t("CREATE TABLE tasks_v4(task_id TEXT PRIMARY KEY, owner_user_id TEXT, type TEXT, payload BLOB, priority INTEGER, scheduled_at INTEGER, deadline INTEGER, status TEXT, attempts INTEGER, max_attempts INTEGER, created_at INTEGER, updated_at INTEGER, last_error TEXT)")
        db.rawQuery("SELECT task_id,owner_user_id,type,payload,priority,scheduled_at,deadline,status,attempts,max_attempts,created_at,updated_at,last_error FROM tasks", null).use { c ->
            while (c.moveToNext()) {
                val payload = c.getString(3) ?: "{}"
                db.execSQL("INSERT INTO tasks_v4(task_id,owner_user_id,type,payload,priority,scheduled_at,deadline,status,attempts,max_attempts,created_at,updated_at,last_error) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    arrayOf(c.getString(0), if (c.isNull(1)) null else c.getString(1), c.getString(2),
                        crypto.encrypt(payload.toByteArray(Charsets.UTF_8)), c.getInt(4), c.getLong(5),
                        if (c.isNull(6)) null else c.getLong(6), c.getString(7), c.getInt(8), c.getInt(9),
                        c.getLong(10), c.getLong(11), if (c.isNull(12)) null else c.getString(12)))
            }
        }
        t("DROP TABLE tasks"); t("ALTER TABLE tasks_v4 RENAME TO tasks")

        // events
        t("CREATE TABLE events_v4(event_id TEXT PRIMARY KEY, type TEXT, payload BLOB, created_at INTEGER, persistent INTEGER, request_id TEXT)")
        db.rawQuery("SELECT event_id,type,payload,created_at,persistent,request_id FROM events", null).use { c ->
            while (c.moveToNext()) {
                val payload = c.getString(2) ?: "{}"
                db.execSQL("INSERT INTO events_v4(event_id,type,payload,created_at,persistent,request_id) VALUES(?,?,?,?,?,?)",
                    arrayOf(c.getString(0), c.getString(1), crypto.encrypt(payload.toByteArray(Charsets.UTF_8)),
                        c.getLong(3), c.getInt(4), if (c.isNull(5)) null else c.getString(5)))
            }
        }
        t("DROP TABLE events"); t("ALTER TABLE events_v4 RENAME TO events")

        // execution error
        t("CREATE TABLE execution_v4(execution_id TEXT PRIMARY KEY, request_id TEXT, session_id TEXT, user_id TEXT, skill_id TEXT, status TEXT, started_at INTEGER, finished_at INTEGER, error BLOB)")
        db.rawQuery("SELECT execution_id,request_id,session_id,user_id,skill_id,status,started_at,finished_at,error FROM execution_records", null).use { c ->
            while (c.moveToNext()) {
                val err = if (c.isNull(8)) null else c.getString(8)
                db.execSQL("INSERT INTO execution_v4(execution_id,request_id,session_id,user_id,skill_id,status,started_at,finished_at,error) VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2),
                        if (c.isNull(3)) null else c.getString(3), c.getString(4), c.getString(5),
                        c.getLong(6), c.getLong(7), err?.let { crypto.encrypt(it.toByteArray(Charsets.UTF_8)) }))
            }
        }
        t("DROP TABLE execution_records"); t("ALTER TABLE execution_v4 RENAME TO execution_records")

        // Extend memory records (columns that may be absent in v3).
        val existing = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(memory_records)", null).use { c ->
            while (c.moveToNext()) existing += c.getString(1)
        }
        fun col(name: String, sql: String) { if (name !in existing) try { db.execSQL("ALTER TABLE memory_records ADD COLUMN $sql") } catch (_: Throwable) {} }
        col("record_key", "record_key TEXT")
        col("valid_from", "valid_from INTEGER")
        col("valid_to", "valid_to INTEGER")
        col("last_verified", "last_verified INTEGER")
        col("salience", "salience REAL DEFAULT 0.5")
        col("sensitivity", "sensitivity TEXT DEFAULT 'normal'")
        col("origin", "origin TEXT DEFAULT 'user_stated'")
        col("context_allowed", "context_allowed INTEGER DEFAULT 1")
        col("cloud_allowed", "cloud_allowed INTEGER DEFAULT 1")
        col("structured", "structured BLOB")
        col("source_id", "source_id TEXT")
        val usageCols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(llm_usage)", null).use { c -> while (c.moveToNext()) usageCols += c.getString(1) }
        if ("user_id" !in usageCols) try { db.execSQL("ALTER TABLE llm_usage ADD COLUMN user_id TEXT") } catch (_: Throwable) {}
        if ("category" !in usageCols) try { db.execSQL("ALTER TABLE llm_usage ADD COLUMN category TEXT") } catch (_: Throwable) {}
        createV4Tables(db)
        t("CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, created_at)")
        t("CREATE INDEX IF NOT EXISTS idx_shopping_scope ON shopping_items(scope, owner_user_id, done)")
        t("CREATE INDEX IF NOT EXISTS idx_tasks_due ON tasks(status, scheduled_at)")
        // VACUUM cannot run inside the upgrade transaction; do it on next open.
        File(appContext.filesDir, "v4_vacuum_pending").writeText("1")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        try { db.enableWriteAheadLogging() } catch (_: Throwable) {}
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        try { db.execSQL("PRAGMA secure_delete=ON") } catch (_: Throwable) {}
        val pending = File(appContext.filesDir, "v4_vacuum_pending")
        if (pending.isFile) {
            try {
                db.execSQL("VACUUM")
                pending.delete()
            } catch (_: Throwable) {}
        }
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        fun t(sql: String) { db.execSQL(sql) }
        t("CREATE TABLE IF NOT EXISTS memory_sources(source_id TEXT PRIMARY KEY, user_id TEXT, type TEXT, ref_id TEXT, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_evidence(evidence_id TEXT PRIMARY KEY, record_id TEXT, source_id TEXT, message_id TEXT, excerpt BLOB, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_revisions(revision_id TEXT PRIMARY KEY, record_id TEXT, version INTEGER, content BLOB, status TEXT, changed_by TEXT, reason BLOB, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_relations(relation_id TEXT PRIMARY KEY, from_id TEXT, to_id TEXT, relation TEXT, confidence REAL, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_entities(entity_id TEXT PRIMARY KEY, user_id TEXT, name BLOB, type TEXT, aliases BLOB, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_candidates(candidate_id TEXT PRIMARY KEY, job_id TEXT, space_id TEXT, owner_user_id TEXT, type TEXT, record_key TEXT, content BLOB, structured BLOB, source_id TEXT, confidence REAL, salience REAL, sensitivity TEXT, origin TEXT, status TEXT, created_at INTEGER, applied_record_id TEXT)")
        t("CREATE TABLE IF NOT EXISTS memory_embeddings(record_id TEXT, model TEXT, version TEXT, dim INTEGER, vector BLOB, updated_at INTEGER, PRIMARY KEY(record_id,model))")
        t("CREATE TABLE IF NOT EXISTS memory_conflicts(conflict_id TEXT PRIMARY KEY, user_id TEXT, record_key TEXT, record_a TEXT, record_b TEXT, status TEXT, created_at INTEGER, resolved_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_summaries(summary_id TEXT PRIMARY KEY, conversation_id TEXT, user_id TEXT, content BLOB, created_at INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS user_profiles(user_id TEXT PRIMARY KEY, display_name BLOB, summary BLOB, version INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS profile_attributes(attribute_id TEXT PRIMARY KEY, user_id TEXT, attribute_key TEXT, value BLOB, value_type TEXT, confidence REAL, source_record_id TEXT, status TEXT, version INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_jobs(job_id TEXT PRIMARY KEY, idempotency_key TEXT UNIQUE, type TEXT, user_id TEXT, conversation_id TEXT, status TEXT, priority INTEGER, scheduled_at INTEGER, attempts INTEGER, max_attempts INTEGER, payload BLOB, last_error TEXT, created_at INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_feedback(feedback_id TEXT PRIMARY KEY, record_id TEXT, user_id TEXT, action TEXT, value BLOB, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_access_policies(policy_id TEXT PRIMARY KEY, user_id TEXT, space_kind TEXT, category TEXT, context_allowed INTEGER, cloud_allowed INTEGER, auto_extract INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_deletion_records(deletion_id TEXT PRIMARY KEY, user_id TEXT, record_id TEXT, scope TEXT, reason TEXT, record_key TEXT, content_hash TEXT, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS projects(project_id TEXT PRIMARY KEY, user_id TEXT, name BLOB, description BLOB, goal BLOB, status TEXT, created_at INTEGER, updated_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS project_links(link_id TEXT PRIMARY KEY, project_id TEXT, conversation_id TEXT, memory_id TEXT, relation TEXT, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS memory_index_terms(record_id TEXT, token TEXT, weight REAL, PRIMARY KEY(record_id,token))")
        t("CREATE TABLE IF NOT EXISTS memory_attachments(attachment_id TEXT PRIMARY KEY, user_id TEXT, record_id TEXT, name BLOB, mime TEXT, created_at INTEGER)")
        t("CREATE TABLE IF NOT EXISTS llm_reservations(reservation_id TEXT PRIMARY KEY, request_id TEXT UNIQUE, user_id TEXT, category TEXT, estimated_cost REAL, actual_cost REAL, status TEXT, created_at INTEGER, updated_at INTEGER)")
        t("CREATE INDEX IF NOT EXISTS idx_records_owner ON memory_records(owner_user_id, space_id, status, updated_at)")
        t("CREATE INDEX IF NOT EXISTS idx_records_key ON memory_records(owner_user_id, space_id, record_key, status)")
        t("CREATE INDEX IF NOT EXISTS idx_evidence_record ON memory_evidence(record_id)")
        t("CREATE INDEX IF NOT EXISTS idx_candidates_status ON memory_candidates(owner_user_id, status, created_at)")
        t("CREATE INDEX IF NOT EXISTS idx_jobs_due ON memory_jobs(status, scheduled_at, priority)")
        t("CREATE INDEX IF NOT EXISTS idx_index_token ON memory_index_terms(token)")
        t("CREATE INDEX IF NOT EXISTS idx_profile_user ON profile_attributes(user_id, status)")
        t("CREATE INDEX IF NOT EXISTS idx_projects_user ON projects(user_id, status)")
        t("CREATE INDEX IF NOT EXISTS idx_reservations_status ON llm_reservations(status, created_at)")
    }

    /**
     * CORE-002.8 (client UX): per-user module state, tool allowlists, tool audit
     * and client task mirror. Additive migration; existing data is untouched.
     */
    private fun createV5Tables(db: SQLiteDatabase) {
        fun t(sql: String) { db.execSQL(sql) }
        t("CREATE TABLE IF NOT EXISTS user_integrations(user_id TEXT NOT NULL, module_id TEXT NOT NULL, version TEXT, enabled INTEGER DEFAULT 1, settings_json TEXT, secrets_ref TEXT, status TEXT DEFAULT 'connected', last_error TEXT, last_sync INTEGER, installed_at INTEGER, PRIMARY KEY(user_id, module_id))")
        t("CREATE TABLE IF NOT EXISTS user_tool_permissions(user_id TEXT NOT NULL, tool_id TEXT NOT NULL, allowed INTEGER DEFAULT 1, updated_at INTEGER, PRIMARY KEY(user_id, tool_id))")
        t("CREATE TABLE IF NOT EXISTS tool_audit(audit_id INTEGER PRIMARY KEY AUTOINCREMENT, user_id TEXT, device_id TEXT, module_id TEXT, tool_id TEXT, request_id TEXT, started_at INTEGER, finished_at INTEGER, ok INTEGER, error_code TEXT, args_hash TEXT)")
        t("CREATE TABLE IF NOT EXISTS client_tasks(task_id TEXT PRIMARY KEY, user_id TEXT, device_id TEXT, type TEXT, payload_json TEXT, trigger_at INTEGER, status TEXT, created_at INTEGER, fired_at INTEGER)")
        t("CREATE INDEX IF NOT EXISTS idx_user_integrations_user ON user_integrations(user_id, module_id)")
        t("CREATE INDEX IF NOT EXISTS idx_tool_audit_user ON tool_audit(user_id, started_at)")
        t("CREATE INDEX IF NOT EXISTS idx_tool_audit_request ON tool_audit(request_id)")
        t("CREATE INDEX IF NOT EXISTS idx_client_tasks_user ON client_tasks(user_id, status, trigger_at)")
    }

    private fun addDeviceRuntimeColumns(db: SQLiteDatabase) {
        val existing = mutableSetOf<String>()
        try {
            db.rawQuery("PRAGMA table_info(devices)", null).use { c ->
                while (c.moveToNext()) existing += c.getString(1)
            }
        } catch (_: Throwable) {}
        for ((name, sql) in listOf(
            "app_version" to "ALTER TABLE devices ADD COLUMN app_version TEXT",
            "capabilities_json" to "ALTER TABLE devices ADD COLUMN capabilities_json TEXT",
            "settings_json" to "ALTER TABLE devices ADD COLUMN settings_json TEXT",
            "last_seen" to "ALTER TABLE devices ADD COLUMN last_seen INTEGER",
        )) {
            if (name !in existing) {
                try { db.execSQL(sql) } catch (_: Throwable) {}
            }
        }
    }

    private fun migrateToV5(db: SQLiteDatabase) {
        try {
            createV5Tables(db)
            addDeviceRuntimeColumns(db)
            try { db.execSQL("PRAGMA secure_delete=ON") } catch (_: Throwable) {}
        } catch (e: Throwable) {
            android.util.Log.e("CoreStore", "v5 migration failed", e)
            throw e
        }
    }

    /**
     * CORE-003.2: multi-user status/creator and encrypted per-user module
     * secrets. Secrets are stored as one encrypted JSON blob per module.
     */
    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS user_secrets(user_id TEXT NOT NULL, module_id TEXT NOT NULL, secrets BLOB, updated_at INTEGER, PRIMARY KEY(user_id, module_id))")
        val existing = mutableSetOf<String>()
        try {
            db.rawQuery("PRAGMA table_info(users)", null).use { c ->
                while (c.moveToNext()) existing += c.getString(1)
            }
        } catch (_: Throwable) {}
        for ((name, sql) in listOf(
            "status" to "ALTER TABLE users ADD COLUMN status TEXT DEFAULT 'active'",
            "created_by" to "ALTER TABLE users ADD COLUMN created_by TEXT",
        )) {
            if (name !in existing) {
                try { db.execSQL(sql) } catch (_: Throwable) {}
            }
        }
    }

    private fun migrateToV6(db: SQLiteDatabase) {
        try {
            createV6Tables(db)
        } catch (e: Throwable) {
            android.util.Log.e("CoreStore", "v6 migration failed", e)
            throw e
        }
    }

    /** CORE-003.3: installed module packages (manifest + signature metadata). */
    private fun createV7Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS installed_modules(module_id TEXT, version TEXT, type TEXT, manifest_json TEXT, package_path TEXT, installed_at INTEGER, official INTEGER, signature_ok INTEGER, enabled INTEGER DEFAULT 1, PRIMARY KEY(module_id, version))")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_installed_modules_id ON installed_modules(module_id)")
    }

    private fun migrateToV7(db: SQLiteDatabase) {
        try {
            createV7Tables(db)
        } catch (e: Throwable) {
            android.util.Log.e("CoreStore", "v7 migration failed", e)
            throw e
        }
    }

    /** CORE-004: editable dashboard screens and widget instances. */
    private fun createV8Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS dashboard_screens(user_id TEXT NOT NULL, screen_id TEXT NOT NULL, name TEXT NOT NULL, position INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(user_id, screen_id))")
        db.execSQL("CREATE TABLE IF NOT EXISTS dashboard_widgets(instance_id TEXT PRIMARY KEY, user_id TEXT NOT NULL, screen_id TEXT NOT NULL, kind TEXT NOT NULL, module_id TEXT, widget_id TEXT, tool_name TEXT, size TEXT NOT NULL, position INTEGER NOT NULL, settings_json TEXT, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_dashboard_screens_user ON dashboard_screens(user_id, position)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_dashboard_widgets_screen ON dashboard_widgets(user_id, screen_id, position)")
    }

    private fun migrateToV8(db: SQLiteDatabase) {
        try {
            createV8Tables(db)
        } catch (e: Throwable) {
            android.util.Log.e("CoreStore", "v8 migration failed", e)
            throw e
        }
    }

    private fun seed(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        // CORE-002.3: never seed default accounts or write development PINs.
        // The first owner is created through the local onboarding UI.
        for ((kind, owner, name) in listOf<Triple<String, String?, String>>(
            Triple("family", null, "Семья"),
            Triple("assistant", null, "Помощник"),
            Triple("guest", null, "Гость"),
        )) {
            db.insertWithOnConflict("memory_spaces", null, ContentValues().apply {
                put("space_id", spaceId(kind, owner)); put("kind", kind)
                if (owner == null) putNull("owner_user_id") else put("owner_user_id", owner)
                put("name", name); put("created_at", now)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        }
        db.insertWithOnConflict("personality_config", null, ContentValues().apply {
            put("id", 1); put("name", "Компаньон")
            put("config_json", "{\"tone\":\"calm, precise, honest\",\"initiative\":\"low\"}")
            put("updated_at", now)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    // ---------------------------------------------------------------- users

    fun spaceId(kind: String, ownerUserId: String?): String =
        if (kind == "personal") "personal:${ownerUserId ?: "unknown"}" else kind

    fun ensureMemorySpace(kind: String, ownerUserId: String?): String {
        val sid = spaceId(kind, ownerUserId)
        writableDatabase.insertWithOnConflict("memory_spaces", null, ContentValues().apply {
            put("space_id", sid); put("kind", kind); put("owner_user_id", ownerUserId)
            put("name", if (kind == "personal") "Личное" else kind); put("created_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)
        return sid
    }

    fun getUser(userId: String): UserAccount? {
        val c = readableDatabase.rawQuery(
            "SELECT user_id,display_name,role,status,created_by FROM users WHERE user_id=? AND disabled=0 AND COALESCE(status,'active')!='blocked'",
            arrayOf(userId),
        )
        return try {
            if (!c.moveToFirst()) null else UserAccount(
                c.getString(0), c.getString(1), Role.valueOf(c.getString(2)),
                c.getString(3) ?: "active",
                if (c.isNull(4)) null else c.getString(4),
            )
        } finally { c.close() }
    }

    fun listUsers(): List<UserAccount> {
        val out = mutableListOf<UserAccount>()
        val c = readableDatabase.rawQuery(
            "SELECT user_id,display_name,role,status,created_by FROM users WHERE disabled=0 ORDER BY user_id",
            null,
        )
        while (c.moveToNext()) out += UserAccount(
            c.getString(0), c.getString(1), Role.valueOf(c.getString(2)),
            c.getString(3) ?: "active",
            if (c.isNull(4)) null else c.getString(4),
        )
        c.close(); return out
    }

    fun setUserStatus(userId: String, status: String): Boolean {
        val n = writableDatabase.update("users", ContentValues().apply {
            put("status", status.take(16))
            put("disabled", if (status == "blocked") 1 else 0)
        }, "user_id=?", arrayOf(userId))
        if (status == "blocked") {
            writableDatabase.execSQL("UPDATE auth_tokens SET revoked=1 WHERE user_id=?", arrayOf(userId))
        }
        return n > 0
    }

    fun verifyPin(userId: String, pin: String): Boolean {
        val now = System.currentTimeMillis()
        val c = readableDatabase.rawQuery("SELECT pin_hash,pin_salt,disabled,lock_until FROM users WHERE user_id=?", arrayOf(userId))
        return try {
            if (!c.moveToFirst() || c.getInt(2) != 0) false
            else if (c.getLong(3) > now) false
            else MessageDigest.isEqual(c.getBlob(0), hashPin(pin, c.getBlob(1)))
        } finally { c.close() }
    }

    fun lockState(userId: String): Pair<Int, Long> {
        val c = readableDatabase.rawQuery("SELECT failed_attempts,lock_until FROM users WHERE user_id=?", arrayOf(userId))
        return try {
            if (!c.moveToFirst()) Pair(0, 0L) else Pair(c.getInt(0), c.getLong(1))
        } finally { c.close() }
    }

    fun recordFailedLogin(userId: String, maxAttempts: Int = 5, lockMs: Long = 60_000): Pair<Int, Long> {
        val (attempts, _) = lockState(userId)
        val next = attempts + 1
        val lockUntil = if (next >= maxAttempts) System.currentTimeMillis() + lockMs else 0L
        writableDatabase.execSQL(
            "UPDATE users SET failed_attempts=?, lock_until=? WHERE user_id=?",
            arrayOf(if (next >= maxAttempts) 0 else next, lockUntil, userId),
        )
        return Pair(next, lockUntil)
    }

    fun clearFailedLogin(userId: String) {
        writableDatabase.execSQL("UPDATE users SET failed_attempts=0, lock_until=0 WHERE user_id=?", arrayOf(userId))
    }

    fun setUserRole(userId: String, role: Role) {
        writableDatabase.execSQL("UPDATE users SET role=? WHERE user_id=?", arrayOf(role.name, userId))
    }

    /** Local owner recovery / password change. Caller must have physical confirmation. */
    fun setUserPin(userId: String, pin: String): Boolean {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        return try {
            val n = writableDatabase.update("users", ContentValues().apply {
                put("pin_hash", hashPin(pin, salt)); put("pin_salt", salt)
                put("failed_attempts", 0); put("lock_until", 0)
            }, "user_id=? AND disabled=0", arrayOf(userId))
            n > 0
        } catch (_: Throwable) { false }
    }

    fun firstAdmin(): UserAccount? =
        listUsers().firstOrNull { it.role == Role.ADMIN }

    fun createUser(userId: String, displayName: String, role: Role, pin: String, createdBy: String? = null): Boolean {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        return try {
            writableDatabase.insertOrThrow("users", null, ContentValues().apply {
                put("user_id", userId); put("display_name", displayName); put("role", role.name)
                put("pin_hash", hashPin(pin, salt)); put("pin_salt", salt)
                put("created_at", System.currentTimeMillis()); put("disabled", 0)
                put("failed_attempts", 0); put("lock_until", 0)
                put("status", "active"); put("created_by", createdBy)
            })
            ensureMemorySpace("personal", userId)
            true
        } catch (_: Throwable) { false }
    }

    // -------------------------------------------------------------- devices

    fun createDevice(name: String, ownerUserId: String?, role: Role, ttlMs: Long = 30L * 24 * 3600 * 1000): Pair<DeviceAccount, String> {
        val id = "dev_" + random(9)
        writableDatabase.insertOrThrow("devices", null, ContentValues().apply {
            put("device_id", id); put("name", name); put("owner_user_id", ownerUserId)
            put("role", role.name); put("created_at", System.currentTimeMillis()); put("revoked", 0)
        })
        val token = newToken("device", ownerUserId, id, role, ttlMs)
        return Pair(DeviceAccount(id, name, role, ownerUserId), token)
    }

    fun getDevice(deviceId: String): DeviceAccount? {
        val c = readableDatabase.rawQuery("SELECT device_id,name,owner_user_id,role FROM devices WHERE device_id=? AND revoked=0", arrayOf(deviceId))
        return try {
            if (!c.moveToFirst()) null else DeviceAccount(
                c.getString(0), c.getString(1), Role.valueOf(c.getString(3)),
                if (c.isNull(2)) null else c.getString(2),
            )
        } finally { c.close() }
    }

    fun listDevices(): List<DeviceAccount> {
        val out = mutableListOf<DeviceAccount>()
        val c = readableDatabase.rawQuery("SELECT device_id,name,owner_user_id,role FROM devices WHERE revoked=0 ORDER BY created_at", null)
        while (c.moveToNext()) out += DeviceAccount(
            c.getString(0), c.getString(1), Role.valueOf(c.getString(3)),
            if (c.isNull(2)) null else c.getString(2),
        )
        c.close(); return out
    }

    fun revokeDevice(deviceId: String) {
        writableDatabase.execSQL("UPDATE devices SET revoked=1 WHERE device_id=?", arrayOf(deviceId))
        writableDatabase.execSQL("UPDATE auth_tokens SET revoked=1 WHERE device_id=?", arrayOf(deviceId))
    }

    fun setDeviceRole(deviceId: String, role: Role) {
        writableDatabase.execSQL("UPDATE devices SET role=? WHERE device_id=?", arrayOf(role.name, deviceId))
    }

    fun setDeviceOwnerIfEmpty(deviceId: String, userId: String) {
        writableDatabase.execSQL("UPDATE devices SET owner_user_id=? WHERE device_id=? AND owner_user_id IS NULL",
            arrayOf(userId, deviceId))
    }

    fun setDeviceName(deviceId: String, name: String) {
        writableDatabase.execSQL("UPDATE devices SET name=? WHERE device_id=?", arrayOf(name, deviceId))
    }

    /** Client runtime info reported by POST /v1/client/capabilities. */
    fun updateDeviceRuntime(
        deviceId: String,
        appVersion: String? = null,
        capabilitiesJson: String? = null,
        lastSeen: Long = System.currentTimeMillis(),
    ) {
        val values = ContentValues().apply {
            put("last_seen", lastSeen)
            if (appVersion != null) put("app_version", appVersion.take(32))
            if (capabilitiesJson != null) put("capabilities_json", capabilitiesJson.take(8000))
        }
        writableDatabase.update("devices", values, "device_id=?", arrayOf(deviceId))
    }

    fun deviceRuntime(deviceId: String): DeviceRuntimeRow? {
        val c = readableDatabase.rawQuery(
            "SELECT device_id,name,owner_user_id,role,app_version,last_seen,capabilities_json FROM devices WHERE device_id=? AND revoked=0",
            arrayOf(deviceId),
        )
        return try {
            if (!c.moveToFirst()) null else DeviceRuntimeRow(
                c.getString(0), c.getString(1),
                Role.valueOf(c.getString(3)),
                if (c.isNull(2)) null else c.getString(2),
                if (c.isNull(4)) null else c.getString(4),
                if (c.isNull(5)) null else c.getLong(5),
                if (c.isNull(6)) null else c.getString(6),
            )
        } finally { c.close() }
    }

    fun listDeviceRuntime(): List<DeviceRuntimeRow> {
        val out = mutableListOf<DeviceRuntimeRow>()
        val c = readableDatabase.rawQuery(
            "SELECT device_id,name,owner_user_id,role,app_version,last_seen,capabilities_json FROM devices WHERE revoked=0 ORDER BY created_at",
            null,
        )
        while (c.moveToNext()) out += DeviceRuntimeRow(
            c.getString(0), c.getString(1),
            Role.valueOf(c.getString(3)),
            if (c.isNull(2)) null else c.getString(2),
            if (c.isNull(4)) null else c.getString(4),
            if (c.isNull(5)) null else c.getLong(5),
            if (c.isNull(6)) null else c.getString(6),
        )
        c.close(); return out
    }

    // --------------------------------------------------------------- tokens

    fun newToken(kind: String, userId: String?, deviceId: String?, role: Role, ttlMs: Long): String {
        val raw = random(32)
        val id = "tok_" + random(9)
        val now = System.currentTimeMillis()
        writableDatabase.insertOrThrow("auth_tokens", null, ContentValues().apply {
            put("token_hash", tokenHash(raw)); put("token_id", id); put("kind", kind)
            put("user_id", userId); put("device_id", deviceId); put("role", role.name)
            put("created_at", now); put("expires_at", now + ttlMs); put("revoked", 0); put("last_used", now)
        })
        return raw
    }

    fun authenticateToken(token: String): TokenRecord? {
        val h = tokenHash(token)
        val c = readableDatabase.rawQuery(
            "SELECT token_id,kind,user_id,device_id,role,expires_at,revoked FROM auth_tokens WHERE token_hash=? LIMIT 1",
            arrayOf(h),
        )
        return try {
            if (!c.moveToFirst() || c.getInt(6) != 0 || c.getLong(5) < System.currentTimeMillis()) null
            else {
                writableDatabase.execSQL("UPDATE auth_tokens SET last_used=? WHERE token_hash=?", arrayOf(System.currentTimeMillis(), h))
                TokenRecord(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2),
                    if (c.isNull(3)) null else c.getString(3), c.getLong(5), Role.valueOf(c.getString(4)))
            }
        } finally { c.close() }
    }

    fun rotateToken(oldToken: String): String? {
        val rec = authenticateToken(oldToken) ?: return null
        revokeToken(oldToken)
        return if (rec.kind == "device") {
            newToken("device", rec.userId, rec.deviceId, rec.role, 30L * 24 * 3600 * 1000)
        } else {
            newToken("user", rec.userId, rec.deviceId, rec.role, 8L * 3600 * 1000)
        }
    }

    fun revokeToken(token: String) {
        writableDatabase.execSQL("UPDATE auth_tokens SET revoked=1 WHERE token_hash=?", arrayOf(tokenHash(token)))
    }

    fun revokeUserTokens(userId: String) {
        writableDatabase.execSQL("UPDATE auth_tokens SET revoked=1 WHERE user_id=?", arrayOf(userId))
    }

    fun cleanupExpired() {
        val now = System.currentTimeMillis()
        writableDatabase.execSQL("DELETE FROM auth_tokens WHERE expires_at<? OR revoked=1", arrayOf(now))
        writableDatabase.execSQL("DELETE FROM sessions WHERE expires_at<?", arrayOf(now))
        writableDatabase.execSQL("DELETE FROM nonces WHERE created_at<?", arrayOf(now - 10 * 60_000))
        writableDatabase.execSQL("DELETE FROM confirmations WHERE expires_at<?", arrayOf(now - 3600_000))
    }

    // ------------------------------------------------------------- sessions

    fun createSession(deviceId: String, userId: String?, status: IdentityStatus, authLevel: AuthLevel, ttlMs: Long = 2 * 3600 * 1000): AuthSession {
        val id = "sess_" + random(12)
        val now = System.currentTimeMillis()
        val expires = now + ttlMs
        writableDatabase.insertOrThrow("sessions", null, ContentValues().apply {
            put("session_id", id); put("device_id", deviceId); put("user_id", userId)
            put("auth_level", authLevel.name); put("identity_status", status.name)
            put("created_at", now); put("last_seen", now); put("expires_at", expires)
        })
        return AuthSession(id, deviceId, userId, authLevel, status, expires)
    }

    fun getSession(id: String, deviceId: String? = null): AuthSession? {
        val c = readableDatabase.rawQuery(
            "SELECT session_id,device_id,user_id,auth_level,identity_status,expires_at FROM sessions WHERE session_id=?",
            arrayOf(id),
        )
        return try {
            if (!c.moveToFirst()) null else {
                val dev = c.getString(1)
                if (deviceId != null && dev != deviceId) null
                else if (c.getLong(5) < System.currentTimeMillis()) null
                else AuthSession(c.getString(0), dev, if (c.isNull(2)) null else c.getString(2),
                    AuthLevel.valueOf(c.getString(3)), IdentityStatus.valueOf(c.getString(4)), c.getLong(5))
            }
        } finally { c.close() }
    }

    fun touchSession(id: String) {
        val now = System.currentTimeMillis()
        // Sliding idle expiry: an active conversation survives a client restart
        // and normal pauses, but still expires after two hours of inactivity.
        writableDatabase.execSQL(
            "UPDATE sessions SET last_seen=?, expires_at=? WHERE session_id=?",
            arrayOf(now, now + 2L * 3600 * 1000, id),
        )
    }

    // -------------------------------------------------------- conversations

    fun createConversation(sessionId: String?, userId: String?): String {
        val id = "conv_" + random(12)
        val now = System.currentTimeMillis()
        writableDatabase.insertOrThrow("conversations", null, ContentValues().apply {
            put("conversation_id", id); put("session_id", sessionId); put("user_id", userId)
            put("created_at", now); put("updated_at", now)
        })
        return id
    }

    fun sessionForConversation(conversationId: String): String? {
        val c = readableDatabase.rawQuery("SELECT session_id FROM conversations WHERE conversation_id=?", arrayOf(conversationId))
        return try { if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null } finally { c.close() }
    }

    @Synchronized
    fun conversationForSession(sessionId: String?, userId: String?, deviceId: String? = null): String? {
        if (sessionId == null || userId == null) return null
        val session = getSession(sessionId, deviceId) ?: return null
        if (session.userId != userId) return null
        val c = readableDatabase.rawQuery(
            "SELECT conversation_id FROM conversations WHERE session_id=? AND user_id=? ORDER BY created_at DESC LIMIT 1",
            arrayOf(sessionId, userId),
        )
        val found = try { if (c.moveToFirst()) c.getString(0) else null } finally { c.close() }
        if (found != null) return found
        return createConversation(sessionId, userId)
    }

    fun appendMessage(conversationId: String, userId: String, role: String, content: String): Boolean {
        val owner = readableDatabase.rawQuery("SELECT user_id FROM conversations WHERE conversation_id=?", arrayOf(conversationId))
        val ok = try { owner.moveToFirst() && owner.getString(0) == userId } finally { owner.close() }
        if (!ok) return false
        val now = System.currentTimeMillis()
        writableDatabase.insert("messages", null, ContentValues().apply {
            put("message_id", "msg_" + random(12)); put("conversation_id", conversationId)
            put("role", role); put("content", crypto.encrypt(content.toByteArray(Charsets.UTF_8))); put("created_at", now)
        })
        writableDatabase.execSQL("UPDATE conversations SET updated_at=? WHERE conversation_id=?", arrayOf(now, conversationId))
        return true
    }

    fun recentMessages(conversationId: String, userId: String, limit: Int = 12): List<Pair<String, String>> {
        val c = readableDatabase.rawQuery(
            "SELECT m.role,m.content FROM messages m JOIN conversations c ON c.conversation_id=m.conversation_id " +
                "WHERE m.conversation_id=? AND c.user_id=? ORDER BY m.created_at DESC LIMIT ?",
            arrayOf(conversationId, userId, limit.toString()),
        )
        val out = mutableListOf<Pair<String, String>>()
        while (c.moveToNext()) {
            val text = try { String(crypto.decrypt(c.getBlob(1)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            out += c.getString(0) to text
        }
        c.close()
        return out.reversed()
    }

    fun messageCount(): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null)
        return try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
    }

    fun exportMessages(userId: String, limit: Int = 1000): List<Map<String, Any?>> {
        val c = readableDatabase.rawQuery(
            "SELECT c.conversation_id,m.role,m.content,m.created_at FROM messages m " +
                "JOIN conversations c ON c.conversation_id=m.conversation_id " +
                "WHERE c.user_id=? ORDER BY m.created_at LIMIT ?",
            arrayOf(userId, limit.toString()),
        )
        val out = mutableListOf<Map<String, Any?>>()
        while (c.moveToNext()) {
            val text = try { String(crypto.decrypt(c.getBlob(2)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            out += mapOf(
                "conversationId" to c.getString(0), "role" to c.getString(1),
                "content" to text, "createdAt" to c.getLong(3),
            )
        }
        c.close(); return out
    }

    fun history(conversationId: String, userId: String, limit: Int = 100): List<Triple<String, String, Long>> {
        val owner = readableDatabase.rawQuery("SELECT user_id FROM conversations WHERE conversation_id=?", arrayOf(conversationId))
        val ok = try { owner.moveToFirst() && owner.getString(0) == userId } finally { owner.close() }
        if (!ok) return emptyList()
        val c = readableDatabase.rawQuery(
            "SELECT role,content,created_at FROM messages WHERE conversation_id=? ORDER BY created_at LIMIT ?",
            arrayOf(conversationId, limit.toString()),
        )
        val out = mutableListOf<Triple<String, String, Long>>()
        while (c.moveToNext()) {
            val text = try { String(crypto.decrypt(c.getBlob(1)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            out += Triple(c.getString(0), text, c.getLong(2))
        }
        c.close(); return out
    }

    // --------------------------------------------------------------- memory

    fun addMemory(spaceKind: String, ownerUserId: String?, type: String, content: String,
                  source: String, confidence: Float, expiresAt: Long? = null): MemoryRecord {
        val sid = ensureMemorySpace(spaceKind, ownerUserId)
        val id = "mem_" + random(12)
        val now = System.currentTimeMillis()
        val enc = crypto.encrypt(content.toByteArray(Charsets.UTF_8))
        writableDatabase.insertOrThrow("memory_records", null, ContentValues().apply {
            put("record_id", id); put("space_id", sid); put("owner_user_id", ownerUserId)
            put("type", type); put("content", enc); put("source", source)
            put("confidence", confidence); put("created_at", now); put("updated_at", now)
            put("expires_at", expiresAt); put("status", "active"); put("version", 1)
        })
        return MemoryRecord(id, spaceKind, ownerUserId, type, content, source, confidence, now, now, expiresAt, "active", 1)
    }

    fun listMemory(spaceKind: String, ownerUserId: String?, limit: Int = 50): List<MemoryRecord> {
        val sid = spaceId(spaceKind, ownerUserId)
        val c = readableDatabase.rawQuery(
            "SELECT record_id,space_id,owner_user_id,type,content,source,confidence,created_at,updated_at,expires_at,status,version FROM memory_records WHERE space_id=? AND status IN ('ACTIVE','active') ORDER BY updated_at DESC LIMIT ?",
            arrayOf(sid, limit.toString()),
        )
        val out = mutableListOf<MemoryRecord>()
        while (c.moveToNext()) {
            val expires = if (c.isNull(9)) null else c.getLong(9)
            if (expires != null && expires < System.currentTimeMillis()) continue
            val content = try { String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8) } catch (_: Throwable) { "<decrypt-error>" }
            out += MemoryRecord(c.getString(0), spaceKind, if (c.isNull(2)) null else c.getString(2),
                c.getString(3), content, c.getString(5), c.getFloat(6), c.getLong(7), c.getLong(8),
                expires, c.getString(10), c.getInt(11))
        }
        c.close(); return out
    }

    fun deleteMemory(recordId: String, ownerUserId: String?): Boolean =
        if (ownerUserId == null) writableDatabase.delete("memory_records", "record_id=? AND owner_user_id IS NULL", arrayOf(recordId)) > 0
        else writableDatabase.delete("memory_records", "record_id=? AND owner_user_id=?", arrayOf(recordId, ownerUserId)) > 0

    fun addSpeakerTemplate(userId: String, model: String, vector: FloatArray) {
        writableDatabase.insertOrThrow("speaker_templates", null, ContentValues().apply {
            put("user_id", userId); put("model", model); put("vector", crypto.encrypt(floatsToBytes(vector)))
            put("created_at", System.currentTimeMillis())
        })
    }

    fun speakerTemplates(userId: String? = null): List<Triple<String, String, FloatArray>> {
        val out = mutableListOf<Triple<String, String, FloatArray>>()
        val sql = if (userId == null) "SELECT user_id,model,vector FROM speaker_templates ORDER BY id"
        else "SELECT user_id,model,vector FROM speaker_templates WHERE user_id=? ORDER BY id"
        val args = if (userId == null) null else arrayOf(userId)
        val c = readableDatabase.rawQuery(sql, args)
        while (c.moveToNext()) {
            val v = try { bytesToFloats(crypto.decrypt(c.getBlob(2))) } catch (_: Throwable) { FloatArray(0) }
            if (v.isNotEmpty()) out += Triple(c.getString(0), c.getString(1), v)
        }
        c.close(); return out
    }

    fun deleteSpeakerTemplates(userId: String) {
        writableDatabase.delete("speaker_templates", "user_id=?", arrayOf(userId))
    }

    // ------------------------------------------------------------- shopping

    @Synchronized
    fun addShoppingItem(scope: String, ownerUserId: String?, name: String, quantity: String? = null): ShoppingItem {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = findShoppingItem(db, scope, ownerUserId, name)
            if (existing != null) {
                if (quantity != null) {
                    db.execSQL("UPDATE shopping_items SET quantity=?, updated_at=? WHERE item_id=?",
                        arrayOf(quantity, System.currentTimeMillis(), existing.id))
                }
                db.setTransactionSuccessful()
                return existing.copy(quantity = quantity ?: existing.quantity)
            }
            val id = "shop_" + random(10)
            val now = System.currentTimeMillis()
            db.insertOrThrow("shopping_items", null, ContentValues().apply {
                put("item_id", id); put("scope", scope); put("owner_user_id", ownerUserId)
                put("name", crypto.encrypt(name.toByteArray(Charsets.UTF_8)))
                put("quantity", quantity?.let { crypto.encrypt(it.toByteArray(Charsets.UTF_8)) })
                put("done", 0)
                put("created_at", now); put("updated_at", now)
            })
            db.setTransactionSuccessful()
            return ShoppingItem(id, scope, ownerUserId, name, quantity, false, now, now)
        } finally { db.endTransaction() }
    }

    private fun findShoppingItem(db: SQLiteDatabase, scope: String, owner: String?, name: String): ShoppingItem? {
        val ownerClause = if (owner == null) "owner_user_id IS NULL" else "owner_user_id=?"
        val args = if (owner == null) arrayOf(scope) else arrayOf(scope, owner)
        val c = db.rawQuery(
            "SELECT item_id,scope,owner_user_id,name,quantity,done,created_at,updated_at FROM shopping_items " +
                "WHERE scope=? AND $ownerClause AND done=0",
            args,
        )
        return try {
            while (c.moveToNext()) {
                val n = try { String(crypto.decrypt(c.getBlob(3)), Charsets.UTF_8) } catch (_: Throwable) { "" }
                if (n.equals(name, ignoreCase = true)) {
                    val q = if (c.isNull(4)) null else try { String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8) } catch (_: Throwable) { null }
                    return ShoppingItem(c.getString(0), c.getString(1),
                        if (c.isNull(2)) null else c.getString(2), n, q, c.getInt(5) != 0, c.getLong(6), c.getLong(7))
                }
            }
            null
        } finally { c.close() }
    }

    fun listShopping(scope: String, ownerUserId: String?, includeDone: Boolean = false): List<ShoppingItem> {
        val ownerClause = if (ownerUserId == null) "owner_user_id IS NULL" else "owner_user_id=?"
        val args = if (ownerUserId == null) arrayOf(scope) else arrayOf(scope, ownerUserId)
        val sql = "SELECT item_id,scope,owner_user_id,name,quantity,done,created_at,updated_at FROM shopping_items " +
            "WHERE scope=? AND $ownerClause" + (if (includeDone) "" else " AND done=0") + " ORDER BY created_at"
        val c = readableDatabase.rawQuery(sql, args)
        val out = mutableListOf<ShoppingItem>()
        while (c.moveToNext()) {
            val n = try { String(crypto.decrypt(c.getBlob(3)), Charsets.UTF_8) } catch (_: Throwable) { "" }
            val q = if (c.isNull(4)) null else try { String(crypto.decrypt(c.getBlob(4)), Charsets.UTF_8) } catch (_: Throwable) { null }
            out += ShoppingItem(c.getString(0), c.getString(1),
                if (c.isNull(2)) null else c.getString(2), n, q, c.getInt(5) != 0, c.getLong(6), c.getLong(7))
        }
        c.close(); return out
    }

    @Synchronized
    fun markShoppingItem(scope: String, ownerUserId: String?, name: String, done: Boolean): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val item = findShoppingItem(db, scope, ownerUserId, name) ?: return false
            db.execSQL("UPDATE shopping_items SET done=?, updated_at=? WHERE item_id=?",
                arrayOf(if (done) 1 else 0, System.currentTimeMillis(), item.id))
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun deleteShoppingItem(scope: String, ownerUserId: String?, name: String): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val item = findShoppingItem(db, scope, ownerUserId, name) ?: return false
            val n = db.delete("shopping_items", "item_id=?", arrayOf(item.id))
            db.setTransactionSuccessful()
            return n > 0
        } finally { db.endTransaction() }
    }

    @Synchronized
    fun clearShopping(scope: String, ownerUserId: String?): Int =
        if (ownerUserId == null) writableDatabase.delete("shopping_items", "scope=? AND owner_user_id IS NULL", arrayOf(scope))
        else writableDatabase.delete("shopping_items", "scope=? AND owner_user_id=?", arrayOf(scope, ownerUserId))

    // ---------------------------------------------------------------- tasks

    fun scheduleTask(ownerUserId: String?, type: String, payload: String, priority: Int = 5,
                     scheduledAt: Long, deadline: Long? = null, maxAttempts: Int = 3): TaskRecord {
        val id = "task_" + random(12)
        val now = System.currentTimeMillis()
        writableDatabase.insertOrThrow("tasks", null, ContentValues().apply {
            put("task_id", id); put("owner_user_id", ownerUserId); put("type", type)
            put("payload", crypto.encrypt(payload.toByteArray(Charsets.UTF_8))); put("priority", priority); put("scheduled_at", scheduledAt)
            put("deadline", deadline); put("status", "scheduled"); put("attempts", 0)
            put("max_attempts", maxAttempts); put("created_at", now); put("updated_at", now)
        })
        return TaskRecord(id, ownerUserId, type, payload, priority, scheduledAt, deadline, "scheduled", 0, maxAttempts)
    }

    fun dueTasks(now: Long, limit: Int = 20): List<TaskRecord> {
        val c = readableDatabase.rawQuery(
            "SELECT task_id,owner_user_id,type,payload,priority,scheduled_at,deadline,status,attempts,max_attempts FROM tasks WHERE status='scheduled' AND scheduled_at<=? ORDER BY priority, scheduled_at LIMIT ?",
            arrayOf(now.toString(), limit.toString()),
        )
        val out = mutableListOf<TaskRecord>()
        while (c.moveToNext()) out += TaskRecord(c.getString(0), if (c.isNull(1)) null else c.getString(1),
            c.getString(2), dec(c.getBlob(3)), c.getInt(4), c.getLong(5),
            if (c.isNull(6)) null else c.getLong(6), c.getString(7), c.getInt(8), c.getInt(9))
        c.close(); return out
    }

    fun markTaskRunning(taskId: String) {
        writableDatabase.execSQL("UPDATE tasks SET status='running', updated_at=? WHERE task_id=?",
            arrayOf(System.currentTimeMillis(), taskId))
    }

    fun markTaskDone(taskId: String) {
        writableDatabase.execSQL("UPDATE tasks SET status='done', updated_at=? WHERE task_id=?",
            arrayOf(System.currentTimeMillis(), taskId))
    }

    fun markTaskFailed(taskId: String, error: String, retry: Boolean, nextAt: Long) {
        val status = if (retry) "scheduled" else "failed"
        writableDatabase.execSQL(
            "UPDATE tasks SET status=?, attempts=attempts+1, scheduled_at=?, updated_at=?, last_error=? WHERE task_id=?",
            arrayOf(status, nextAt, System.currentTimeMillis(), error.take(500), taskId),
        )
    }

    fun cancelTask(taskId: String, ownerUserId: String?): Boolean {
        val n = writableDatabase.delete("tasks", "task_id=? AND (owner_user_id IS ? OR owner_user_id IS NULL)",
            arrayOf(taskId, ownerUserId))
        return n > 0
    }

    fun listTasks(ownerUserId: String?, type: String? = null, activeOnly: Boolean = true): List<TaskRecord> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<String>()
        if (ownerUserId != null) { where.append(" AND (owner_user_id IS ? OR owner_user_id IS NULL)"); args += ownerUserId }
        if (type != null) { where.append(" AND type=?"); args += type }
        if (activeOnly) where.append(" AND status IN ('scheduled','running')")
        val c = readableDatabase.rawQuery(
            "SELECT task_id,owner_user_id,type,payload,priority,scheduled_at,deadline,status,attempts,max_attempts FROM tasks WHERE $where ORDER BY scheduled_at",
            args.toTypedArray(),
        )
        val out = mutableListOf<TaskRecord>()
        while (c.moveToNext()) out += TaskRecord(c.getString(0), if (c.isNull(1)) null else c.getString(1),
            c.getString(2), dec(c.getBlob(3)), c.getInt(4), c.getLong(5),
            if (c.isNull(6)) null else c.getLong(6), c.getString(7), c.getInt(8), c.getInt(9))
        c.close(); return out
    }

    fun recoverStaleTasks(olderThanMs: Long = 10 * 60_000) {
        writableDatabase.execSQL(
            "UPDATE tasks SET status='scheduled', updated_at=? WHERE status='running' AND updated_at<?",
            arrayOf(System.currentTimeMillis(), System.currentTimeMillis() - olderThanMs),
        )
    }

    fun cancelAllTasks(): Int =
        writableDatabase.update("tasks", ContentValues().apply { put("status", "cancelled") },
            "status IN ('scheduled','running')", null)

    fun taskCounts(): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        val c = readableDatabase.rawQuery("SELECT status,COUNT(*) FROM tasks GROUP BY status", null)
        while (c.moveToNext()) out[c.getString(0)] = c.getInt(1)
        c.close(); return out
    }

    // --------------------------------------------------------- confirmations

    fun addConfirmation(id: String, requestId: String, userId: String, deviceId: String,
                        prompt: String, payload: String, ttlMs: Long = 120_000) {
        val now = System.currentTimeMillis()
        writableDatabase.insertOrThrow("confirmations", null, ContentValues().apply {
            put("confirmation_id", id); put("request_id", requestId); put("user_id", userId)
            put("device_id", deviceId); put("prompt", prompt)
            put("payload", crypto.encrypt(payload.toByteArray(Charsets.UTF_8)))
            put("created_at", now); put("expires_at", now + ttlMs); put("used", 0)
        })
    }

    fun getConfirmation(id: String): PendingConfirmation? {
        val c = readableDatabase.rawQuery(
            "SELECT confirmation_id,request_id,user_id,device_id,prompt,payload,expires_at,used FROM confirmations WHERE confirmation_id=?",
            arrayOf(id),
        )
        return try {
            if (!c.moveToFirst() || c.getInt(7) != 0) null
            else if (c.getLong(6) < System.currentTimeMillis()) null
            else {
                val payload = try { String(crypto.decrypt(c.getBlob(5)), Charsets.UTF_8) } catch (_: Throwable) { "" }
                PendingConfirmation(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                    c.getString(4), payload, c.getLong(6))
            }
        } finally { c.close() }
    }

    @Synchronized
    fun consumeConfirmation(id: String, userId: String): PendingConfirmation? {
        val c = writableDatabase.rawQuery(
            "SELECT confirmation_id,request_id,user_id,device_id,prompt,payload,expires_at,used FROM confirmations WHERE confirmation_id=? AND user_id=?",
            arrayOf(id, userId),
        )
        val found = try {
            if (!c.moveToFirst() || c.getInt(7) != 0 || c.getLong(6) < System.currentTimeMillis()) null
            else {
                val payload = try { String(crypto.decrypt(c.getBlob(5)), Charsets.UTF_8) } catch (_: Throwable) { "" }
                PendingConfirmation(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                    c.getString(4), payload, c.getLong(6))
            }
        } finally { c.close() }
        if (found != null) {
            val n = writableDatabase.update("confirmations", ContentValues().apply { put("used", 1) },
                "confirmation_id=? AND used=0", arrayOf(id))
            if (n == 0) return null
        }
        return found
    }

    // ---------------------------------------------------------- events/audit

    fun audit(requestId: String?, deviceId: String?, userId: String?, action: String, resource: String,
              decision: String, details: String = "") {
        writableDatabase.insert("audit_records", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("request_id", requestId); put("device_id", deviceId)
            put("user_id", userId); put("action", action); put("resource", resource)
            put("decision", decision); put("details", details.take(1000))
        })
    }

    fun listAudit(limit: Int = 100): List<Map<String, Any?>> {
        val c = readableDatabase.rawQuery(
            "SELECT ts,request_id,device_id,user_id,action,resource,decision,details FROM audit_records ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        )
        val out = mutableListOf<Map<String, Any?>>()
        while (c.moveToNext()) out += mapOf(
            "ts" to c.getLong(0), "requestId" to c.getString(1), "deviceId" to c.getString(2),
            "userId" to c.getString(3), "action" to c.getString(4), "resource" to c.getString(5),
            "decision" to c.getString(6), "details" to c.getString(7),
        )
        c.close(); return out
    }

    // ------------------------------------------------------------ integrations

    fun ensureUserIntegration(userId: String, moduleId: String, version: String, enabled: Boolean = true) {
        val now = System.currentTimeMillis()
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO user_integrations(user_id,module_id,version,enabled,status,installed_at) VALUES(?,?,?,?,?,?)",
            arrayOf(userId, moduleId, version, if (enabled) 1 else 0, if (enabled) "connected" else "disabled", now),
        )
        // Keep the installed version current without touching user settings.
        writableDatabase.execSQL(
            "UPDATE user_integrations SET version=? WHERE user_id=? AND module_id=?",
            arrayOf(version, userId, moduleId),
        )
    }

    fun getUserIntegration(userId: String, moduleId: String): UserIntegrationRow? {
        val c = readableDatabase.rawQuery(
            "SELECT user_id,module_id,version,enabled,settings_json,secrets_ref,status,last_error,last_sync,installed_at FROM user_integrations WHERE user_id=? AND module_id=?",
            arrayOf(userId, moduleId),
        )
        return try {
            if (!c.moveToFirst()) null else UserIntegrationRow(
                c.getString(0), c.getString(1), c.getString(2) ?: "",
                c.getInt(3) != 0,
                if (c.isNull(4)) null else c.getString(4),
                if (c.isNull(5)) null else c.getString(5),
                c.getString(6) ?: "connected",
                if (c.isNull(7)) null else c.getString(7),
                if (c.isNull(8)) null else c.getLong(8),
                c.getLong(9),
            )
        } finally { c.close() }
    }

    fun listUserIntegrations(userId: String): List<UserIntegrationRow> {
        val out = mutableListOf<UserIntegrationRow>()
        val c = readableDatabase.rawQuery(
            "SELECT user_id,module_id,version,enabled,settings_json,secrets_ref,status,last_error,last_sync,installed_at FROM user_integrations WHERE user_id=? ORDER BY module_id",
            arrayOf(userId),
        )
        while (c.moveToNext()) out += UserIntegrationRow(
            c.getString(0), c.getString(1), c.getString(2) ?: "",
            c.getInt(3) != 0,
            if (c.isNull(4)) null else c.getString(4),
            if (c.isNull(5)) null else c.getString(5),
            c.getString(6) ?: "connected",
            if (c.isNull(7)) null else c.getString(7),
            if (c.isNull(8)) null else c.getLong(8),
            c.getLong(9),
        )
        c.close(); return out
    }

    fun updateUserIntegration(
        userId: String,
        moduleId: String,
        enabled: Boolean? = null,
        settingsJson: String? = null,
        status: String? = null,
        lastError: String? = null,
        clearError: Boolean = false,
        lastSync: Long? = null,
    ) {
        val values = ContentValues()
        if (enabled != null) values.put("enabled", if (enabled) 1 else 0)
        if (settingsJson != null) values.put("settings_json", settingsJson)
        if (status != null) values.put("status", status)
        if (clearError) values.putNull("last_error")
        else if (lastError != null) values.put("last_error", lastError.take(500))
        if (lastSync != null) values.put("last_sync", lastSync)
        if (values.size() == 0) return
        writableDatabase.update("user_integrations", values, "user_id=? AND module_id=?", arrayOf(userId, moduleId))
    }

    fun deleteUserIntegration(userId: String, moduleId: String) {
        writableDatabase.delete("user_integrations", "user_id=? AND module_id=?", arrayOf(userId, moduleId))
    }

    fun setUserToolPermission(userId: String, toolId: String, allowed: Boolean) {        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO user_tool_permissions(user_id,tool_id,allowed,updated_at) VALUES(?,?,?,?)",
            arrayOf(userId, toolId, if (allowed) 1 else 0, System.currentTimeMillis()),
        )
    }

    /** Missing row means allowed: modules are enabled by default. */
    fun isToolAllowed(userId: String, toolId: String): Boolean {
        val c = readableDatabase.rawQuery(
            "SELECT allowed FROM user_tool_permissions WHERE user_id=? AND tool_id=?",
            arrayOf(userId, toolId),
        )
        return try { if (!c.moveToFirst()) true else c.getInt(0) != 0 } finally { c.close() }
    }

    /** Encrypted per-user secrets; never returned by list/detail APIs. */
    fun saveIntegrationSecrets(userId: String, moduleId: String, secretsJson: String) {
        writableDatabase.insertWithOnConflict("user_secrets", null, ContentValues().apply {
            put("user_id", userId)
            put("module_id", moduleId)
            put("secrets", crypto.encrypt(secretsJson.toByteArray(Charsets.UTF_8)))
            put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadIntegrationSecrets(userId: String, moduleId: String): String? {
        val c = readableDatabase.rawQuery(
            "SELECT secrets FROM user_secrets WHERE user_id=? AND module_id=?",
            arrayOf(userId, moduleId),
        )
        return try {
            if (!c.moveToFirst() || c.isNull(0)) null
            else String(crypto.decrypt(c.getBlob(0)), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        } finally {
            c.close()
        }
    }

    fun deleteIntegrationSecrets(userId: String, moduleId: String) {
        writableDatabase.delete("user_secrets", "user_id=? AND module_id=?", arrayOf(userId, moduleId))
    }

    // ------------------------------------------------------ installed modules

    fun upsertInstalledModule(row: InstalledModuleRow) {
        writableDatabase.insertWithOnConflict("installed_modules", null, ContentValues().apply {
            put("module_id", row.moduleId)
            put("version", row.version)
            put("type", row.type)
            put("manifest_json", row.manifestJson)
            put("package_path", row.packagePath)
            put("installed_at", row.installedAt)
            put("official", if (row.official) 1 else 0)
            put("signature_ok", if (row.signatureOk) 1 else 0)
            put("enabled", if (row.enabled) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listInstalledModules(): List<InstalledModuleRow> {
        val out = mutableListOf<InstalledModuleRow>()
        val c = readableDatabase.rawQuery(
            "SELECT module_id,version,type,manifest_json,package_path,installed_at,official,signature_ok,enabled FROM installed_modules ORDER BY module_id, version",
            null,
        )
        while (c.moveToNext()) out += InstalledModuleRow(
            moduleId = c.getString(0),
            version = c.getString(1) ?: "",
            type = c.getString(2) ?: "http",
            manifestJson = c.getString(3) ?: "",
            packagePath = if (c.isNull(4)) null else c.getString(4),
            installedAt = c.getLong(5),
            official = c.getInt(6) != 0,
            signatureOk = c.getInt(7) != 0,
            enabled = c.getInt(8) != 0,
        )
        c.close(); return out
    }

    fun deleteInstalledModule(moduleId: String) {
        writableDatabase.delete("installed_modules", "module_id=?", arrayOf(moduleId))
    }

    fun countUsersForModule(moduleId: String): Int {
        val c = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM user_integrations WHERE module_id=?",
            arrayOf(moduleId),
        )
        return try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
    }

    fun toolAudit(
        userId: String?,
        deviceId: String?,
        moduleId: String,
        toolId: String,
        requestId: String?,
        startedAt: Long,
        finishedAt: Long,
        ok: Boolean,
        errorCode: String?,
        argsHash: String?,
    ) {
        writableDatabase.insert("tool_audit", null, ContentValues().apply {
            put("user_id", userId); put("device_id", deviceId); put("module_id", moduleId)
            put("tool_id", toolId); put("request_id", requestId); put("started_at", startedAt)
            put("finished_at", finishedAt); put("ok", if (ok) 1 else 0)
            put("error_code", errorCode); put("args_hash", argsHash)
        })
        // Keep the audit bounded; the server storage is a phone, not a cluster.
        writableDatabase.delete("tool_audit", "started_at<?",
            arrayOf((System.currentTimeMillis() - 30L * 24 * 3600 * 1000).toString()))
    }

    fun listToolAudit(limit: Int = 50): List<Map<String, Any?>> {
        val c = readableDatabase.rawQuery(
            "SELECT user_id,device_id,module_id,tool_id,request_id,started_at,finished_at,ok,error_code FROM tool_audit ORDER BY audit_id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString()),
        )
        val out = mutableListOf<Map<String, Any?>>()
        while (c.moveToNext()) out += mapOf(
            "userId" to c.getString(0), "deviceId" to c.getString(1), "moduleId" to c.getString(2),
            "toolId" to c.getString(3), "requestId" to c.getString(4), "startedAt" to c.getLong(5),
            "finishedAt" to c.getLong(6), "ok" to (c.getInt(7) != 0),
            "errorCode" to (if (c.isNull(8)) null else c.getString(8)),
        )
        c.close(); return out
    }

    fun countToolAudit(since: Long): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM tool_audit WHERE started_at>=?", arrayOf(since.toString()))
        return try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
    }

    // ------------------------------------------------------------- client tasks

    /** Mirror of reminders/tasks that live on the client. Never authoritative. */
    fun upsertClientTasks(userId: String, deviceId: String, tasks: List<ClientTaskDto>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (task in tasks.take(200)) {
                if (task.taskId.isBlank()) continue
                db.insertWithOnConflict("client_tasks", null, ContentValues().apply {
                    put("task_id", task.taskId.take(80))
                    put("user_id", userId)
                    put("device_id", deviceId)
                    put("type", task.type.take(32))
                    put("payload_json", task.payload?.toString()?.take(8000))
                    put("trigger_at", task.triggerAt)
                    put("status", task.status.take(32))
                    put("created_at", if (task.createdAt > 0) task.createdAt else System.currentTimeMillis())
                    put("fired_at", task.firedAt)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listClientTasks(userId: String, deviceId: String): List<ClientTaskDto> {
        val out = mutableListOf<ClientTaskDto>()
        val c = readableDatabase.rawQuery(
            "SELECT task_id,type,payload_json,trigger_at,status,created_at,fired_at FROM client_tasks WHERE user_id=? AND device_id=? ORDER BY trigger_at",
            arrayOf(userId, deviceId),
        )
        while (c.moveToNext()) out += ClientTaskDto(
            taskId = c.getString(0),
            type = c.getString(1) ?: "reminder",
            payload = if (c.isNull(2)) null else runCatching { json.parseToJsonElement(c.getString(2)) }.getOrNull(),
            triggerAt = c.getLong(3),
            status = c.getString(4) ?: "pending",
            createdAt = c.getLong(5),
            firedAt = if (c.isNull(6)) null else c.getLong(6),
        )
        c.close(); return out
    }

    fun event(type: String, payload: String, persistent: Boolean, requestId: String? = null) {
        writableDatabase.insert("events", null, ContentValues().apply {
            put("event_id", "evt_" + random(12)); put("type", type); put("payload", crypto.encrypt(payload.take(2000).toByteArray(Charsets.UTF_8)))
            put("created_at", System.currentTimeMillis()); put("persistent", if (persistent) 1 else 0)
            put("request_id", requestId)
        })
        if (persistent) writableDatabase.execSQL("DELETE FROM events WHERE persistent=1 AND created_at<?",
            arrayOf(System.currentTimeMillis() - 30L * 24 * 3600 * 1000))
    }

    fun recordExecution(requestId: String, sessionId: String?, userId: String?, skillId: String,
                        status: String, startedAt: Long, error: String? = null) {
        writableDatabase.insert("execution_records", null, ContentValues().apply {
            put("execution_id", "exe_" + random(12)); put("request_id", requestId)
            put("session_id", sessionId); put("user_id", userId); put("skill_id", skillId)
            put("status", status); put("started_at", startedAt); put("finished_at", System.currentTimeMillis())
            put("error", error?.take(500)?.let { crypto.encrypt(it.toByteArray(Charsets.UTF_8)) })
        })
    }

    // ------------------------------------------------------------------ LLM

    fun saveLlmConfig(json: String) {
        writableDatabase.insertWithOnConflict("llm_config", null, ContentValues().apply {
            put("id", 1); put("config", crypto.encrypt(json.toByteArray(Charsets.UTF_8)))
            put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadLlmConfig(): String? {
        val c = readableDatabase.rawQuery("SELECT config FROM llm_config WHERE id=1", null)
        return try {
            if (!c.moveToFirst()) null else String(crypto.decrypt(c.getBlob(0)), Charsets.UTF_8)
        } catch (_: Throwable) { null } finally { c.close() }
    }

    fun saveWebConfig(json: String) {
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply {
            put("key", "web_config"); put("value", crypto.encryptString(json)); put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadWebConfig(): String? {
        val c = readableDatabase.rawQuery("SELECT value FROM settings WHERE key='web_config'", null)
        return try {
            if (!c.moveToFirst()) null else crypto.decryptString(c.getString(0))
        } catch (_: Throwable) { null } finally { c.close() }
    }

    fun recordLlm(provider: String, model: String, tokensIn: Int, tokensOut: Int, cost: Double, requestId: String,
                   userId: String? = null, category: String = "dialog") {
        writableDatabase.insert("llm_usage", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("provider", provider); put("model", model)
            put("tokens_in", tokensIn); put("tokens_out", tokensOut); put("cost", cost); put("request_id", requestId)
            put("user_id", userId); put("category", category)
        })
    }

    private fun spendSince(since: Long): Double {
        val c = readableDatabase.rawQuery("SELECT COALESCE(SUM(cost),0), COALESCE(SUM(tokens_in+tokens_out),0) FROM llm_usage WHERE ts>=?",
            arrayOf(since.toString()))
        return try { if (c.moveToFirst()) c.getDouble(0) else 0.0 } finally { c.close() }
    }

    fun llmSpendToday(): Double = spendSince(System.currentTimeMillis() - 24L * 3600 * 1000)
    fun llmSpendMonth(): Double = spendSince(System.currentTimeMillis() - 30L * 24 * 3600 * 1000)

    fun llmStats(): Map<String, Any> {
        val month = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
        val c = readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(tokens_in),0), COALESCE(SUM(tokens_out),0), COALESCE(SUM(cost),0) FROM llm_usage WHERE ts>=?",
            arrayOf(month.toString()),
        )
        return try {
            if (c.moveToFirst()) mapOf(
                "calls30d" to c.getInt(0), "tokensIn30d" to c.getLong(1),
                "tokensOut30d" to c.getLong(2), "cost30d" to c.getDouble(3),
                "spendToday" to llmSpendToday(), "spendMonth" to llmSpendMonth(),
            ) else emptyMap()
        } finally { c.close() }
    }

    // ------------------------------------------------------------- dashboard

    fun listDashboardScreens(userId: String): List<DashboardScreenRow> {
        val c = readableDatabase.rawQuery(
            "SELECT screen_id,name,position FROM dashboard_screens WHERE user_id=? ORDER BY position,screen_id",
            arrayOf(userId),
        )
        val out = mutableListOf<DashboardScreenRow>()
        while (c.moveToNext()) out += DashboardScreenRow(c.getString(0), c.getString(1), c.getInt(2))
        c.close()
        return out
    }

    fun insertDashboardScreen(userId: String, screenId: String, name: String, position: Int) {
        writableDatabase.insertOrThrow("dashboard_screens", null, ContentValues().apply {
            put("user_id", userId); put("screen_id", screenId); put("name", name)
            put("position", position); put("created_at", System.currentTimeMillis())
        })
    }

    fun renameDashboardScreen(userId: String, screenId: String, name: String) {
        writableDatabase.update("dashboard_screens", ContentValues().apply { put("name", name) },
            "user_id=? AND screen_id=?", arrayOf(userId, screenId))
    }

    fun moveDashboardScreen(userId: String, screenId: String, delta: Int): Boolean {
        val rows = listDashboardScreens(userId).toMutableList()
        val index = rows.indexOfFirst { it.screenId == screenId }
        val target = index + delta
        if (index < 0 || target !in rows.indices) return false
        val item = rows.removeAt(index)
        rows.add(target, item)
        writableDatabase.beginTransaction()
        try {
            rows.forEachIndexed { position, row ->
                writableDatabase.update("dashboard_screens", ContentValues().apply { put("position", position) },
                    "user_id=? AND screen_id=?", arrayOf(userId, row.screenId))
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return true
    }

    fun deleteDashboardScreen(userId: String, screenId: String) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("dashboard_widgets", "user_id=? AND screen_id=?", arrayOf(userId, screenId))
            writableDatabase.delete("dashboard_screens", "user_id=? AND screen_id=?", arrayOf(userId, screenId))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun listDashboardWidgets(userId: String, screenId: String): List<DashboardWidgetRow> {
        val c = readableDatabase.rawQuery(
            "SELECT instance_id,screen_id,kind,module_id,widget_id,tool_name,size,position,settings_json " +
                "FROM dashboard_widgets WHERE user_id=? AND screen_id=? ORDER BY position,instance_id",
            arrayOf(userId, screenId),
        )
        val out = mutableListOf<DashboardWidgetRow>()
        while (c.moveToNext()) out += DashboardWidgetRow(
            c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) null else c.getString(3),
            if (c.isNull(4)) null else c.getString(4), if (c.isNull(5)) null else c.getString(5),
            c.getString(6), c.getInt(7), if (c.isNull(8)) "{}" else c.getString(8),
        )
        c.close()
        return out
    }

    fun insertDashboardWidget(
        userId: String, screenId: String, kind: String, moduleId: String?, widgetId: String?,
        toolName: String?, size: String, settingsJson: String,
    ): DashboardWidgetRow {
        val position = nextDashboardPosition(userId, screenId)
        val row = DashboardWidgetRow(
            "dash_" + random(12), screenId, kind, moduleId, widgetId, toolName, size, position, settingsJson,
        )
        writableDatabase.insertOrThrow("dashboard_widgets", null, ContentValues().apply {
            put("instance_id", row.instanceId); put("user_id", userId); put("screen_id", screenId)
            put("kind", kind); put("module_id", moduleId); put("widget_id", widgetId)
            put("tool_name", toolName); put("size", size); put("position", position)
            put("settings_json", settingsJson); put("created_at", System.currentTimeMillis())
        })
        return row
    }

    fun updateDashboardWidgetSize(userId: String, instanceId: String, size: String) {
        writableDatabase.update("dashboard_widgets", ContentValues().apply { put("size", size) },
            "user_id=? AND instance_id=?", arrayOf(userId, instanceId))
    }

    fun updateDashboardWidgetSettings(userId: String, instanceId: String, settingsJson: String) {
        writableDatabase.update("dashboard_widgets", ContentValues().apply { put("settings_json", settingsJson) },
            "user_id=? AND instance_id=?", arrayOf(userId, instanceId))
    }

    fun moveDashboardWidget(userId: String, screenId: String, instanceId: String, delta: Int): Boolean {
        val rows = listDashboardWidgets(userId, screenId).toMutableList()
        val index = rows.indexOfFirst { it.instanceId == instanceId }
        val target = index + delta
        if (index < 0 || target !in rows.indices) return false
        val item = rows.removeAt(index)
        rows.add(target, item)
        writableDatabase.beginTransaction()
        try {
            rows.forEachIndexed { position, row ->
                writableDatabase.update("dashboard_widgets", ContentValues().apply { put("position", position) },
                    "user_id=? AND instance_id=?", arrayOf(userId, row.instanceId))
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return true
    }

    fun deleteDashboardWidget(userId: String, instanceId: String) {
        writableDatabase.delete("dashboard_widgets", "user_id=? AND instance_id=?", arrayOf(userId, instanceId))
    }

    private fun nextDashboardPosition(userId: String, screenId: String): Int {
        val c = readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(position),-1)+1 FROM dashboard_widgets WHERE user_id=? AND screen_id=?",
            arrayOf(userId, screenId),
        )
        return try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
    }

    // ---------------------------------------------------------- nonces/settings

    fun acceptNonce(deviceId: String, nonce: String, timestampMs: Long, maxAgeMs: Long = 120_000): Boolean {
        val now = System.currentTimeMillis()
        if (kotlin.math.abs(now - timestampMs) > maxAgeMs) return false
        return try {
            writableDatabase.insertOrThrow("nonces", null, ContentValues().apply {
                put("device_id", deviceId); put("nonce", nonce); put("created_at", now)
            })
            writableDatabase.delete("nonces", "created_at<?", arrayOf((now - 10 * 60_000).toString()))
            true
        } catch (_: Throwable) { false }
    }

    fun setSetting(key: String, value: String) {
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply {
            put("key", key); put("value", value); put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSetting(key: String): String? {
        val c = readableDatabase.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf(key))
        return try { if (c.moveToFirst()) c.getString(0) else null } finally { c.close() }
    }

    fun cleanupReplayIds(olderThanMs: Long = 10 * 60_000) {
        writableDatabase.delete("settings", "key LIKE 'rid:%' AND updated_at<?",
            arrayOf((System.currentTimeMillis() - olderThanMs).toString()))
    }

    // --------------------------------------------------------------- backup

    fun backupBytes(): ByteArray {
        val dbFile = appContext.getDatabasePath(DB_NAME)
        val tmp = File(appContext.cacheDir, "backup-${System.currentTimeMillis()}.db")
        try {
            try {
                writableDatabase.execSQL("VACUUM INTO '${tmp.absolutePath.replace("'", "''")}'")
            } catch (_: Throwable) {
                writableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
                dbFile.copyTo(tmp, overwrite = true)
            }
            return tmp.readBytes()
        } finally { tmp.delete() }
    }

    /** Restore user data only, preserving live authentication and device state. */
    fun restoreFromBackup(bytes: ByteArray): Map<String, Int> {
        val tmp = File(appContext.cacheDir, "restore-${System.currentTimeMillis()}.db")
        tmp.writeBytes(bytes)
        val db = writableDatabase
        db.execSQL("ATTACH DATABASE ? AS backup", arrayOf(tmp.absolutePath))
        try {
            val check = db.rawQuery("PRAGMA backup.integrity_check", null)
            val ok = try { check.moveToFirst() && check.getString(0).equals("ok", true) } finally { check.close() }
            require(ok) { "backup integrity_check failed" }
            db.beginTransaction()
            try {
                val counts = linkedMapOf<String, Int>()
                for (table in listOf("memory_records", "memory_spaces", "shopping_items", "conversations", "messages", "tasks")) {
                    db.execSQL("DELETE FROM $table")
                    db.execSQL("INSERT INTO $table SELECT * FROM backup.$table")
                    val c = db.rawQuery("SELECT COUNT(*) FROM $table", null)
                    counts[table] = try { if (c.moveToFirst()) c.getInt(0) else 0 } finally { c.close() }
                }
                db.setTransactionSuccessful()
                return counts
            } finally { db.endTransaction() }
        } finally {
            try { db.execSQL("DETACH DATABASE backup") } catch (_: Throwable) {}
            tmp.delete()
        }
    }

    fun schemaVersion(): Int {
        val c = readableDatabase.rawQuery("PRAGMA user_version", null)
        return try { if (c.moveToFirst()) c.getInt(0) else -1 } finally { c.close() }
    }

    fun integrityCheck(): String {
        val c = readableDatabase.rawQuery("PRAGMA integrity_check", null)
        return try { if (c.moveToFirst()) c.getString(0) else "unknown" } finally { c.close() }
    }

    fun closeStore() = close()

    // -------------------------------------------------------------- internals

    private fun dec(b: ByteArray?): String =
        if (b == null) "" else try { String(crypto.decrypt(b), Charsets.UTF_8) } catch (_: Throwable) { "" }

    private fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun tokenHash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    fun random(bytes: Int): String {
        val b = ByteArray(bytes); rng.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun floatsToBytes(v: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) bb.putFloat(x)
        return bb.array()
    }

    private fun bytesToFloats(b: ByteArray): FloatArray {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.float }
    }
}

data class DashboardScreenRow(
    val screenId: String,
    val name: String,
    val position: Int,
)

data class DashboardWidgetRow(
    val instanceId: String,
    val screenId: String,
    val kind: String,
    val moduleId: String?,
    val widgetId: String?,
    val toolName: String?,
    val size: String,
    val position: Int,
    val settingsJson: String,
)
