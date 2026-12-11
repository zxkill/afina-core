package dev.afina.core.dashboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetToolPolicyTest {

    @Test
    fun readOnlyToolsAreAccepted() {
        assertTrue(WidgetToolPolicy.isReadOnlyTool("weather_now"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("weather.now"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("email.summary"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("email.list"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("memory_profile"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("memory_project"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("memory_why"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("time.current"))
        assertTrue(WidgetToolPolicy.isReadOnlyTool("get_settings"))
    }

    @Test
    fun mutatingToolsAreRejected() {
        assertFalse(WidgetToolPolicy.isReadOnlyTool("memory_write"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("memory_optout"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("memory_forget"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("email.untrash"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("email.delete"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("mail_send"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("reminder.create"))
        assertFalse(WidgetToolPolicy.isReadOnlyTool("device.control"))
    }
}
