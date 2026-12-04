package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.SignalReading
import io.github.topiautio.blemeshctl.timer.TextSource

/** Facts about the phone that the controller does not track. */
data class DiagnosticsEnvironment(
    val hasAdapter: Boolean,
    val permissionGranted: Boolean,
    val bluetoothOn: Boolean,
    val androidRelease: String,
    val sdkInt: Int,
    val appVersion: String,
)

/** A heading and its lines; a light's section is titled with its name. */
data class DiagnosticsSection(val title: String, val lines: List<String>)

/**
 * The diagnostics screen's content as Finnish text: Bluetooth, each light's connection and
 * signal, and the latest error. It never includes the mesh name or password, so the copied report
 * can be shared. Nothing here claims what a light shows, except a status the light itself reported.
 */
class DiagnosticsReport(
    private val text: TextSource,
    private val controlTexts: ControlTexts,
    private val clockTime: (Long) -> String,
) {
    fun build(state: ControlState, environment: DiagnosticsEnvironment): List<DiagnosticsSection> = buildList {
        add(
            DiagnosticsSection(
                text.get(R.string.diagnostics_bluetooth),
                listOf(
                    text.get(if (environment.hasAdapter) R.string.diagnostics_adapter_found else R.string.diagnostics_adapter_missing),
                    text.get(if (environment.permissionGranted) R.string.diagnostics_permission_granted else R.string.diagnostics_permission_missing),
                    text.get(if (environment.bluetoothOn) R.string.diagnostics_bluetooth_on else R.string.diagnostics_bluetooth_off),
                    text.get(R.string.diagnostics_versions, environment.androidRelease, environment.sdkInt, environment.appVersion),
                ),
            ),
        )
        if (state.lights.isEmpty()) {
            add(DiagnosticsSection(text.get(R.string.diagnostics_lights), listOf(text.get(R.string.diagnostics_no_lights))))
        }
        for (light in state.lights) {
            val lines = mutableListOf<String>()
            if (light.alias != null) lines += light.address
            lines += text.get(R.string.diagnostics_link, controlTexts.linkStatus(state.linkStatus(light.address)))
            lines += signal(state.signal(light.address))
            light.info?.let { lines += text.get(R.string.diagnostics_mesh, it.meshAddress.toString(16).padStart(4, '0')) }
            lines += controlTexts.sent(state.sent(ControlTarget.Light(light.address)))
            controlTexts.reported(state.reported(light.address))?.let { lines += it }
            add(DiagnosticsSection(light.name, lines))
        }
        val error = state.lastError
        add(
            DiagnosticsSection(
                text.get(R.string.diagnostics_last_error),
                listOf(
                    if (error == null) {
                        text.get(R.string.diagnostics_no_errors)
                    } else {
                        text.get(R.string.diagnostics_error_at, clockTime(error.atMillis), error.text)
                    },
                ),
            ),
        )
    }

    /** The whole report as plain text, for copying into a bug report. */
    fun plainText(sections: List<DiagnosticsSection>): String =
        sections.joinToString("\n\n") { section -> (listOf(section.title) + section.lines.map { "  $it" }).joinToString("\n") }

    private fun signal(reading: SignalReading?): String {
        if (reading == null) return text.get(R.string.diagnostics_signal_none)
        val line = text.get(R.string.diagnostics_signal, reading.rssi, clockTime(reading.atMillis))
        return if (reading.rssi < WEAK_RSSI_DBM) text.get(R.string.diagnostics_signal_weak, line) else line
    }

    companion object {
        /** The same threshold as `blemeshctl doctor`: below it, connections start to fail. */
        const val WEAK_RSSI_DBM = -85
    }
}
