package dev.afina.core.integrations

/**
 * Additive SDK v1 port for an owner-scoped, read-only projection owned by
 * another module. Timestamps are epoch milliseconds. A provider must never
 * mutate source state (mark mail read, consume an unread checkpoint, etc.).
 */
data class FeedEntry(
    val ref: String,
    val text: String,
    val at: Long,
    val topic: String = "",
    val important: Boolean = true,
    val personal: Boolean = true,
)

/**
 * Implemented by a module that owns a read-only source. [readTool] must be one
 * of the provider's declared tools and must be allowed for the user; the core
 * checks it before calling [fetch]. Return an empty list for a missing item and
 * `null` when the source is unavailable or access was revoked.
 */
interface FeedProvider {
    val feedId: String
    val readTool: String

    fun fetch(user: String, since: Long, ref: String?): List<FeedEntry>?
}

/** Consumer-facing view. [source] must be declared as `feed.<source>` in the consumer manifest. */
fun interface ModuleFeeds {
    fun read(user: String, source: String, since: Long, ref: String?): List<FeedEntry>?
}

/**
 * Routes a module's read-only feed request through the runtime permission
 * checks. The consumer manifest owns the `feed.<source>` permission, while the
 * owner module owns data and the read tool. No module ever gets another
 * module's storage or `CoreStore`.
 */
internal class RuntimeFeeds(
    private val modules: () -> List<RegisteredModule>,
    private val module: (String) -> RegisteredModule?,
    private val enabled: (userId: String, moduleId: String) -> Boolean,
    private val allowed: (userId: String, toolId: String) -> Boolean,
    private val locked: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(runtime: ToolRuntime, locked: () -> Boolean) : this(
        modules = runtime::modules,
        module = runtime::module,
        enabled = runtime::isModuleEnabled,
        allowed = runtime::isToolAllowed,
        locked = locked,
    )

    fun forModule(consumer: ModuleManifest) = ModuleFeeds { user, source, since, ref ->
        if (locked() || user.isBlank() || !FEED_SOURCE.matches(source) || since < 0 || ref != null && !FEED_REF.matches(ref)) {
            return@ModuleFeeds null
        }
        val permission = "feed.$source"
        if (permission !in consumer.permissions || !enabled(user, consumer.id)) return@ModuleFeeds null
        val owners = modules().filter { (it.builtin as? FeedProvider)?.feedId == source }
        val owner = owners.singleOrNull() ?: return@ModuleFeeds null
        val provider = owner.builtin as? FeedProvider ?: return@ModuleFeeds null
        if (provider.readTool.isBlank() || owner.manifest.tools.none { it.name == provider.readTool }) return@ModuleFeeds null
        fun permitted() = !locked() && module(owner.manifest.id) === owner && enabled(user, owner.manifest.id) &&
            enabled(user, consumer.id) && allowed(user, "${owner.manifest.id}:${provider.readTool}")
        if (!permitted()) return@ModuleFeeds null
        val entries = runCatching { provider.fetch(user, since, ref) }.getOrNull() ?: return@ModuleFeeds null
        if (!permitted()) return@ModuleFeeds null
        val limit = now() + CLOCK_SKEW_MS
        val valid = entries.size <= MAX_ENTRIES && entries.all {
            FEED_REF.matches(it.ref) && it.text.isNotBlank() && it.text.length <= MAX_TEXT &&
                it.at in 0..limit && (it.topic.isBlank() || FEED_REF.matches(it.topic)) && (ref == null || it.ref == ref)
        }
        if (!valid || ref != null && entries.size > 1 || entries.map { it.ref }.distinct().size != entries.size) {
            null
        } else {
            entries
        }
    }

    private companion object {
        const val MAX_ENTRIES = 100
        const val MAX_TEXT = 400
        const val CLOCK_SKEW_MS = 5_000L
        val FEED_SOURCE = Regex("^[a-z][a-z0-9_.-]{0,39}$")
        val FEED_REF = Regex("^[A-Za-z0-9_.-]{1,80}$")
    }
}
