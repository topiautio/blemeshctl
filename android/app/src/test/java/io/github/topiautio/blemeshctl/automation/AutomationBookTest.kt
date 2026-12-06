package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.timer.LightAction
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationBookTests {
    private val storage = InMemoryAutomationStorage()
    private var now = at(2026, 12, 6, 6, 0)
    private var zone: ZoneId = HELSINKI
    private var ids = 0
    private val book = book()

    private fun book() = AutomationBook(storage, clock = { now }, zone = { zone }, newId = { "id${++ids}" })

    @Test
    fun savingGivesAnIdAndTheNextOccurrenceAndIsStored() {
        val saved = book.save(automation())
        assertEquals("id1", saved.id)
        assertEquals(at(2026, 12, 6, 7, 0), saved.nextMillis)
        assertEquals(listOf(saved), AutomationCodec.decode(storage.text))
        assertEquals(listOf(saved), book().list())
    }

    @Test
    fun theListIsInTimeOrderAndTheAlarmIsTheEarliest() {
        val late = book.save(automation(hour = 21))
        val early = book.save(automation(hour = 6, minute = 30))
        val sunrise = book.save(automation(hour = 7, action = LightAction.Sunrise(3600)))
        assertEquals(listOf(early.id, sunrise.id, late.id), book.list().map { it.id })
        // The sunrise ramps up for an hour before 07:00, so its alarm comes first.
        assertEquals(at(2026, 12, 6, 7, 0), sunrise.nextMillis)
        assertEquals(at(2026, 12, 6, 6, 0), book.nextAlarmMillis())
    }

    @Test
    fun aSwitchedOffAutomationHasNoAlarm() {
        val saved = book.save(automation().copy(enabled = false))
        assertNull(saved.nextMillis)
        assertNull(book.nextAlarmMillis())
        val enabled = book.setEnabled(saved.id, true)!!
        assertEquals(at(2026, 12, 6, 7, 0), enabled.nextMillis)
        assertEquals(enabled.nextMillis, book.nextAlarmMillis())
        assertNull(book.setEnabled("missing", true))
    }

    @Test
    fun aDueOccurrenceIsTakenOnceAndTheAutomationMovesOn() {
        val saved = book.save(automation())
        now = at(2026, 12, 6, 6, 59, 59)
        // Within the tolerance an alarm a moment early still counts.
        val due = book.takeDue().single()
        assertEquals(DueAutomation(saved, at(2026, 12, 6, 7, 0), missed = false), due)
        val moved = book.get(saved.id)!!
        assertEquals(at(2026, 12, 7, 7, 0), moved.nextMillis)
        assertEquals(at(2026, 12, 6, 7, 0), moved.lastMillis)
        assertTrue(book.takeDue().isEmpty())
        assertEquals(moved, book().get(saved.id))
    }

    @Test
    fun nothingIsDueBeforeItsAlarm() {
        book.save(automation())
        now = at(2026, 12, 6, 6, 59, 57)
        assertTrue(book.takeDue().isEmpty())
    }

    @Test
    fun aOnceAutomationSwitchesItselfOffAfterItsOccurrence() {
        val saved = book.save(automation(days = emptySet()))
        now = at(2026, 12, 6, 7, 0, 1)
        assertEquals(1, book.takeDue().size)
        val after = book.get(saved.id)!!
        assertFalse(after.enabled)
        assertNull(after.nextMillis)
        assertNull(book.nextAlarmMillis())
        // Switched on again, it waits for the next 07:00.
        assertEquals(at(2026, 12, 7, 7, 0), book.setEnabled(saved.id, true)!!.nextMillis)
    }

    @Test
    fun anAlarmOverAnHourLateIsReportedMissedAndStillMovesOn() {
        val saved = book.save(automation())
        now = at(2026, 12, 6, 8, 0, 1)
        val due = book.takeDue().single()
        assertTrue(due.missed)
        assertEquals(at(2026, 12, 7, 7, 0), book.get(saved.id)!!.nextMillis)
    }

    @Test
    fun anEditDoesNotRunTheOccurrenceThatAlreadyRan() {
        val saved = book.save(automation())
        now = at(2026, 12, 6, 7, 0)
        book.takeDue()
        now = at(2026, 12, 6, 7, 10)
        // A later time today still runs today; an earlier one waits for tomorrow.
        assertEquals(at(2026, 12, 6, 7, 30), book.save(saved.copy(minute = 30)).nextMillis)
        assertEquals(at(2026, 12, 7, 6, 50), book.save(saved.copy(hour = 6, minute = 50)).nextMillis)
        assertEquals(1, book.list().size)
    }

    @Test
    fun aSunriseSavedDuringItsRampIsNotStartedAgain() {
        val sunrise = book.save(automation(action = LightAction.Sunrise(1800)))
        now = at(2026, 12, 6, 6, 30)
        assertEquals(1, book.takeDue().size)
        now = at(2026, 12, 6, 6, 45)
        assertEquals(at(2026, 12, 7, 7, 0), book.save(sunrise.copy(action = LightAction.Sunrise(2400))).nextMillis)
    }

    @Test
    fun refreshKeepsARecentlyDueOccurrenceAndSkipsAnOldOne() {
        val daily = book.save(automation())
        val once = book.save(automation(hour = 7, minute = 5, days = emptySet()))
        now = at(2026, 12, 6, 7, 30)
        book.refresh()
        // Still due: the alarm, armed again, goes off at once.
        assertEquals(at(2026, 12, 6, 7, 0), book.get(daily.id)!!.nextMillis)
        assertTrue(book.nextAlarmMillis()!! <= now)

        now = at(2026, 12, 6, 8, 30)
        book.refresh()
        assertEquals(at(2026, 12, 7, 7, 0), book.get(daily.id)!!.nextMillis)
        assertEquals(at(2026, 12, 6, 7, 0), book.get(daily.id)!!.lastMillis)
        assertFalse(book.get(once.id)!!.enabled)
        assertTrue(book.takeDue().isEmpty())
    }

    @Test
    fun refreshFollowsANewTimeZone() {
        val saved = book.save(automation())
        zone = ZoneId.of("Europe/London")
        book.refresh()
        val london = java.time.LocalDateTime.of(2026, 12, 6, 7, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(london, book.get(saved.id)!!.nextMillis)
    }

    @Test
    fun deletingRemovesItForGood() {
        val saved = book.save(automation())
        assertTrue(book.delete(saved.id))
        assertFalse(book.delete(saved.id))
        assertTrue(book().list().isEmpty())
        assertNull(book.nextAlarmMillis())
    }

    @Test
    fun idsStayUnique() {
        ids = 0
        val first = book.save(automation())
        ids = 0
        val second = book.save(automation(hour = 8))
        assertEquals("id1", first.id)
        assertEquals("id2", second.id)
        // An unknown id is added under that id.
        assertEquals("kept", book.save(automation(id = "kept")).id)
    }
}
