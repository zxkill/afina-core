package dev.afina.core.personality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalityEditorTest {
    private class FakeStore(
        var stored: PersonalityProfile = PersonalityConfig.defaults(),
        var failSave: Boolean = false,
        var failReset: Boolean = false,
        var throwOnSave: Boolean = false,
    ) : PersonalityProfileStore {
        var saves = 0
        var resets = 0

        override fun loadPersonalityProfile(): PersonalityProfile = stored
        override fun savePersonalityProfile(profile: PersonalityProfile): PersonalityProfile? {
            saves++
            if (throwOnSave) throw IllegalStateException("disk full")
            if (failSave) return null
            stored = PersonalityConfig.normalize(profile)
            return stored
        }

        override fun resetPersonalityProfile(): PersonalityProfile? {
            resets++
            if (failReset) return null
            stored = PersonalityConfig.defaults()
            return stored
        }
    }

    private val custom = PersonalityProfile(
        address = PersonalityAddress.FORMAL,
        tone = PersonalityTone.RESERVED,
        disagreement = PersonalityDisagreement.GENTLE,
        humor = PersonalityHumor.NONE,
        initiative = PersonalityInitiative.HIGH,
    )

    @Test fun failedSaveKeepsSavedProfileAndDraftAndAllowsRetry() {
        val store = FakeStore(failSave = true)
        val initial = PersonalityEditorState(store.stored, store.stored).withDraft(custom)
        assertTrue(initial.dirty)
        val failed = initial.save(store)
        assertEquals(PersonalityAction.SAVE_FAILED, failed.action)
        assertEquals(PersonalityConfig.defaults(), failed.saved)
        assertEquals(custom, failed.draft)
        assertTrue(failed.dirty)
        assertFalse(store.stored == custom)

        store.failSave = false
        val retried = failed.save(store)
        assertEquals(PersonalityAction.SAVED, retried.action)
        assertEquals(custom, retried.saved)
        assertEquals(custom, retried.draft)
        assertFalse(retried.dirty)
        assertEquals(custom, store.stored)
    }

    @Test fun thrownSaveFailureIsReportedWithoutLosingDraft() {
        val store = FakeStore(throwOnSave = true)
        val state = PersonalityEditorState(store.stored, store.stored).withDraft(custom)
        val failed = state.save(store)
        assertEquals(PersonalityAction.SAVE_FAILED, failed.action)
        assertEquals(PersonalityConfig.defaults(), failed.saved)
        assertEquals(custom, failed.draft)
        assertTrue(failed.dirty)
    }

    @Test fun failedResetKeepsBothProfilesAndAllowsRetry() {
        val store = FakeStore(stored = custom, failReset = true)
        val state = PersonalityEditorState(custom, custom)
        val failed = state.reset(store)
        assertEquals(PersonalityAction.RESET_FAILED, failed.action)
        assertEquals(custom, failed.saved)
        assertEquals(custom, failed.draft)
        assertFalse(failed.dirty)
        assertEquals(custom, store.stored)

        store.failReset = false
        val retried = failed.reset(store)
        assertEquals(PersonalityAction.RESET, retried.action)
        assertEquals(PersonalityConfig.defaults(), retried.saved)
        assertEquals(PersonalityConfig.defaults(), retried.draft)
        assertEquals(PersonalityConfig.defaults(), store.stored)
    }

    @Test fun failedResetWithUnsavedDraftKeepsDraftForRetry() {
        val store = FakeStore(stored = PersonalityConfig.defaults(), failReset = true)
        val state = PersonalityEditorState(store.stored, store.stored).withDraft(custom)
        val failed = state.reset(store)
        assertEquals(PersonalityAction.RESET_FAILED, failed.action)
        assertEquals(PersonalityConfig.defaults(), failed.saved)
        assertEquals(custom, failed.draft)
        assertTrue(failed.dirty)
        assertNull(store.stored.takeIf { it == custom })
    }

    @Test fun changingDraftClearsPreviousFailureMessage() {
        val store = FakeStore(failSave = true)
        val state = PersonalityEditorState(store.stored, store.stored).withDraft(custom)
        val failed = state.save(store)
        assertEquals(PersonalityAction.SAVE_FAILED, failed.action)
        val edited = failed.withDraft(custom.copy(humor = PersonalityHumor.LIGHT))
        assertNull(edited.action)
        assertEquals(custom.copy(humor = PersonalityHumor.LIGHT), edited.draft)
    }

    @Test fun storageUpdateFailureFallsBackToInsertAndReportsFailure() {
        var insertCalls = 0
        var deleted = false
        val updated = savePersonalityRecord(
            custom,
            update = { throw IllegalStateException("update failed") },
            insert = { insertCalls++; 1L },
        )
        assertEquals(custom, updated)
        assertEquals(1, insertCalls)

        val rejected = savePersonalityRecord(custom, update = { 0 }, insert = { insertCalls++; -1L })
        assertNull(rejected)
        assertEquals(2, insertCalls)

        val thrown = savePersonalityRecord(
            custom,
            update = { 0 },
            insert = { throw IllegalStateException("insert failed") },
        )
        assertNull(thrown)

        val rowUpdated = savePersonalityRecord(
            custom,
            update = { 1 },
            insert = { deleted = true; 1L },
        )
        assertEquals(custom, rowUpdated)
        assertFalse(deleted)
    }
}
