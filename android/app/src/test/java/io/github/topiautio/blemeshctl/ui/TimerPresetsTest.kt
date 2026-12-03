package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.timer.DurationCheck
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import io.github.topiautio.blemeshctl.timer.ScheduleBuilder
import io.github.topiautio.blemeshctl.timer.SunriseProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerPresetsTests {
    private val text = FakeTextSource()

    @Test
    fun everyPresetParsesBackToItsOwnLength() {
        for (seconds in TimerPresets.DELAY + TimerPresets.FADE + TimerPresets.SUNRISE) {
            assertEquals(DurationCheck.Valid(seconds), ScheduleBuilder.checkDuration(TimerPresets.value(seconds)))
        }
    }

    @Test
    fun defaultsPointAtAPresetAndTheSunriseDefaultMatchesItsProgram() {
        assertTrue(TimerPresets.DEFAULT_DELAY in TimerPresets.DELAY.indices)
        assertTrue(TimerPresets.DEFAULT_FADE in TimerPresets.FADE.indices)
        assertEquals(SunriseProgram.DEFAULT_SECONDS.toLong(), TimerPresets.SUNRISE[TimerPresets.DEFAULT_SUNRISE])
        for (seconds in TimerPresets.SUNRISE) {
            assertTrue(seconds in SunriseProgram.MIN_SECONDS.toLong()..SunriseProgram.MAX_SECONDS.toLong())
        }
    }

    @Test
    fun labelsUseHoursOnlyForWholeHours() {
        assertEquals(text.expect(R.string.duration_minutes, 15), TimerPresets.label(15 * 60L, text))
        assertEquals(text.expect(R.string.duration_minutes, 90), TimerPresets.label(90 * 60L, text))
        assertEquals(text.expect(R.string.duration_hours, 2), TimerPresets.label(2 * 3600L, text))
    }
}
