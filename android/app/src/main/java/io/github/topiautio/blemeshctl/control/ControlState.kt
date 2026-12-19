package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.library.LightGroup
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.protocol.LightStatus
import java.util.Locale

/** Where a command goes: one light, or every light of a group. */
sealed interface ControlTarget {
    /** Identifies the target in [ControlState.sent]. */
    val key: String

    data class Light(val address: String) : ControlTarget {
        override val key: String
            get() = lightKey(address)
    }

    data class Group(val name: String) : ControlTarget {
        override val key: String
            get() = "group:" + LightNames.key(name)
    }

    companion object {
        fun lightKey(address: String): String = "light:" + address.uppercase(Locale.ROOT)
    }
}

/** How the app's last write to a target ended. None of these says what a light physically did. */
enum class SentOutcome {
    /** Every light acknowledged every write. */
    ACKNOWLEDGED,

    /** Some lights acknowledged every write, others failed. */
    PARTIAL,

    /** Nothing was acknowledged. */
    FAILED,

    /** A write was interrupted, so its outcome is unknown. */
    UNCERTAIN,

    /** The user stopped the script or scene part-way. */
    STOPPED,
}

/** What the app last sent to a target. Kept for this session only. */
data class SentState(
    /** A short Finnish label such as `Päälle` or `Kohtaus 'Iltavalo'`. */
    val label: String,
    /** The colour the command asked for as 0xRRGGBB, or null when it set none. */
    val rgb: Int?,
    val outcome: SentOutcome,
    /** Lights that acknowledged every write. */
    val acknowledged: Int,
    val total: Int,
    val atMillis: Long,
)

/** What a light last reported when asked; [status] is null when it did not answer. Kept for this session only. */
data class ReportedState(val status: LightStatus?, val atMillis: Long)

/** A light's signal strength in dBm when it was last scanned. Kept for this session only. */
data class SignalReading(val rssi: Int, val atMillis: Long)

/** The latest error the app showed, for the diagnostics screen. Kept for this session only. */
data class ErrorRecord(val text: String, val atMillis: Long)

/** A light the app knows: named, a group member, remembered, or seen this session. */
data class KnownLight(val address: String, val alias: String?, val info: AdvertisementInfo?) {
    val name: String
        get() = alias ?: address
}

/** The command, script or scene running now. Only a [program] can be stopped. */
data class RunningWork(val target: ControlTarget, val title: String, val program: Boolean)

data class StatusMessage(val text: String, val error: Boolean)

/** What a light's card says about its connection, highest priority first. */
enum class LinkStatus { TIMER, CONNECTING, CONNECTED, UNREACHABLE, SEEN, UNKNOWN }

/** A group's connection summary for its card. */
data class GroupLink(
    val total: Int,
    val connected: Int,
    val connecting: Boolean,
    val unreachable: Int,
    val timer: Boolean,
)

/** One immutable snapshot of everything the screens show. Addresses are upper-case. */
data class ControlState(
    val hasAdapter: Boolean,
    val lights: List<KnownLight>,
    val groups: List<LightGroup>,
    val scenes: List<Scene>,
    val lastUsed: String?,
    val connected: Set<String>,
    val connecting: Set<String>,
    val unreachable: Set<String>,
    val seen: Set<String>,
    val timerLocked: Set<String>,
    val scanning: Boolean,
    /** A scan, command, script, scene or connection change is running, so new work is refused. */
    val busy: Boolean,
    val work: RunningWork?,
    val status: StatusMessage?,
    val sent: Map<String, SentState>,
    /** The latest status each light reported, keyed by upper-case address. */
    val reported: Map<String, ReportedState> = emptyMap(),
    /** The latest signal strength each light advertised with, keyed by upper-case address. */
    val signals: Map<String, SignalReading> = emptyMap(),
    val lastError: ErrorRecord? = null,
) {
    fun signal(address: String): SignalReading? = signals[address.uppercase(Locale.ROOT)]

    fun reported(address: String): ReportedState? = reported[address.uppercase(Locale.ROOT)]

    fun light(address: String): KnownLight? {
        val normalized = address.uppercase(Locale.ROOT)
        return lights.firstOrNull { it.address == normalized }
    }

    fun group(name: String): LightGroup? = groups.firstOrNull { LightNames.sameName(it.name, name) }

    fun sent(target: ControlTarget): SentState? = sent[target.key]

    /**
     * A single-light command or status read is still trying to connect, so nothing has been
     * written yet and controls for other targets stay unlocked.
     */
    val canSupersede: Boolean
        get() = busy && work != null && !work.program && connecting.isNotEmpty()

    /** Whether controls for [target] should wait for the current work to finish. */
    fun isLockedFor(target: ControlTarget): Boolean =
        busy && (!canSupersede || work?.target == target)

    fun linkStatus(address: String): LinkStatus = when (address.uppercase(Locale.ROOT)) {
        in timerLocked -> LinkStatus.TIMER
        in connecting -> LinkStatus.CONNECTING
        in connected -> LinkStatus.CONNECTED
        in unreachable -> LinkStatus.UNREACHABLE
        in seen -> LinkStatus.SEEN
        else -> LinkStatus.UNKNOWN
    }

    fun groupLink(group: LightGroup): GroupLink {
        val statuses = group.members.map { linkStatus(it) }
        return GroupLink(
            total = statuses.size,
            connected = statuses.count { it == LinkStatus.CONNECTED },
            connecting = LinkStatus.CONNECTING in statuses,
            unreachable = statuses.count { it == LinkStatus.UNREACHABLE },
            timer = LinkStatus.TIMER in statuses,
        )
    }
}
