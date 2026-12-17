package dev.afina.core.personality

/** Storage operations used by the personality editor and implemented by CoreStore. */
interface PersonalityProfileStore {
    fun loadPersonalityProfile(): PersonalityProfile

    /** Returns the saved profile, or null when the write failed. */
    fun savePersonalityProfile(profile: PersonalityProfile): PersonalityProfile?

    /** Returns the restored starter profile, or null when the write failed. */
    fun resetPersonalityProfile(): PersonalityProfile?
}

enum class PersonalityAction {
    SAVED,
    RESET,
    SAVE_FAILED,
    RESET_FAILED,
}

/**
 * Small UI state machine for the character screen. On a failed save or reset
 * the persisted snapshot and the user's draft stay untouched, so the action can
 * be retried without losing edits or pretending success.
 */
data class PersonalityEditorState(
    val saved: PersonalityProfile,
    val draft: PersonalityProfile,
    val action: PersonalityAction? = null,
) {
    val dirty: Boolean get() = draft != saved

    fun withDraft(profile: PersonalityProfile): PersonalityEditorState =
        copy(draft = profile, action = null)

    fun save(store: PersonalityProfileStore): PersonalityEditorState {
        val persisted = try {
            store.savePersonalityProfile(draft)
        } catch (_: Throwable) {
            null
        }
        return if (persisted == null) {
            copy(action = PersonalityAction.SAVE_FAILED)
        } else {
            copy(saved = persisted, draft = persisted, action = PersonalityAction.SAVED)
        }
    }

    fun reset(store: PersonalityProfileStore): PersonalityEditorState {
        val restored = try {
            store.resetPersonalityProfile()
        } catch (_: Throwable) {
            null
        }
        return if (restored == null) {
            copy(action = PersonalityAction.RESET_FAILED)
        } else {
            copy(saved = restored, draft = restored, action = PersonalityAction.RESET)
        }
    }
}

/**
 * Shared failure-safe row persistence: try UPDATE first, fall back to INSERT
 * only when no row was changed, and report null instead of pretending success.
 */
internal fun savePersonalityRecord(
    normalized: PersonalityProfile,
    update: () -> Int,
    insert: () -> Long,
): PersonalityProfile? {
    val updated = try {
        update()
    } catch (_: Throwable) {
        0
    }
    if (updated > 0) return normalized
    return try {
        if (insert() != -1L) normalized else null
    } catch (_: Throwable) {
        null
    }
}
