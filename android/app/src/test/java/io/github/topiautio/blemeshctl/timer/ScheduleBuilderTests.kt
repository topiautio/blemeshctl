package io.github.topiautio.blemeshctl.timer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleBuilderTests {
    private val now = 1_700_000_000_000L

    private fun build(input: ScheduleInput) = ScheduleBuilder.build(input, now)

    private fun ready(input: ScheduleInput) = (build(input) as ScheduleResult.Ready).plan

    private fun invalid(input: ScheduleInput) = build(input) as ScheduleResult.Invalid

    private fun fade(
        duration: String = "20m",
        from: String = "",
        to: String = "",
        colour: FadeColour = FadeColour.WHEEL,
        wheel: String? = "ff8800",
    ) = ScheduleInput(
        action = TimerAction.FADE,
        delayText = "5m",
        fadeColour = colour,
        wheelColour = wheel,
        fadeDurationText = duration,
        fromText = from,
        toText = to,
    )

    @Test
    fun durationCheckAgreesWithTheCoreParser() {
        for (text in listOf("30s", "20m", "2h", "1h30m", " 45S ", "24h", "1s", "86400s")) {
            assertEquals(text, DurationCheck.Valid(TimerDuration.parse(text)), ScheduleBuilder.checkDuration(text))
        }
    }

    @Test
    fun durationProblemsAreClassified() {
        val expected = mapOf(
            "" to ScheduleProblem.EMPTY,
            "   " to ScheduleProblem.EMPTY,
            "abc" to ScheduleProblem.INVALID_DURATION,
            "30" to ScheduleProblem.INVALID_DURATION,
            "-5m" to ScheduleProblem.INVALID_DURATION,
            "1.5h" to ScheduleProblem.INVALID_DURATION,
            "5m1h" to ScheduleProblem.INVALID_DURATION,
            "0s" to ScheduleProblem.TOO_SHORT,
            "0m0s" to ScheduleProblem.TOO_SHORT,
            "24h1s" to ScheduleProblem.TOO_LONG,
            "99999999999999999999h" to ScheduleProblem.TOO_LONG,
        )
        for ((text, problem) in expected) {
            assertEquals(text, DurationCheck.Problem(problem), ScheduleBuilder.checkDuration(text))
        }
    }

    @Test
    fun onAndOffBuildSingleCommandPrograms() {
        val on = ready(ScheduleInput(TimerAction.ON, "30m"))
        assertEquals("on\n", on.programText)
        assertEquals(1800L, on.delaySeconds)
        assertEquals(now + 1_800_000, on.fireAtMillis)
        assertEquals(TimerSummary(TimerAction.ON), on.summary)
        assertEquals("off\n", ready(ScheduleInput(TimerAction.OFF, "1h")).programText)
    }

    @Test
    fun colourAndWhiteSwitchOnFirstLikeASavedScene() {
        val colour = ready(ScheduleInput(TimerAction.COLOUR, "10m", wheelColour = "FF8800", brightness = 40))
        assertEquals("on\ncolor ff8800 40\n", colour.programText)
        assertEquals(TimerSummary(TimerAction.COLOUR, colourHex = "ff8800", brightness = 40), colour.summary)
        assertEquals(now + 600_000, colour.fireAtMillis)

        val white = ready(ScheduleInput(TimerAction.WHITE, "10m", brightness = 75))
        assertEquals("on\nwhite 75\n", white.programText)
        assertEquals(TimerSummary(TimerAction.WHITE, white = true, brightness = 75), white.summary)
    }

    @Test
    fun colourAndWhiteInputsAreValidatedPerField() {
        val noColour = invalid(ScheduleInput(TimerAction.COLOUR, "10m"))
        assertEquals(ScheduleField.COLOUR to ScheduleProblem.BAD_COLOUR, noColour.field to noColour.problem)
        val badColour = invalid(ScheduleInput(TimerAction.COLOUR, "10m", wheelColour = "12345g"))
        assertEquals(ScheduleField.COLOUR to ScheduleProblem.BAD_COLOUR, badColour.field to badColour.problem)
        assertTrue(badColour.detail!!.isNotEmpty())
        for (level in listOf(0, 101, -1)) {
            val colour = invalid(ScheduleInput(TimerAction.COLOUR, "10m", wheelColour = "ff8800", brightness = level))
            assertEquals(ScheduleField.BRIGHTNESS to ScheduleProblem.BAD_PERCENT, colour.field to colour.problem)
            val white = invalid(ScheduleInput(TimerAction.WHITE, "10m", brightness = level))
            assertEquals(ScheduleField.BRIGHTNESS to ScheduleProblem.BAD_PERCENT, white.field to white.problem)
        }
        // The delay still comes first.
        assertEquals(ScheduleField.DELAY, invalid(ScheduleInput(TimerAction.COLOUR, "")).field)
    }

    @Test
    fun theActionAloneIsCheckedWithoutADelay() {
        fun valid(input: ScheduleInput) = (ScheduleBuilder.action(input) as ActionCheck.Valid).action
        assertEquals(LightAction.On, valid(ScheduleInput(TimerAction.ON, "")))
        assertEquals(LightAction.Colour(0xFF8800, 60), valid(ScheduleInput(TimerAction.COLOUR, "", wheelColour = "ff8800", brightness = 60)))
        assertEquals(LightAction.White(5), valid(ScheduleInput(TimerAction.WHITE, "", brightness = 5)))
        assertEquals(
            LightAction.Scene("Elokuva"),
            valid(ScheduleInput(TimerAction.SCENE, "", sceneName = "Elokuva", sceneScript = "on\n")),
        )
        assertEquals(LightAction.Fade(null, 100, null, 1200), valid(fade(colour = FadeColour.WHITE).copy(delayText = "")))
        assertEquals(LightAction.Fade(0xFF8800, 80, 10, 1200), valid(fade(from = "80", to = "10")))
        assertEquals(LightAction.Sunrise(1800), valid(ScheduleInput(TimerAction.SUNRISE, "")))
        assertEquals(LightAction.Sunrise(2700), valid(ScheduleInput(TimerAction.SUNRISE, "", sunriseDurationText = "45m")))
        val tooShort = ScheduleBuilder.action(ScheduleInput(TimerAction.SUNRISE, "", sunriseDurationText = "30s")) as ActionCheck.Problem
        assertEquals(ScheduleProblem.SUNRISE_RANGE, tooShort.invalid.problem)
    }

    @Test
    fun everyActionsProgramParsesAndMatchesItsSummary() {
        val actions = listOf(
            LightAction.On,
            LightAction.Off,
            LightAction.Colour(0x0A0B0C, 1),
            LightAction.White(100),
            LightAction.Scene("Ilta"),
            LightAction.Fade(0x123456, 100, 1, 60),
            LightAction.Fade(null, 50, null, 86_400),
            LightAction.Sunrise(60),
        )
        for (action in actions) {
            val text = LightPrograms.text(action, sceneScript = "white 40\n")
            io.github.topiautio.blemeshctl.script.BleMeshScript.parse(text, "test")
            assertTrue(action.toString(), LightPrograms.summary(action).action.name.isNotEmpty())
        }
        assertEquals("on\ncolor 0a0b0c 1\n", LightPrograms.text(LightAction.Colour(0x0A0B0C, 1)))
        assertEquals("white 40\n", LightPrograms.text(LightAction.Scene("Ilta"), "white 40\n"))
        assertEquals(FadeProgram.text("123456", false, 100, 1, 60), LightPrograms.text(LightAction.Fade(0x123456, 100, 1, 60)))
        assertEquals(SunriseProgram.text(60), LightPrograms.text(LightAction.Sunrise(60)))
    }

    @Test
    fun actionsRejectValuesTheirProgramsCannotCarry() {
        val bad = listOf(
            { LightAction.Colour(0x1000000, 50) },
            { LightAction.Colour(0, 0) },
            { LightAction.White(101) },
            { LightAction.Scene(" ") },
            { LightAction.Fade(null, 0, null, 60) },
            { LightAction.Fade(null, 100, 0, 60) },
            { LightAction.Fade(null, 100, null, 0) },
            { LightAction.Fade(null, 100, null, 86_401) },
            { LightAction.Sunrise(59) },
            { LightAction.Sunrise(6 * 3600 + 1) },
        )
        for (make in bad) {
            try {
                make()
                org.junit.Assert.fail("accepted")
            } catch (expected: IllegalArgumentException) {
                // ok
            }
        }
    }

    @Test
    fun aBadDelayIsReportedOnTheDelayField() {
        val result = invalid(ScheduleInput(TimerAction.ON, "soon"))
        assertEquals(ScheduleField.DELAY, result.field)
        assertEquals(ScheduleProblem.INVALID_DURATION, result.problem)
    }

    @Test
    fun sceneUsesItsScriptAndMustParse() {
        val script = "color ff0000 100\nwait 1s\noff\n"
        val plan = ready(ScheduleInput(TimerAction.SCENE, "10s", sceneName = "Elokuva", sceneScript = script))
        assertEquals(script, plan.programText)
        assertEquals(TimerSummary(TimerAction.SCENE, sceneName = "Elokuva"), plan.summary)

        val missing = invalid(ScheduleInput(TimerAction.SCENE, "10s"))
        assertEquals(ScheduleField.SCENE to ScheduleProblem.NO_SCENE, missing.field to missing.problem)

        val broken = invalid(ScheduleInput(TimerAction.SCENE, "10s", sceneName = "Rikki", sceneScript = "bogus\n"))
        assertEquals(ScheduleProblem.SCENE_INVALID, broken.problem)
        assertTrue(broken.detail!!.isNotEmpty())
    }

    @Test
    fun fadeFromTheWheelColourMatchesTheCoreProgram() {
        val plan = ready(fade(duration = "20m", from = "80", to = "10"))
        assertEquals(FadeProgram.text("ff8800", false, 80, 10, 1200), plan.programText)
        assertEquals(
            TimerSummary(TimerAction.FADE, colourHex = "ff8800", from = 80, to = 10, fadeSeconds = 1200),
            plan.summary,
        )
    }

    @Test
    fun fadeDefaultsToStartingAtFullBrightnessAndEndingOff() {
        val plan = ready(fade())
        assertEquals(FadeProgram.text("ff8800", false, 100, null, 1200), plan.programText)
        assertEquals(100, plan.summary.from)
        assertEquals(null, plan.summary.to)
        assertTrue(plan.programText.trimEnd().endsWith("off"))
    }

    @Test
    fun whiteFadeUsesTheNeutralWhiteAndIgnoresTheWheel() {
        val plan = ready(fade(colour = FadeColour.WHITE, wheel = null))
        assertEquals(FadeProgram.text(null, true, 100, null, 1200), plan.programText)
        assertEquals(true, plan.summary.white)
        assertEquals(null, plan.summary.colourHex)
    }

    @Test
    fun fadeInputsAreValidatedPerField() {
        assertEquals(ScheduleField.FADE_DURATION, invalid(fade(duration = "")).field)
        assertEquals(ScheduleProblem.TOO_LONG, invalid(fade(duration = "25h")).problem)
        for (bad in listOf("0", "101", "abc", "5.5", "-3")) {
            assertEquals(bad, ScheduleField.FADE_FROM, invalid(fade(from = bad)).field)
            assertEquals(bad, ScheduleProblem.BAD_PERCENT, invalid(fade(to = bad)).problem)
        }
        assertEquals(ScheduleField.FADE_TO, invalid(fade(to = "0")).field)
        assertEquals(ScheduleField.FADE_COLOUR, invalid(fade(wheel = null)).field)
        assertEquals(ScheduleProblem.BAD_COLOUR, invalid(fade(wheel = "zzzzzz")).problem)
        // The delay is checked before the fade fields.
        assertEquals(ScheduleField.DELAY, invalid(fade(duration = "bad").copy(delayText = "")).field)
    }

    private val helsinki = java.time.ZoneId.of("Europe/Helsinki")

    private fun sunrise(wake: String = "07:00", over: String = "", clock: Long = at(2026, 11, 14, 21, 0)) =
        ScheduleBuilder.build(
            ScheduleInput(
                action = TimerAction.SUNRISE,
                delayText = "",
                wakeText = wake,
                sunriseDurationText = over,
                zone = helsinki,
            ),
            clock,
        )

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0) =
        java.time.LocalDateTime.of(year, month, day, hour, minute, second).atZone(helsinki).toInstant().toEpochMilli()

    @Test
    fun sunriseStartsThirtyMinutesBeforeTheWakeTimeByDefault() {
        val plan = (sunrise() as ScheduleResult.Ready).plan
        assertEquals(at(2026, 11, 15, 6, 30), plan.fireAtMillis)
        assertEquals((plan.fireAtMillis - at(2026, 11, 14, 21, 0)) / 1000, plan.delaySeconds)
        assertEquals(TimerAction.SUNRISE, plan.summary.action)
        assertEquals(1800L, plan.summary.fadeSeconds)
        assertEquals(at(2026, 11, 15, 7, 0), plan.summary.wakeMillis)
        assertEquals(SunriseProgram.text(1800), plan.programText)
    }

    @Test
    fun sunriseHonoursTheChosenLengthAndShortensALateStart() {
        val full = (sunrise(over = "1h") as ScheduleResult.Ready).plan
        assertEquals(at(2026, 11, 15, 6, 0), full.fireAtMillis)

        val late = (sunrise(clock = at(2026, 11, 15, 6, 50)) as ScheduleResult.Ready).plan
        assertEquals(at(2026, 11, 15, 6, 50), late.fireAtMillis)
        assertEquals(600L, late.summary.fadeSeconds)
        assertEquals(0L, late.delaySeconds)
    }

    @Test
    fun sunriseProblemsPointAtTheirFields() {
        for (text in listOf("", "7", "24:00", "07:60", "7:5", "ab:cd", "07:00pm")) {
            val result = sunrise(wake = text) as ScheduleResult.Invalid
            assertEquals(text, ScheduleField.WAKE_TIME to ScheduleProblem.BAD_TIME, result.field to result.problem)
        }
        val cases = mapOf(
            "abc" to ScheduleProblem.INVALID_DURATION,
            "30s" to ScheduleProblem.SUNRISE_RANGE,
            "59s" to ScheduleProblem.SUNRISE_RANGE,
            "6h1s" to ScheduleProblem.SUNRISE_RANGE,
            "25h" to ScheduleProblem.TOO_LONG,
        )
        for ((text, problem) in cases) {
            val result = sunrise(over = text) as ScheduleResult.Invalid
            assertEquals(text, ScheduleField.SUNRISE_DURATION to problem, result.field to result.problem)
        }
        assertTrue(sunrise(over = "1m") is ScheduleResult.Ready)
        assertTrue(sunrise(over = "6h") is ScheduleResult.Ready)

        val close = sunrise(clock = at(2026, 11, 15, 6, 59, 30)) as ScheduleResult.Invalid
        assertEquals(ScheduleField.WAKE_TIME to ScheduleProblem.TOO_CLOSE, close.field to close.problem)
    }
}
