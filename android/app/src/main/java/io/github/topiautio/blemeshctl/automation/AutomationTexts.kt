package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.timer.LightAction
import io.github.topiautio.blemeshctl.timer.LightPrograms
import io.github.topiautio.blemeshctl.timer.TextSource
import io.github.topiautio.blemeshctl.timer.TimerDuration
import io.github.topiautio.blemeshctl.timer.TimerTexts
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Finnish labels for automations; the weekday names come from [weekdayNames], Monday first. */
class AutomationTexts(
    private val text: TextSource,
    private val weekdayNames: List<String>,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val timerTexts = TimerTexts(text, zone)

    init {
        require(weekdayNames.size == 7) { "seven weekday names expected" }
    }

    /** `07:00`. */
    fun time(hour: Int, minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    /** `Kerran`, `Joka päivä`, `Arkisin`, `Viikonloppuisin`, or the days such as `ma, ke, pe`. */
    fun days(days: Set<DayOfWeek>): String = when (days) {
        emptySet<DayOfWeek>() -> text.get(R.string.automation_days_once)
        Weekdays.EVERY_DAY -> text.get(R.string.automation_days_every)
        Weekdays.WORKDAYS -> text.get(R.string.automation_days_workdays)
        Weekdays.WEEKEND -> text.get(R.string.automation_days_weekend)
        else -> days.sorted().joinToString(", ") { weekday(it) }
    }

    fun weekday(day: DayOfWeek): String = weekdayNames[day.value - 1]

    /** What the automation does; a sunrise's wake time is the automation's own time, so it is left out. */
    fun action(action: LightAction): String = when (action) {
        is LightAction.Sunrise -> text.get(R.string.timer_desc_sunrise_short, TimerDuration.format(action.overSeconds.toLong()))
        else -> timerTexts.describe(LightPrograms.summary(action))
    }

    /** `Seuraavaksi tänään klo 07:00`, `… huomenna …`, `… ti 8.12. klo 07:00`, or that it is off. */
    fun next(automation: Automation, nowMillis: Long): String {
        val next = automation.nextMillis ?: return text.get(R.string.automation_off)
        val moment = Instant.ofEpochMilli(next).atZone(zone)
        val clock = time(moment.hour, moment.minute)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return when (moment.toLocalDate()) {
            today -> text.get(R.string.automation_next_today, clock)
            today.plusDays(1) -> text.get(R.string.automation_next_tomorrow, clock)
            else -> text.get(
                R.string.automation_next_date,
                weekday(moment.dayOfWeek),
                "${moment.dayOfMonth}.${moment.monthValue}.",
                clock,
            )
        }
    }

    /** Why a due occurrence did not run, for its notification. */
    fun skipped(plan: AutomationPlan.Skip, automation: Automation): String = when (plan.reason) {
        SkipReason.MISSED -> text.get(R.string.automation_skip_missed)
        SkipReason.NO_SCENE -> text.get(R.string.automation_skip_no_scene, (automation.action as? LightAction.Scene)?.name.orEmpty())
        SkipReason.SCENE_INVALID -> text.get(R.string.timer_error_scene_invalid, plan.detail.orEmpty())
    }

    fun skippedTitle(automation: Automation): String =
        text.get(R.string.automation_skipped_title, time(automation.hour, automation.minute))
}
