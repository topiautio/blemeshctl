package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.GroupLink
import io.github.topiautio.blemeshctl.control.LinkStatus
import io.github.topiautio.blemeshctl.control.ReportedState
import io.github.topiautio.blemeshctl.control.SentOutcome
import io.github.topiautio.blemeshctl.control.SentState
import io.github.topiautio.blemeshctl.timer.TextSource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Finnish labels for connections, for what was last sent, and for what a light reported.
 *
 * Only [reported] describes a light's state, and only as the light itself reported it when asked.
 * The other labels describe the connection the app holds and whether the light acknowledged a write.
 */
class ControlTexts(
    private val text: TextSource,
    /** Formats a report's time; the time is shown because the light may have changed since. */
    private val clockTime: (Long) -> String = { millis ->
        DateTimeFormatter.ofPattern("H.mm").format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
    },
) {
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

    /**
     * What the light reported when last asked, with the time it was asked, or null when it has
     * not been asked since the app last sent it a command.
     */
    fun reported(reported: ReportedState?): String? {
        if (reported == null) return null
        val time = clockTime(reported.atMillis)
        val status = reported.status ?: return text.get(R.string.reported_unknown, time)
        if (!status.isOn) return text.get(R.string.reported_off, time)
        val hex = status.rgb.toString(16).padStart(6, '0')
        val light = when {
            status.white > 0 && status.rgb == 0 -> text.get(R.string.reported_white)
            status.white > 0 -> text.get(R.string.reported_colour_and_white, hex)
            else -> text.get(R.string.reported_colour, hex)
        }
        return text.get(R.string.reported_on, time, status.brightness, light)
    }

    enum class Tone { GOOD, WARNING, NEUTRAL }
}
