package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.timer.LightAction
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal val HELSINKI: ZoneId = ZoneId.of("Europe/Helsinki")

/** Epoch milliseconds of a Helsinki wall-clock time; an ambiguous time takes its first occurrence. */
internal fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
    LocalDateTime.of(year, month, day, hour, minute, second).atZone(HELSINKI).toInstant().toEpochMilli()

internal fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
    LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

internal fun automation(
    hour: Int = 7,
    minute: Int = 0,
    days: Set<DayOfWeek> = Weekdays.EVERY_DAY,
    action: LightAction = LightAction.Colour(0xFF8800, 80),
    id: String = "",
    target: ControlTarget = ControlTarget.Light("AA:BB:CC:DD:EE:FF"),
) = Automation(id = id, target = target, hour = hour, minute = minute, days = days, action = action)

class AutomationScheduleTests {
    private fun next(automation: Automation, after: Long) = AutomationSchedule.next(automation, after, HELSINKI)

    @Test
    fun aDailyAutomationRunsTodayWhileItsTimeIsAheadAndThenTomorrow() {
        val daily = automation()
        assertEquals(at(2026, 12, 6, 7, 0), next(daily, at(2026, 12, 6, 6, 59)))
        // Strictly after: the occurrence at the very moment has already happened.
        assertEquals(at(2026, 12, 7, 7, 0), next(daily, at(2026, 12, 6, 7, 0)))
        assertEquals(at(2026, 12, 7, 7, 0), next(daily, at(2026, 12, 6, 23, 59)))
    }

    @Test
    fun onlyTheChosenDaysCount() {
        val workdays = automation(days = Weekdays.WORKDAYS)
        // Friday evening: the next workday is Monday.
        assertEquals(at(2026, 12, 7, 7, 0), next(workdays, at(2026, 12, 4, 20, 0)))
        val weekend = automation(days = Weekdays.WEEKEND)
        assertEquals(at(2026, 12, 5, 7, 0), next(weekend, at(2026, 12, 4, 20, 0)))
        val sunday = automation(days = setOf(DayOfWeek.SUNDAY))
        assertEquals(at(2026, 12, 13, 7, 0), next(sunday, at(2026, 12, 6, 7, 0)))
    }

    @Test
    fun aOnceAutomationTakesTheNextTimeOnAnyDay() {
        val once = automation(hour = 6, days = emptySet())
        assertFalse(once.repeats)
        assertEquals(at(2026, 12, 7, 6, 0), next(once, at(2026, 12, 6, 6, 30)))
    }

    @Test
    fun aTimeSkippedBySummerTimeMovesForwardByTheGap() {
        // Helsinki goes from 03:00 to 04:00 on 29 March 2026; 03:30 does not exist.
        val night = automation(hour = 3, minute = 30)
        assertEquals(utc(2026, 3, 29, 1, 30), next(night, at(2026, 3, 29, 0, 0)))
        assertEquals(at(2026, 3, 29, 4, 30), next(night, at(2026, 3, 29, 0, 0)))
    }

    @Test
    fun aTimeRepeatedWhenTheClocksGoBackRunsOnce() {
        // Helsinki goes from 04:00 back to 03:00 on 25 October 2026; 03:30 happens twice.
        val night = automation(hour = 3, minute = 30)
        val first = next(night, at(2026, 10, 25, 0, 0))
        assertEquals(utc(2026, 10, 25, 0, 30), first)
        // From the first occurrence, and from within the repeated hour, the next one is a day later.
        assertEquals(utc(2026, 10, 26, 1, 30), next(night, first))
        assertEquals(utc(2026, 10, 26, 1, 30), next(night, utc(2026, 10, 25, 1, 15)))
    }

    @Test
    fun aSunriseEndsAtItsTimeAndNeedsAMinuteOfRamp() {
        val sunrise = automation(action = LightAction.Sunrise(1800))
        assertEquals(30 * 60_000L, AutomationSchedule.leadMillis(sunrise.action))
        assertEquals(at(2026, 12, 6, 7, 0), next(sunrise, at(2026, 12, 6, 6, 58, 59)))
        assertEquals(at(2026, 12, 7, 7, 0), next(sunrise, at(2026, 12, 6, 6, 59, 1)))
        assertEquals(at(2026, 12, 6, 6, 30), AutomationSchedule.alarmMillis(sunrise, at(2026, 12, 6, 7, 0)))
        assertEquals(0L, AutomationSchedule.leadMillis(LightAction.On))
    }

    @Test
    fun aSunriseCanStartTheEveningBeforeItsDay() {
        val early = automation(hour = 0, minute = 30, days = setOf(DayOfWeek.MONDAY), action = LightAction.Sunrise(7200))
        val wake = next(early, at(2026, 12, 6, 21, 0))
        assertEquals(at(2026, 12, 7, 0, 30), wake)
        assertEquals(at(2026, 12, 6, 22, 30), AutomationSchedule.alarmMillis(early, wake))
    }

    @Test
    fun anOccurrenceIsMissedAfterAnHourOrWhenTheRampNoLongerFits() {
        val colour = automation()
        val seven = at(2026, 12, 6, 7, 0)
        assertFalse(AutomationSchedule.missed(colour, seven, at(2026, 12, 6, 7, 59)))
        assertFalse(AutomationSchedule.missed(colour, seven, seven + 60 * 60_000L))
        assertTrue(AutomationSchedule.missed(colour, seven, seven + 60 * 60_000L + 1))
        val sunrise = automation(action = LightAction.Sunrise(1800))
        assertFalse(AutomationSchedule.missed(sunrise, seven, at(2026, 12, 6, 6, 59)))
        assertTrue(AutomationSchedule.missed(sunrise, seven, at(2026, 12, 6, 6, 59, 1)))
    }
}
