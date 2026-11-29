package com.suibian.app

import com.suibian.app.background.DepartureRing
import com.suibian.app.background.canSnoozeDeparture
import com.suibian.app.background.departureDispatchMode
import com.suibian.app.background.snoozedDepartureAt
import com.suibian.app.data.api.AccountSession
import com.suibian.app.deployment.DepartureReminderMode
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepartureRingingTest {
    private val session = AccountSession("fixture", "demo", 10_000, "a", "https://api.example.test/".toHttpUrl())
    private val ring = DepartureRing("plan", 3, 1000, session)

    @Test
    fun `snooze keeps its own active version and never replaces a scheduled alarm`() {
        assertTrue(canSnoozeDeparture(ring, 3, pending = false))
        assertFalse(canSnoozeDeparture(ring, 4, pending = false))
        assertFalse(canSnoozeDeparture(ring, null, pending = false))
        assertFalse(canSnoozeDeparture(ring, 3, pending = true))
    }

    @Test
    fun `snooze starts five minutes from the tap and a new dispatch has a new identity`() {
        assertEquals(305_000L, snoozedDepartureAt(5_000))
        assertFalse(ring == ring.copy(triggerAt = snoozedDepartureAt(5_000)))
    }

    @Test
    fun `delivery rings only with a matching schedule flag and confirmed preference`() {
        val optedIn = """{"reminderMode":"FULL_SCREEN"}"""
        assertEquals(DepartureReminderMode.FULL_SCREEN, departureDispatchMode(optedIn, "confirmed", true))
        assertEquals(DepartureReminderMode.NOTIFICATION, departureDispatchMode(optedIn, "done", false))
        assertEquals(DepartureReminderMode.NOTIFICATION, departureDispatchMode(optedIn, "pending", true))
        assertEquals(DepartureReminderMode.NOTIFICATION, departureDispatchMode("{}", "done", true))
        assertEquals(DepartureReminderMode.NONE, departureDispatchMode(optedIn, "undone", true))
        assertEquals(DepartureReminderMode.NONE, departureDispatchMode("""{"reminderMode":"NONE"}""", "pending", true))
    }
}
