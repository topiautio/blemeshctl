package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.timer.LightAction
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationCodecTests {
    private val header = "blemeshctl-automations 1"

    @Test
    fun everyKindOfAutomationSurvivesARoundTrip() {
        val group = ControlTarget.Group("Ilta; valot=1 % ä")
        val automations = listOf(
            automation(id = "a1", action = LightAction.On).copy(nextMillis = 1L, lastMillis = 2L),
            automation(id = "a2", action = LightAction.Off, days = emptySet()).copy(nextMillis = 3L),
            automation(id = "a3", hour = 23, minute = 59, action = LightAction.Colour(0x0A0B0C, 1), target = group).copy(nextMillis = 4L),
            automation(id = "a4", action = LightAction.White(100), days = setOf(DayOfWeek.SUNDAY, DayOfWeek.MONDAY)).copy(nextMillis = 5L),
            automation(id = "a5", action = LightAction.Scene("Leffa; ilta=1")).copy(nextMillis = 6L),
            automation(id = "a6", action = LightAction.Fade(0xFF8800, 80, 10, 1200)).copy(nextMillis = 7L),
            automation(id = "a7", action = LightAction.Fade(null, 100, null, 60)).copy(enabled = false, lastMillis = 8L),
            automation(id = "a8", hour = 0, minute = 0, action = LightAction.Sunrise(21_600)).copy(nextMillis = 9L),
        )
        val text = AutomationCodec.encode(automations)
        assertTrue(text.startsWith(header + "\n"))
        assertEquals(automations.size + 1, text.trimEnd().lines().size)
        assertEquals(automations, AutomationCodec.decode(text))
    }

    @Test
    fun aSwitchedOffAutomationHasNoNextOccurrence() {
        val text = AutomationCodec.encode(listOf(automation(id = "x").copy(enabled = false, nextMillis = 10L)))
        assertNull(AutomationCodec.decode(text).single().nextMillis)
    }

    @Test
    fun linesThatDoNotDecodeAreSkippedAndTheRestKept() {
        val good = AutomationCodec.encode(listOf(automation(id = "good").copy(nextMillis = 1L))).lines()[1]
        val bad = listOf(
            "garbage",
            good.replace("id=good", "id="),
            good.replace("light=AA%3ABB%3ACC%3ADD%3AEE%3AFF", "light=nope"),
            good.replace("time=07%3A00", "time=24%3A00"),
            good.replace("time=07%3A00", "time=7%3A00"),
            good.replace("days=1%2C2%2C3%2C4%2C5%2C6%2C7", "days=8"),
            good.replace("action=colour", "action=dance"),
            good.replace("level=80", "level=0"),
            good.replace("rgb=ff8800", "rgb=FF8800"),
            good.replace("next=1", "next=soon"),
            good.replace(";level=80", ""),
            "$good;broken",
        )
        for (line in bad) assertTrue(line, line != good)
        val decoded = AutomationCodec.decode((listOf(header) + bad + good).joinToString("\n"))
        assertEquals(listOf("good"), decoded.map { it.id })
    }

    @Test
    fun aMissingOrUnknownHeaderReadsAsNoAutomations() {
        assertEquals(emptyList<Automation>(), AutomationCodec.decode(null))
        assertEquals(emptyList<Automation>(), AutomationCodec.decode(""))
        val text = AutomationCodec.encode(listOf(automation(id = "a")))
        assertEquals(emptyList<Automation>(), AutomationCodec.decode(text.replace(header, "blemeshctl-automations 2")))
        assertEquals(1, AutomationCodec.decode(text).size)
    }
}
