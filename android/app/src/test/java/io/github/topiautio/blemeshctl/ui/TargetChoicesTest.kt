package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.control.ControlTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val A = "A4:C1:38:00:00:01"
private const val B = "A4:C1:38:00:00:02"

class TargetChoicesTests {
    private val known = listOf(ControlTarget.Group("Olohuone"), ControlTarget.Light(A))

    @Test
    fun groupsComeBeforeLights() {
        assertEquals(known, TargetChoices.of(listOf("Olohuone"), listOf(A), null))
    }

    @Test
    fun anEditedAutomationKeepsALightTheAppNoLongerLists() {
        assertEquals(known + ControlTarget.Light(B), TargetChoices.of(listOf("Olohuone"), listOf(A), ControlTarget.Light(B)))
    }

    @Test
    fun aListedLightOrGroupIsNotAddedTwice() {
        for (edited in listOf(ControlTarget.Light(A), ControlTarget.Light(A.lowercase()), ControlTarget.Group("olohuone"))) {
            assertEquals(known, TargetChoices.of(listOf("Olohuone"), listOf(A), edited))
        }
    }

    @Test
    fun aDeletedGroupIsReportedInsteadOfOffered() {
        val deleted = ControlTarget.Group("Keittio")

        val choices = TargetChoices.of(listOf("Olohuone"), listOf(A), deleted)

        assertEquals(known, choices)
        assertEquals("Keittio", TargetChoices.missingGroup(choices, deleted))
        assertNull(TargetChoices.missingGroup(choices, ControlTarget.Group("olohuone")))
        assertNull(TargetChoices.missingGroup(choices, ControlTarget.Light(B)))
    }
}
