package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.GroupLink
import io.github.topiautio.blemeshctl.control.LinkStatus
import io.github.topiautio.blemeshctl.control.SentOutcome
import io.github.topiautio.blemeshctl.control.SentState
import io.github.topiautio.blemeshctl.timer.TextSource

/**
 * Finnish labels for connections and for what was last sent.
 *
 * Lights never report their state, so no label says that a light is on, off or a colour:
 * they describe the connection the app holds and whether the light acknowledged a write.
 */
class ControlTexts(private val text: TextSource) {
    fun linkStatus(status: LinkStatus): String = text.get(
        when (status) {
            LinkStatus.TIMER -> R.string.link_timer
            LinkStatus.CONNECTING -> R.string.link_connecting
            LinkStatus.CONNECTED -> R.string.link_connected
            LinkStatus.UNREACHABLE -> R.string.link_unreachable
            LinkStatus.SEEN -> R.string.link_seen
            LinkStatus.UNKNOWN -> R.string.link_unknown
        },
    )

    /** The most useful single fact about a group's connections. */
    fun groupLink(link: GroupLink): String = when {
        link.timer -> text.get(R.string.link_timer)
        link.connecting -> text.get(R.string.link_connecting)
        link.total > 0 && link.connected == link.total -> text.get(R.string.link_connected)
        link.connected > 0 -> text.get(R.string.group_link_partial, link.connected, link.total)
        link.unreachable > 0 -> text.get(R.string.group_link_unreachable, link.unreachable, link.total)
        else -> text.get(R.string.link_unknown)
    }

    /** `Yhdistetty · AA:BB:CC:DD:EE:FF`; only the status for an unnamed light, whose title is already its address. */
    fun lightMeta(status: LinkStatus, address: String, named: Boolean = true): String =
        if (named) text.get(R.string.meta_join, linkStatus(status), address) else linkStatus(status)

    /** `Ryhmä · 2 valoa · Yhdistetty` */
    fun groupMeta(size: Int, link: GroupLink): String =
        text.get(R.string.meta_join, text.plural(R.plurals.group_size, size, size), groupLink(link))

    /** Whether [status] is good news, a problem, or neither; screens colour it accordingly. */
    fun tone(status: LinkStatus): Tone = when (status) {
        LinkStatus.CONNECTED -> Tone.GOOD
        LinkStatus.UNREACHABLE, LinkStatus.TIMER -> Tone.WARNING
        else -> Tone.NEUTRAL
    }

    fun tone(link: GroupLink): Tone = when {
        link.timer -> Tone.WARNING
        link.connecting -> Tone.NEUTRAL
        link.total > 0 && link.connected == link.total -> Tone.GOOD
        link.unreachable > 0 -> Tone.WARNING
        else -> Tone.NEUTRAL
    }

    /** `Viimeksi lähetetty: Päälle · kuitattu`, or a note that nothing was sent yet. */
    fun sent(sent: SentState?): String {
        if (sent == null) return text.get(R.string.sent_none)
        val outcome = when (sent.outcome) {
            SentOutcome.ACKNOWLEDGED ->
                if (sent.total > 1) {
                    text.get(R.string.sent_acknowledged_count, sent.acknowledged, sent.total)
                } else {
                    text.get(R.string.sent_acknowledged)
                }
            SentOutcome.PARTIAL -> text.get(R.string.sent_acknowledged_count, sent.acknowledged, sent.total)
            SentOutcome.FAILED -> text.get(R.string.sent_failed)
            SentOutcome.UNCERTAIN -> text.get(R.string.sent_uncertain)
            SentOutcome.STOPPED -> text.get(R.string.sent_stopped)
        }
        return text.get(R.string.sent_line, sent.label, outcome)
    }

    enum class Tone { GOOD, WARNING, NEUTRAL }
}
