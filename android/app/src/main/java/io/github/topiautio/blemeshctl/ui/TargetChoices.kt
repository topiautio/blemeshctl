package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.control.ControlTarget

/** What the timer form offers as the target, separate from the form so that it can be tested. */
object TargetChoices {
    /**
     * Groups first, then lights, like the home screen. The light of an [edited] automation is added
     * when it is not among them: a light without a name leaves the app's list once another light is
     * used, and its automation must not move to another light when only its time is edited.
     */
    fun of(groups: List<String>, lights: List<String>, edited: ControlTarget?): List<ControlTarget> {
        val known = groups.map { ControlTarget.Group(it) } + lights.map { ControlTarget.Light(it) }
        val own = (edited as? ControlTarget.Light)?.takeIf { light -> known.none { it.key == light.key } }
        return known + listOfNotNull(own)
    }

    /** The name of the [edited] automation's group when it is no longer among [choices]. */
    fun missingGroup(choices: List<ControlTarget>, edited: ControlTarget): String? =
        (edited as? ControlTarget.Group)?.takeIf { group -> choices.none { it.key == group.key } }?.name
}
