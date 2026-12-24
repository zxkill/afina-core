package dev.afina.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationModelTest {
    @Test
    fun parseNavigationMapsSectionsPagesDraftAndForceLogin() {
        assertEquals(3, sectionTab("journal"))
        assertEquals(1, sectionTab("devices"))
        assertEquals(2, sectionTab("capabilities"))
        assertEquals(4, sectionTab("presence"))
        assertEquals(0, sectionTab("unknown"))
        assertEquals(0, sectionTab(null))

        val chat = parseProductNavigation(
            section = null,
            page = " chat ",
            draft = "  prepared text  ",
            forceLogin = true,
            revision = 4,
        )
        assertEquals(0, chat.destination.tab)
        assertEquals("chat", chat.destination.page)
        assertEquals("prepared text", chat.destination.chatDraft)
        assertTrue(chat.forceLogin)
        assertEquals(4, chat.revision)

        val quick = parseProductNavigation(
            section = "presence",
            page = QUICK_CAPABILITIES_PAGE,
            draft = "ignored outside chat",
        )
        assertEquals(4, quick.destination.tab)
        assertEquals(QUICK_CAPABILITIES_PAGE, quick.destination.page)
        assertNull(quick.destination.chatDraft)
        assertFalse(quick.forceLogin)
        assertEquals(0, quick.revision)

        val blankDraft = parseProductNavigation(
            section = "journal",
            page = "chat",
            draft = "   ",
        )
        assertEquals(3, blankDraft.destination.tab)
        assertNull(blankDraft.destination.chatDraft)
    }

    @Test
    fun warmNavigationPushesPreviousDestinationAndBackRestoresIt() {
        val initial = ProductDestination(tab = 2, page = null)
        var history = ProductNavHistory(initial)
        assertNull(history.back())

        val next = ProductDestination(tab = 0, page = QUICK_CAPABILITIES_PAGE)
        history = history.open(next)
        assertEquals(next, history.current)
        assertEquals(listOf(initial), history.backStack)

        // Repeating the same destination does not grow the back stack.
        val repeated = history.open(next)
        assertEquals(history, repeated)

        val chat = ProductDestination(tab = 0, page = "chat", chatDraft = "draft")
        history = history.open(chat)
        assertEquals(listOf(initial, next), history.backStack)

        history = history.back()!!
        assertEquals(next, history.current)
        assertEquals(listOf(initial), history.backStack)
        history = history.back()!!
        assertEquals(initial, history.current)
        assertTrue(history.backStack.isEmpty())
        assertNull(history.back())
    }
}
