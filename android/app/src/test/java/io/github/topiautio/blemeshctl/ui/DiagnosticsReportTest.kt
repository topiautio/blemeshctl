package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.control.ControlState
import io.github.topiautio.blemeshctl.control.ErrorRecord
import io.github.topiautio.blemeshctl.control.KnownLight
import io.github.topiautio.blemeshctl.control.SignalReading
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DESK = "02:00:00:00:00:0A"
private const val SHELF = "02:00:00:00:00:0B"

class DiagnosticsReportTests {
    private val text = FakeTextSource()
    private val controlTexts = ControlTexts(text) { millis -> "t$millis" }
    private val report = DiagnosticsReport(text, controlTexts) { millis -> "t$millis" }
    private val environment = DiagnosticsEnvironment(
        hasAdapter = true,
        permissionGranted = true,
        bluetoothOn = true,
        androidRelease = "17",
        sdkInt = 37,
        appVersion = "0.8.0",
    )

    private fun info(address: String) = AdvertisementInfo(address, "BleMesh", 0x0211, 0L, 0, 0, 0x67, -60)

    private fun state(
        lights: List<KnownLight> = emptyList(),
        connected: Set<String> = emptySet(),
        unreachable: Set<String> = emptySet(),
        signals: Map<String, SignalReading> = emptyMap(),
        lastError: ErrorRecord? = null,
    ) = ControlState(
        hasAdapter = true,
        lights = lights,
        groups = emptyList(),
        scenes = emptyList(),
        lastUsed = null,
        connected = connected,
        connecting = emptySet(),
        unreachable = unreachable,
        seen = emptySet(),
        timerLocked = emptySet(),
        scanning = false,
        busy = false,
        work = null,
        status = null,
        sent = emptyMap(),
        signals = signals,
        lastError = lastError,
    )

    @Test
    fun bluetoothSectionReportsEachPrerequisite() {
        val ready = report.build(state(), environment).first()
        assertEquals(text.expect(R.string.diagnostics_bluetooth), ready.title)
        assertEquals(
            listOf(
                text.expect(R.string.diagnostics_adapter_found),
                text.expect(R.string.diagnostics_permission_granted),
                text.expect(R.string.diagnostics_bluetooth_on),
                text.expect(R.string.diagnostics_versions, "17", 37, "0.8.0"),
            ),
            ready.lines,
        )
        val broken = report.build(
            state(),
            environment.copy(hasAdapter = false, permissionGranted = false, bluetoothOn = false),
        ).first()
        assertEquals(
            listOf(
                text.expect(R.string.diagnostics_adapter_missing),
                text.expect(R.string.diagnostics_permission_missing),
                text.expect(R.string.diagnostics_bluetooth_off),
            ),
            broken.lines.take(3),
        )
    }

    @Test
    fun withoutLightsItSaysToScan() {
        val sections = report.build(state(), environment)
        assertEquals(text.expect(R.string.diagnostics_lights), sections[1].title)
        assertEquals(listOf(text.expect(R.string.diagnostics_no_lights)), sections[1].lines)
    }

    @Test
    fun eachLightShowsItsConnectionAndSignal() {
        val sections = report.build(
            state(
                lights = listOf(KnownLight(DESK, "Desk", info(DESK)), KnownLight(SHELF, null, null)),
                connected = setOf(DESK),
                unreachable = setOf(SHELF),
                signals = mapOf(DESK to SignalReading(-52, 5L), SHELF to SignalReading(-91, 6L)),
            ),
            environment,
        )
        val desk = sections[1]
        assertEquals("Desk", desk.title)
        assertEquals(DESK, desk.lines[0])
        assertEquals(text.expect(R.string.diagnostics_link, text.expect(R.string.link_connected)), desk.lines[1])
        assertEquals(text.expect(R.string.diagnostics_signal, -52, "t5"), desk.lines[2])
        assertEquals(text.expect(R.string.diagnostics_mesh, "0067"), desk.lines[3])
        assertEquals(text.expect(R.string.sent_none), desk.lines[4])

        val shelf = sections[2]
        assertEquals(SHELF, shelf.title)
        assertEquals(text.expect(R.string.diagnostics_link, text.expect(R.string.link_unreachable)), shelf.lines[0])
        assertEquals(
            text.expect(R.string.diagnostics_signal_weak, text.expect(R.string.diagnostics_signal, -91, "t6")),
            shelf.lines[1],
        )
    }

    @Test
    fun anUnscannedLightHasNoSignal() {
        val sections = report.build(state(lights = listOf(KnownLight(DESK, null, null))), environment)
        assertTrue(text.expect(R.string.diagnostics_signal_none) in sections[1].lines)
    }

    @Test
    fun theLastErrorHasItsTime() {
        val none = report.build(state(), environment).last()
        assertEquals(listOf(text.expect(R.string.diagnostics_no_errors)), none.lines)
        val error = report.build(state(lastError = ErrorRecord("Bluetooth-virhe: timeout", 9L)), environment).last()
        assertEquals(text.expect(R.string.diagnostics_last_error), error.title)
        assertEquals(listOf(text.expect(R.string.diagnostics_error_at, "t9", "Bluetooth-virhe: timeout")), error.lines)
    }

    @Test
    fun plainTextIndentsLinesUnderTheirHeading() {
        val sections = listOf(DiagnosticsSection("A", listOf("1", "2")), DiagnosticsSection("B", listOf("3")))
        assertEquals("A\n  1\n  2\n\nB\n  3", report.plainText(sections))
        assertFalse(report.plainText(report.build(state(), environment)).contains("mesh123"))
    }
}
