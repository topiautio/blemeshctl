package io.github.topiautio.blemeshctl.automation

import io.github.topiautio.blemeshctl.script.ScriptException
import io.github.topiautio.blemeshctl.timer.LightAction
import io.github.topiautio.blemeshctl.timer.LightPrograms
import io.github.topiautio.blemeshctl.timer.TimerSummary

/** What to do with a due occurrence. */
sealed interface AutomationPlan {
    /** Run [programText] at [fireAtMillis]; a fire time in the past makes the timer report itself late. */
    data class Run(val summary: TimerSummary, val programText: String, val fireAtMillis: Long) : AutomationPlan

    /** Nothing runs; [detail] is a raw message from a lower layer when there is one. */
    data class Skip(val reason: SkipReason, val detail: String? = null) : AutomationPlan
}

enum class SkipReason { MISSED, NO_SCENE, SCENE_INVALID }

/** Turns a due occurrence into a timer program at the moment it runs. */
object AutomationPrograms {
    /**
     * Plan [due] at [nowMillis]. A scene is looked up through [sceneScript] now, so the automation
     * runs the scene as it is today. A sunrise that starts late is shortened to end on time.
     */
    fun plan(due: DueAutomation, nowMillis: Long, sceneScript: (String) -> String?): AutomationPlan {
        if (due.missed) return AutomationPlan.Skip(SkipReason.MISSED)
        val occurrence = due.occurrenceMillis
        return when (val action = due.automation.action) {
            is LightAction.Sunrise -> {
                val start = occurrence - action.overSeconds * 1000L
                val remaining = ((occurrence - maxOf(nowMillis, start)) / 1000).toInt()
                if (remaining < AutomationSchedule.MIN_RAMP_MILLIS / 1000) return AutomationPlan.Skip(SkipReason.MISSED)
                val ramp = LightAction.Sunrise(minOf(action.overSeconds, remaining))
                AutomationPlan.Run(LightPrograms.summary(ramp, occurrence), LightPrograms.text(ramp), maxOf(nowMillis, start))
            }
            is LightAction.Scene -> {
                val script = sceneScript(action.name) ?: return AutomationPlan.Skip(SkipReason.NO_SCENE)
                try {
                    AutomationPlan.Run(LightPrograms.summary(action), LightPrograms.text(action, script), occurrence)
                } catch (exception: ScriptException) {
                    AutomationPlan.Skip(SkipReason.SCENE_INVALID, exception.message)
                }
            }
            else -> AutomationPlan.Run(LightPrograms.summary(action), LightPrograms.text(action), occurrence)
        }
    }
}
