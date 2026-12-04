package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.GroupLink
import io.github.topiautio.blemeshctl.control.LinkStatus
import io.github.topiautio.blemeshctl.control.SentOutcome
import io.github.topiautio.blemeshctl.control.SentState
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import org.junit.Assert.assertEquals
import org.junit.Test

class ControlTextsTests {
    private val text = FakeTextSource()
    private val texts = ControlTexts(text)

    private fun sent(outcome: SentOutcome, acknowledged: Int, total: Int) =
        SentState("Päälle", null, outcome, acknowledged, total, 0L)

    @Test
    fun sentStatesNeverClaimAPhysicalState() {
        assertEquals(text.expect(R.string.sent_none), texts.sent(null))
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_acknowledged)),
            texts.sent(sent(SentOutcome.ACKNOWLEDGED, 1, 1)),
        )
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_acknowledged_count, 3, 3)),
            texts.sent(sent(SentOutcome.ACKNOWLEDGED, 3, 3)),
        )
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_acknowledged_count, 1, 3)),
            texts.sent(sent(SentOutcome.PARTIAL, 1, 3)),
        )
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_uncertain)),
            texts.sent(sent(SentOutcome.UNCERTAIN, 0, 1)),
        )
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_failed)),
            texts.sent(sent(SentOutcome.FAILED, 0, 1)),
        )
        assertEquals(
            text.expect(R.string.sent_line, "Päälle", text.expect(R.string.sent_stopped)),
            texts.sent(sent(SentOutcome.STOPPED, 0, 1)),
        )
    }

    @Test
    fun aGroupShowsItsMostImportantConnectionFact() {
        assertEquals(text.expect(R.string.link_timer), texts.groupLink(GroupLink(2, 2, connecting = true, unreachable = 0, timer = true)))
        assertEquals(text.expect(R.string.link_connecting), texts.groupLink(GroupLink(2, 1, connecting = true, unreachable = 1, timer = false)))
        assertEquals(text.expect(R.string.link_connected), texts.groupLink(GroupLink(2, 2, connecting = false, unreachable = 0, timer = false)))
        assertEquals(
            text.expect(R.string.group_link_partial, 1, 3),
            texts.groupLink(GroupLink(3, 1, connecting = false, unreachable = 2, timer = false)),
        )
        assertEquals(
            text.expect(R.string.group_link_unreachable, 2, 3),
            texts.groupLink(GroupLink(3, 0, connecting = false, unreachable = 2, timer = false)),
        )
        assertEquals(text.expect(R.string.link_unknown), texts.groupLink(GroupLink(3, 0, connecting = false, unreachable = 0, timer = false)))
    }

    @Test
    fun tonesMarkProblemsAndGoodConnectionsOnly() {
        assertEquals(ControlTexts.Tone.GOOD, texts.tone(LinkStatus.CONNECTED))
        assertEquals(ControlTexts.Tone.WARNING, texts.tone(LinkStatus.UNREACHABLE))
        assertEquals(ControlTexts.Tone.WARNING, texts.tone(LinkStatus.TIMER))
        assertEquals(ControlTexts.Tone.NEUTRAL, texts.tone(LinkStatus.CONNECTING))
        assertEquals(ControlTexts.Tone.NEUTRAL, texts.tone(LinkStatus.UNKNOWN))
        assertEquals(ControlTexts.Tone.WARNING, texts.tone(GroupLink(2, 1, connecting = false, unreachable = 1, timer = false)))
        assertEquals(ControlTexts.Tone.GOOD, texts.tone(GroupLink(2, 2, connecting = false, unreachable = 0, timer = false)))
    }

    @Test
    fun metaLinesJoinStatusAndIdentity() {
        assertEquals(
            text.expect(R.string.meta_join, text.expect(R.string.link_seen), "02:00:00:00:00:0A"),
            texts.lightMeta(LinkStatus.SEEN, "02:00:00:00:00:0A"),
        )
        // An unnamed light's title is its address, so the line does not repeat it.
        assertEquals(text.expect(R.string.link_seen), texts.lightMeta(LinkStatus.SEEN, "02:00:00:00:00:0A", named = false))
        val link = GroupLink(2, 0, connecting = false, unreachable = 0, timer = false)
        assertEquals(
            text.expect(R.string.meta_join, text.plural(R.plurals.group_size, 2, 2), text.expect(R.string.link_unknown)),
            texts.groupMeta(2, link),
        )
    }
}
