package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.timer.LightAction
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * When an automation happens. All times are epoch milliseconds; [ZoneId] gives the clock.
 *
 * An occurrence is the moment the clock reads the automation's time on an allowed day. Each date
 * has at most one: a time repeated when the clocks go back uses its first occurrence, and a time
 * skipped when they go forward moves on by the length of the gap.
 */
object AutomationSchedule {
    /** A sunrise needs at least this much ramp before its wake time, like a sunrise timer. */
    const val MIN_RAMP_MILLIS = 60_000L

    /** An occurrence whose alarm comes later than this is skipped rather than run. */
    const val LATE_LIMIT_MILLIS = 60 * 60_000L

    /** An alarm may be handled this early, against rounding between the alarm and the clock. */
    const val TOLERANCE_MILLIS = 2_000L

    private const val SEARCH_DAYS = 8L

    /** How long before its occurrence an automation starts: a sunrise ramps up to its wake time. */
    fun leadMillis(action: LightAction): Long = if (action is LightAction.Sunrise) action.overSeconds * 1000L else 0L

    /** When the alarm for [occurrence] goes off. */
    fun alarmMillis(automation: Automation, occurrence: Long): Long = occurrence - leadMillis(automation.action)

    /**
     * The first occurrence after [afterMillis] on an allowed day. A sunrise's occurrence also needs
     * [MIN_RAMP_MILLIS] after [afterMillis] for its ramp.
     */
    fun next(automation: Automation, afterMillis: Long, zone: ZoneId): Long {
        val margin = if (automation.action is LightAction.Sunrise) MIN_RAMP_MILLIS else 0L
        val start = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate()
        val time = LocalTime.of(automation.hour, automation.minute)
        for (offset in 0..SEARCH_DAYS) {
            val date = start.plusDays(offset)
            if (automation.repeats && date.dayOfWeek !in automation.days) continue
            // ZonedDateTime.of takes the earlier offset in an overlap and moves a gap forward.
            val occurrence = ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()
            if (occurrence - margin > afterMillis) return occurrence
        }
        throw IllegalStateException("no occurrence within $SEARCH_DAYS days")
    }

    /**
     * True when [occurrence] can no longer run at [nowMillis]: its alarm came over an hour late, or
     * a sunrise has under a minute left before its wake time.
     */
    fun missed(automation: Automation, occurrence: Long, nowMillis: Long): Boolean =
        if (automation.action is LightAction.Sunrise) {
            occurrence - nowMillis < MIN_RAMP_MILLIS
        } else {
            nowMillis - occurrence > LATE_LIMIT_MILLIS
        }
}
