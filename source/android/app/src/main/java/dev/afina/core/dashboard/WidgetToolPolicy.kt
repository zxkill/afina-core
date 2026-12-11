package dev.afina.core.dashboard

/**
 * Tool widgets refresh without a person in the loop, so only names that read
 * like queries are eligible. Older module manifests do not always flag writes;
 * a periodic card must never mutate state without the user asking.
 */
internal object WidgetToolPolicy {

    private val MUTATING_WORDS = setOf(
        "write", "save", "create", "add", "update", "upsert", "set", "edit",
        "delete", "remove", "forget", "optout", "clear", "reset",
        "send", "post", "put", "patch", "reply", "forward", "draft",
        "disable", "enable", "start", "stop", "run", "execute", "cancel", "control",
        "move", "rename", "mark", "trash", "untrash", "restore", "dismiss",
        "install", "uninstall", "trigger", "toggle", "apply", "commit",
        "push", "sync", "upload", "invoke", "schedule", "approve", "reject",
        "accept", "decline", "confirm", "grant", "revoke", "import", "export",
    )

    fun isReadOnlyTool(name: String): Boolean {
        val action = name.substringAfterLast('.').lowercase()
        return action.split(Regex("[^a-z0-9]+")).none { it in MUTATING_WORDS }
    }
}
