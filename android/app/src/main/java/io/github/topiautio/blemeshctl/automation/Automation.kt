package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.timer.LightAction
import java.time.DayOfWeek

/**
 * A light or group action at a time of day, like an automation in a home app.
 *
 * [hour]:[minute] is when the action happens; a sunrise ends then, so it starts earlier. [days]
 * empty means once: the automation runs at the next [hour]:[minute] and then switches itself off.
 */
data class Automation(
    val id: String,
    val target: ControlTarget,
    val hour: Int,
    val minute: Int,
    val days: Set<DayOfWeek>,
    val action: LightAction,
    val enabled: Boolean = true,
    /** The next occurrence in epoch milliseconds, or null while switched off. */
    val nextMillis: Long? = null,
    /** The last occurrence that was run or missed, so it is never run twice. */
    val lastMillis: Long? = null,
) {
    init {
        require(hour in 0..23 && minute in 0..59) { "time of day out of range" }
    }

    val repeats: Boolean
        get() = days.isNotEmpty()
}

/** Common day choices. */
object Weekdays {
    val EVERY_DAY: Set<DayOfWeek> = DayOfWeek.entries.toSet()
    val WORKDAYS: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
    val WEEKEND: Set<DayOfWeek> = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
}
