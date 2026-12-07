package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import io.github.topiautio.blemeshctl.timer.LightAction
import io.github.topiautio.blemeshctl.timer.LightPrograms
import io.github.topiautio.blemeshctl.timer.SunriseProgram
import io.github.topiautio.blemeshctl.timer.TimerAction
import io.github.topiautio.blemeshctl.timer.TimerSummary
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationProgramsTests {
    private val seven = at(2026, 12, 6, 7, 0)
    private val noScenes: (String) -> String? = { null }

    private fun plan(action: LightAction, now: Long, missed: Boolean = false, scenes: (String) -> String? = noScenes) =
        AutomationPrograms.plan(DueAutomation(automation(action = action), seven, missed), now, scenes)

    @Test
    fun aColourRunsAtItsOccurrenceSoALateStartShows() {
        val run = plan(LightAction.Colour(0xFF8800, 80), seven + 5_000) as AutomationPlan.Run
        assertEquals("on\ncolor ff8800 80\n", run.programText)
        assertEquals(seven, run.fireAtMillis)
        assertEquals(TimerSummary(TimerAction.COLOUR, colourHex = "ff8800", brightness = 80), run.summary)
    }

    @Test
    fun aSunriseRunsInFullOnTimeAndIsShortenedWhenLate() {
        val onTime = plan(LightAction.Sunrise(1800), at(2026, 12, 6, 6, 29, 59)) as AutomationPlan.Run
        assertEquals(at(2026, 12, 6, 6, 30), onTime.fireAtMillis)
        assertEquals(SunriseProgram.text(1800), onTime.programText)
        assertEquals(LightPrograms.summary(LightAction.Sunrise(1800), seven), onTime.summary)

        val late = plan(LightAction.Sunrise(1800), at(2026, 12, 6, 6, 50)) as AutomationPlan.Run
        assertEquals(at(2026, 12, 6, 6, 50), late.fireAtMillis)
        assertEquals(SunriseProgram.text(600), late.programText)
        assertEquals(600L, late.summary.fadeSeconds)

        assertEquals(AutomationPlan.Skip(SkipReason.MISSED), plan(LightAction.Sunrise(1800), at(2026, 12, 6, 6, 59, 30)))
    }

    @Test
    fun aSceneIsLookedUpWhenItRuns() {
        val scene = LightAction.Scene("Ilta")
        assertEquals(AutomationPlan.Skip(SkipReason.NO_SCENE), plan(scene, seven))
        val broken = plan(scene, seven, scenes = { "dance\n" }) as AutomationPlan.Skip
        assertEquals(SkipReason.SCENE_INVALID, broken.reason)
        assertTrue(broken.detail!!.isNotEmpty())
        val run = plan(scene, seven, scenes = { if (it == "Ilta") "white 30\n" else null }) as AutomationPlan.Run
        assertEquals("white 30\n", run.programText)
    }

    @Test
    fun aMissedOccurrenceIsSkipped() {
        assertEquals(AutomationPlan.Skip(SkipReason.MISSED), plan(LightAction.On, seven + 2 * 3_600_000L, missed = true))
    }
}

class AutomationTextsTests {
    private val text = FakeTextSource()
    private val names = listOf("ma", "ti", "ke", "to", "pe", "la", "su")
    private val texts = AutomationTexts(text, names, HELSINKI)

    @Test
    fun daysUseCommonNamesOrTheListInWeekOrder() {
        assertEquals(text.expect(R.string.automation_days_once), texts.days(emptySet()))
        assertEquals(text.expect(R.string.automation_days_every), texts.days(Weekdays.EVERY_DAY))
        assertEquals(text.expect(R.string.automation_days_workdays), texts.days(Weekdays.WORKDAYS))
        assertEquals(text.expect(R.string.automation_days_weekend), texts.days(Weekdays.WEEKEND))
        assertEquals("ma, ke, su", texts.days(setOf(DayOfWeek.SUNDAY, DayOfWeek.WEDNESDAY, DayOfWeek.MONDAY)))
    }

    @Test
    fun theNextOccurrenceIsTodayTomorrowOrADate() {
        val now = at(2026, 12, 6, 6, 0)
        fun next(millis: Long?) = texts.next(automation().copy(nextMillis = millis), now)
        assertEquals(text.expect(R.string.automation_next_today, "07:05"), next(at(2026, 12, 6, 7, 5)))
        assertEquals(text.expect(R.string.automation_next_tomorrow, "07:00"), next(at(2026, 12, 7, 7, 0)))
        assertEquals(text.expect(R.string.automation_next_date, "ti", "8.12.", "21:30"), next(at(2026, 12, 8, 21, 30)))
        assertEquals(text.expect(R.string.automation_off), next(null))
    }

    @Test
    fun actionsAreDescribedLikeTimersButASunriseWithoutItsWakeTime() {
        assertEquals(text.expect(R.string.timer_desc_sunrise_short, "45m"), texts.action(LightAction.Sunrise(2700)))
        assertEquals(text.expect(R.string.timer_desc_white, 30), texts.action(LightAction.White(30)))
        assertEquals("07:05", texts.time(7, 5))
    }
}
