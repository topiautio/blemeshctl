package io.github.topiautio.blemeshctl.timer

import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.protocol.TelinkProtocolException
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.script.ScriptException
import java.math.BigInteger
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max

enum class TimerAction { ON, OFF, COLOUR, WHITE, SCENE, FADE, SUNRISE }

enum class FadeColour { WHEEL, WHITE }

/** The input field a problem belongs to. */
enum class ScheduleField { DELAY, COLOUR, BRIGHTNESS, SCENE, FADE_COLOUR, FADE_DURATION, FADE_FROM, FADE_TO, WAKE_TIME, SUNRISE_DURATION }

enum class ScheduleProblem { EMPTY, INVALID_DURATION, TOO_SHORT, TOO_LONG, NO_SCENE, SCENE_INVALID, BAD_PERCENT, BAD_COLOUR, BAD_TIME, SUNRISE_RANGE, TOO_CLOSE }

/** What the user typed and chose in the timer section. */
data class ScheduleInput(
    val action: TimerAction,
    val delayText: String,
    val sceneName: String? = null,
    val sceneScript: String? = null,
    val fadeColour: FadeColour = FadeColour.WHEEL,
    /** The chosen colour as `rrggbb`, for Väri and a colour fade. */
    val wheelColour: String? = null,
    /** Brightness of Väri and Valkoinen, 1–100. */
    val brightness: Int = 100,
    val fadeDurationText: String = "",
    val fromText: String = "",
    val toText: String = "",
    /** Wake time as 24-hour `HH:MM`; the sunrise ramp ends then. */
    val wakeText: String = "",
    /** Ramp length such as `30m`; blank means the default 30 minutes. */
    val sunriseDurationText: String = "",
    val zone: ZoneId = ZoneId.systemDefault(),
)

/** Structured description of a timer; [TimerTexts.describe] turns it into Finnish text. */
data class TimerSummary(
    val action: TimerAction,
    val sceneName: String? = null,
    val colourHex: String? = null,
    val white: Boolean = false,
    /** Brightness of Väri and Valkoinen. */
    val brightness: Int = 100,
    val from: Int = 100,
    /** Null means the fade ends with the light switched off. */
    val to: Int? = null,
    val fadeSeconds: Long? = null,
    /** For a sunrise: when the ramp ends, in epoch milliseconds; [fadeSeconds] is its length. */
    val wakeMillis: Long? = null,
)

/** A validated timer: the program to run [delaySeconds] from the moment it was built. */
data class TimerPlan(
    val summary: TimerSummary,
    val programText: String,
    val delaySeconds: Long,
    val fireAtMillis: Long,
)

sealed interface ScheduleResult {
    data class Ready(val plan: TimerPlan) : ScheduleResult

    /** [detail] carries a raw message from a lower layer when there is one. */
    data class Invalid(val field: ScheduleField, val problem: ScheduleProblem, val detail: String? = null) : ScheduleResult
}

/** Outcome of checking a duration such as `30m`. */
sealed interface DurationCheck {
    data class Valid(val seconds: Long) : DurationCheck

    data class Problem(val problem: ScheduleProblem) : DurationCheck
}

/** Outcome of checking the action's own fields, without its time. */
sealed interface ActionCheck {
    data class Valid(val action: LightAction) : ActionCheck

    data class Problem(val invalid: ScheduleResult.Invalid) : ActionCheck
}

/** Validates user input for a timer before any service is started or anything is sent. */
object ScheduleBuilder {
    private val DURATION = Regex("(?:([0-9]+)h)?(?:([0-9]+)m)?(?:([0-9]+)s)?")
    private const val DEFAULT_FROM = 100

    /** Classify [text] the way [TimerDuration.parse] would, without its English messages. */
    fun checkDuration(text: String): DurationCheck {
        val cleaned = text.trim().lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return DurationCheck.Problem(ScheduleProblem.EMPTY)
        val match = DURATION.matchEntire(cleaned) ?: return DurationCheck.Problem(ScheduleProblem.INVALID_DURATION)
        val (hours, minutes, seconds) = match.destructured
        val total = BigInteger.valueOf(3600) * part(hours) + BigInteger.valueOf(60) * part(minutes) + part(seconds)
        return when {
            total < BigInteger.valueOf(TimerDuration.MIN_SECONDS) -> DurationCheck.Problem(ScheduleProblem.TOO_SHORT)
            total > BigInteger.valueOf(TimerDuration.MAX_SECONDS) -> DurationCheck.Problem(ScheduleProblem.TOO_LONG)
            else -> DurationCheck.Valid(total.toLong())
        }
    }

    /** A timer that runs after the typed delay, or a sunrise that ends at the wake time. */
    fun build(input: ScheduleInput, nowMillis: Long): ScheduleResult {
        if (input.action == TimerAction.SUNRISE) return buildSunrise(input, nowMillis)
        val delay = when (val check = checkDuration(input.delayText)) {
            is DurationCheck.Valid -> check.seconds
            is DurationCheck.Problem -> return ScheduleResult.Invalid(ScheduleField.DELAY, check.problem)
        }
        val action = when (val check = action(input)) {
            is ActionCheck.Valid -> check.action
            is ActionCheck.Problem -> return check.invalid
        }
        val program = LightPrograms.text(action, input.sceneScript)
        return ready(LightPrograms.summary(action), program, delay, nowMillis + delay * 1000)
    }

    /**
     * Check the fields of the chosen action alone, for a timer or a time-of-day automation. A scene
     * must have a script that parses; the action keeps only its name.
     */
    fun action(input: ScheduleInput): ActionCheck = when (input.action) {
        TimerAction.ON -> ActionCheck.Valid(LightAction.On)
        TimerAction.OFF -> ActionCheck.Valid(LightAction.Off)
        TimerAction.COLOUR -> colourAction(input)
        TimerAction.WHITE -> brightness(input)?.let { problem(it) } ?: ActionCheck.Valid(LightAction.White(input.brightness))
        TimerAction.SCENE -> sceneAction(input)
        TimerAction.FADE -> fadeAction(input)
        TimerAction.SUNRISE -> sunriseAction(input)
    }

    private val TIME_OF_DAY = Regex("([0-9]{1,2}):([0-9]{2})")

    private fun buildSunrise(input: ScheduleInput, nowMillis: Long): ScheduleResult {
        val match = TIME_OF_DAY.matchEntire(input.wakeText.trim())
        val hour = match?.groupValues?.get(1)?.toInt()
        val minute = match?.groupValues?.get(2)?.toInt()
        if (hour == null || minute == null || hour > 23 || minute > 59) {
            return ScheduleResult.Invalid(ScheduleField.WAKE_TIME, ScheduleProblem.BAD_TIME)
        }
        val overSeconds = when (val check = sunriseAction(input)) {
            is ActionCheck.Valid -> (check.action as LightAction.Sunrise).overSeconds
            is ActionCheck.Problem -> return check.invalid
        }
        val plan = try {
            SunriseProgram.plan(hour, minute, overSeconds, nowMillis, input.zone)
        } catch (exception: TimerException) {
            return ScheduleResult.Invalid(ScheduleField.WAKE_TIME, ScheduleProblem.TOO_CLOSE, exception.message)
        }
        val action = LightAction.Sunrise(plan.overSeconds)
        val delay = max(0L, (plan.startMillis - nowMillis + 999) / 1000)
        return ready(LightPrograms.summary(action, plan.wakeMillis), LightPrograms.text(action), delay, plan.startMillis)
    }

    private fun sunriseAction(input: ScheduleInput): ActionCheck {
        val overSeconds = if (input.sunriseDurationText.isBlank()) {
            SunriseProgram.DEFAULT_SECONDS.toLong()
        } else {
            when (val check = checkDuration(input.sunriseDurationText)) {
                is DurationCheck.Valid -> check.seconds
                is DurationCheck.Problem -> return problem(ScheduleField.SUNRISE_DURATION, check.problem)
            }
        }
        if (overSeconds !in SunriseProgram.MIN_SECONDS..SunriseProgram.MAX_SECONDS) {
            return problem(ScheduleField.SUNRISE_DURATION, ScheduleProblem.SUNRISE_RANGE)
        }
        return ActionCheck.Valid(LightAction.Sunrise(overSeconds.toInt()))
    }

    private fun colourAction(input: ScheduleInput): ActionCheck {
        val rgb = when (val colour = rgb(input.wheelColour, ScheduleField.COLOUR)) {
            is ParsedColour.Valid -> colour.rgb
            is ParsedColour.Problem -> return ActionCheck.Problem(colour.invalid)
        }
        brightness(input)?.let { return problem(it) }
        return ActionCheck.Valid(LightAction.Colour(rgb, input.brightness))
    }

    private fun brightness(input: ScheduleInput): ScheduleResult.Invalid? =
        if (input.brightness in 1..100) null else ScheduleResult.Invalid(ScheduleField.BRIGHTNESS, ScheduleProblem.BAD_PERCENT)

    private fun sceneAction(input: ScheduleInput): ActionCheck {
        val name = input.sceneName
        val script = input.sceneScript
        if (name.isNullOrBlank() || script == null) {
            return problem(ScheduleField.SCENE, ScheduleProblem.NO_SCENE)
        }
        try {
            BleMeshScript.parse(script, "scene")
        } catch (exception: ScriptException) {
            return problem(ScheduleField.SCENE, ScheduleProblem.SCENE_INVALID, exception.message)
        }
        return ActionCheck.Valid(LightAction.Scene(name))
    }

    private fun fadeAction(input: ScheduleInput): ActionCheck {
        val fadeSeconds = when (val check = checkDuration(input.fadeDurationText)) {
            is DurationCheck.Valid -> check.seconds
            is DurationCheck.Problem -> return problem(ScheduleField.FADE_DURATION, check.problem)
        }
        val from = if (input.fromText.isBlank()) DEFAULT_FROM else percent(input.fromText)
            ?: return problem(ScheduleField.FADE_FROM, ScheduleProblem.BAD_PERCENT)
        val to = if (input.toText.isBlank()) {
            null
        } else {
            percent(input.toText) ?: return problem(ScheduleField.FADE_TO, ScheduleProblem.BAD_PERCENT)
        }
        val rgb = if (input.fadeColour == FadeColour.WHITE) {
            null
        } else {
            when (val colour = rgb(input.wheelColour, ScheduleField.FADE_COLOUR)) {
                is ParsedColour.Valid -> colour.rgb
                is ParsedColour.Problem -> return ActionCheck.Problem(colour.invalid)
            }
        }
        return ActionCheck.Valid(LightAction.Fade(rgb, from, to, fadeSeconds.toInt()))
    }

    private sealed interface ParsedColour {
        data class Valid(val rgb: Int) : ParsedColour

        data class Problem(val invalid: ScheduleResult.Invalid) : ParsedColour
    }

    private fun rgb(text: String?, field: ScheduleField): ParsedColour {
        if (text == null) return ParsedColour.Problem(ScheduleResult.Invalid(field, ScheduleProblem.BAD_COLOUR))
        return try {
            val rgb = TelinkProtocol.parseRgb(text)
            ParsedColour.Valid((rgb.red shl 16) or (rgb.green shl 8) or rgb.blue)
        } catch (exception: TelinkProtocolException) {
            ParsedColour.Problem(ScheduleResult.Invalid(field, ScheduleProblem.BAD_COLOUR, exception.message))
        }
    }

    private fun problem(field: ScheduleField, problem: ScheduleProblem, detail: String? = null): ActionCheck =
        ActionCheck.Problem(ScheduleResult.Invalid(field, problem, detail))

    private fun problem(invalid: ScheduleResult.Invalid): ActionCheck = ActionCheck.Problem(invalid)

    private fun ready(summary: TimerSummary, program: String, delay: Long, fireAt: Long): ScheduleResult =
        ScheduleResult.Ready(TimerPlan(summary, program, delay, fireAt))

    private fun percent(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..100 }

    private fun part(digits: String): BigInteger = if (digits.isEmpty()) BigInteger.ZERO else BigInteger(digits)
}
