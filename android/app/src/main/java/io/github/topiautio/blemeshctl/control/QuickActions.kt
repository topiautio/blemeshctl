package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.protocol.LightStatus

/** What a quick-settings tile or home-screen widget asks for. */
sealed interface QuickAction {
    val target: ControlTarget

    /**
     * Read the light's state, send the opposite, then read again. Nothing is sent when the
     * light does not report its state, because the opposite of an unknown state is unknown.
     */
    data class Toggle(override val target: ControlTarget.Light) : QuickAction

    /** Send on or off to a light or a group. */
    data class Power(override val target: ControlTarget, val on: Boolean) : QuickAction

    /** Send an RGB colour and brightness level to a light or a group. */
    data class Colour(
        override val target: ControlTarget,
        val red: Int,
        val green: Int,
        val blue: Int,
        val brightness: Int = 100,
    ) : QuickAction {
        init {
            require(red in 0..255) { "Red out of range: $red" }
            require(green in 0..255) { "Green out of range: $green" }
            require(blue in 0..255) { "Blue out of range: $blue" }
            require(brightness in 1..100) { "Brightness out of range: $brightness" }
        }
    }

    /** Send white mode at a brightness level to a light or a group. */
    data class White(
        override val target: ControlTarget,
        val brightness: Int = 100,
    ) : QuickAction {
        init {
            require(brightness in 1..100) { "Brightness out of range: $brightness" }
        }
    }

    /** Apply a saved scene that ends by itself. */
    data class ApplyScene(override val target: ControlTarget, val scene: String) : QuickAction
}

/** How a quick action ended. Only [QuickResult.reported] says anything about the light's state. */
enum class QuickOutcome {
    /** Every write was acknowledged (and, for a toggle, the light was asked again afterwards). */
    DONE,

    /** Some lights of a group acknowledged, others failed. */
    PARTIAL,

    /** Nothing was acknowledged, or a write's outcome is unknown. */
    FAILED,

    /** A toggle sent nothing because the light did not report its state. */
    STATE_UNKNOWN,

    /** The app was already running a command, script or scene. */
    BUSY,

    /** A timer holds the light. */
    TIMER,

    /** Bluetooth is off or its permission is missing. */
    NOT_READY,

    /** The light, group or scene no longer exists, or the scene never ends. */
    MISSING,
}

/**
 * The result of one quick action.
 *
 * [reported] is what the light itself reported in the read that followed a toggle's command, or
 * null when it was not asked or did not answer. [detail] is the controller's status or error text.
 */
data class QuickResult(
    val outcome: QuickOutcome,
    val reported: LightStatus?,
    val detail: String?,
    val atMillis: Long,
)
