package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.library.LightGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

private const val A = "02:00:00:00:00:0A"
private const val B = "02:00:00:00:00:0B"
private const val C = "02:00:00:00:00:0C"
private const val D = "02:00:00:00:00:0D"
private const val E = "02:00:00:00:00:0E"
private const val F = "02:00:00:00:00:0F"

class ControlStateTests {
    private val group = LightGroup("All", listOf(A, B, C, D))

    private val state = ControlState(
        hasAdapter = true,
        lights = emptyList(),
        groups = listOf(group),
        scenes = emptyList(),
        lastUsed = null,
        connected = setOf(A, B, C),
        connecting = setOf(B),
        unreachable = setOf(D),
        seen = setOf(C, D, E),
        timerLocked = setOf(A),
        scanning = false,
        busy = false,
        work = null,
        status = null,
        sent = emptyMap(),
    )

    @Test
    fun linkStatusUsesTheMostImportantFact() {
        assertEquals(LinkStatus.TIMER, state.linkStatus(A))
        assertEquals(LinkStatus.CONNECTING, state.linkStatus(B))
        assertEquals(LinkStatus.CONNECTED, state.linkStatus(C))
        assertEquals(LinkStatus.UNREACHABLE, state.linkStatus(D))
        assertEquals(LinkStatus.SEEN, state.linkStatus(E))
        assertEquals(LinkStatus.UNKNOWN, state.linkStatus(F))
        assertEquals(LinkStatus.TIMER, state.linkStatus(A.lowercase()))
    }

    @Test
    fun aGroupSummarisesItsMembers() {
        assertEquals(
            GroupLink(total = 4, connected = 1, connecting = true, unreachable = 1, timer = true),
            state.groupLink(group),
        )
        assertEquals(group, state.group("all"))
    }

    @Test
    fun targetKeysIgnoreCaseAndKindsNeverCollide() {
        assertEquals(ControlTarget.Light(A).key, ControlTarget.Light(A.lowercase()).key)
        assertEquals(ControlTarget.Group("Desk").key, ControlTarget.Group(" desk").key)
        assertNotEquals(ControlTarget.Light(A).key, ControlTarget.Group(A).key)
    }
}
