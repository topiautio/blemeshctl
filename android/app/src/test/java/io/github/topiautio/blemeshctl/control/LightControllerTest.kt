package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.ble.CommandOutcomeUnknownException
import io.github.topiautio.blemeshctl.ble.CommandReceipt
import io.github.topiautio.blemeshctl.ble.ConnectionReceipt
import io.github.topiautio.blemeshctl.ble.InitialConnectionException
import io.github.topiautio.blemeshctl.ble.MeshCredentials
import io.github.topiautio.blemeshctl.ble.StatusReading
import io.github.topiautio.blemeshctl.library.InMemoryLibraryStorage
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.protocol.LightStatus
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.timer.FakeTextSource
import io.github.topiautio.blemeshctl.timer.TimerAction
import io.github.topiautio.blemeshctl.timer.TimerPlan
import io.github.topiautio.blemeshctl.timer.TimerSpec
import io.github.topiautio.blemeshctl.timer.TimerSummary
import io.github.topiautio.blemeshctl.timer.TimerTexts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val A = "02:00:00:00:00:0A"
private const val B = "02:00:00:00:00:0B"
private const val GROUP = "Both"
private const val NOW = 1_000_000L

private fun info(address: String) = AdvertisementInfo(
    address = address,
    name = "BleMesh",
    meshUuid = 0x0211,
    commandMacPrefix = 0L,
    productUuid = 0,
    status = 0,
    meshAddress = 1,
    rssi = -60,
)

private fun short(address: String) = address.takeLast(1)

private fun describe(opcode: Int, parameters: ByteArray): String = when {
    opcode == TelinkProtocol.COMMAND_ON_OFF && parameters.contentEquals(TelinkProtocol.onParameters()) -> "on"
    opcode == TelinkProtocol.COMMAND_ON_OFF -> "off"
    else -> "0x" + opcode.toString(16)
}

/** One fake connection; it logs to [Bench.events] and fails or blocks as the bench says. */
private class FakeLink(private val name: String, private val bench: Bench) : LightLink {
    override var connectedAddress: String? = null
        private set

    override suspend fun connect(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
    ): ConnectionReceipt {
        bench.connectGates[address]?.await()
        val reused = open(address, credentials)
        return ConnectionReceipt(info(address).copy(rssi = bench.receiptRssi), reused, cachedInfo != null)
    }

    override suspend fun send(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
        opcode: Int,
        parameters: ByteArray,
    ): CommandReceipt {
        val reused = open(address, credentials)
        bench.gate?.await()
        bench.sendFailures[address]?.let {
            connectedAddress = null
            throw it
        }
        bench.events += "$name send ${short(address)} ${describe(opcode, parameters)}"
        if (describe(opcode, parameters) == "off") bench.reportsAfterOff[address]?.let { bench.reports[address] = it }
        return CommandReceipt(info(address).copy(rssi = bench.receiptRssi), reused, cachedInfo != null)
    }

    override suspend fun readStatus(
        address: String,
        cachedInfo: AdvertisementInfo?,
        credentials: MeshCredentials,
    ): StatusReading {
        val reused = open(address, credentials)
        bench.events += "$name read ${short(address)}"
        return StatusReading(info(address), bench.reports[address], reused, cachedInfo != null)
    }

    private fun open(address: String, credentials: MeshCredentials): Boolean {
        if (connectedAddress == address) return true
        bench.credentials += credentials
        connectedAddress = null
        bench.connectFailures[address]?.let { throw it }
        connectedAddress = address
        bench.events += "$name open ${short(address)}"
        return false
    }

    override suspend fun disconnect() {
        bench.events += "$name disconnect"
        connectedAddress = null
    }

    override fun shutdown() {
        bench.events += "$name shutdown"
        connectedAddress = null
    }
}

private class FakeStore : ControlStore {
    override var meshName = "TestMesh"
    override var password = "test"
    override var colour = "00ff00"
    override var brightness = 100
    override var script: String? = null
    override var scriptGroup: String? = null
    override var scriptAsText = false
    override var pureBlack = false
    override var askedNotifications = false
    var remembered: RememberedLight? = null

    override fun lastLight(): RememberedLight? = remembered

    override fun rememberLight(address: String, info: AdvertisementInfo?) {
        remembered = RememberedLight(address, info)
    }
}

private class FakeBluetooth : BluetoothAccess {
    override val hasAdapter = true
    var ready = true

    override fun isReady(): Boolean = ready
}

private class FakeScanner : LightScanner {
    var found: List<AdvertisementInfo> = emptyList()
    var scans = 0

    override suspend fun scan(): List<AdvertisementInfo> {
        scans++
        return found
    }
}

private class FakeTimers : TimerGateway {
    var locked: Set<String> = emptySet()
    val scheduled = mutableListOf<TimerSpec>()
    var failure: Exception? = null

    override fun lockedAddresses(): Set<String> = locked

    override fun schedule(spec: TimerSpec) {
        failure?.let { throw it }
        scheduled += spec
        locked = locked + spec.target.addresses
    }

    override fun observe(onChange: () -> Unit): () -> Unit = {}
}

/** Everything a controller talks to, faked. */
private class Bench {
    val events = mutableListOf<String>()
    val credentials = mutableListOf<MeshCredentials>()
    val connectFailures = mutableMapOf<String, Exception>()
    val sendFailures = mutableMapOf<String, Exception>()

    /** What each light answers a status query with; a missing entry means no answer. */
    val reports = mutableMapOf<String, LightStatus>()

    /** What a light reports once it has been sent off, replacing its [reports] entry. */
    val reportsAfterOff = mutableMapOf<String, LightStatus>()

    /** The signal strength in every receipt; null as when connecting from cached details. */
    var receiptRssi: Int? = -60

    /** While set, every write waits for it. */
    var gate: CompletableDeferred<Unit>? = null

    /** While set for an address, [FakeLink.connect] waits on it to simulate an unreachable light. */
    val connectGates = mutableMapOf<String, CompletableDeferred<Unit>>()
    val store = FakeStore()
    val bluetooth = FakeBluetooth()
    val scanner = FakeScanner()
    val timers = FakeTimers()
    val texts = FakeTextSource()
    val library = LightLibrary(InMemoryLibraryStorage())
    private val main = FakeLink("main", this)

    fun withGroup(): Bench = apply {
        library.setAlias(A, "Desk")
        library.setAlias(B, "Window")
        library.saveGroup(GROUP, listOf(A, B))
    }

    fun controller(scope: CoroutineScope) = LightController(
        scope = scope,
        settings = store,
        library = library,
        bluetooth = bluetooth,
        scanner = scanner,
        mainLink = main,
        newLink = { address -> FakeLink("group ${short(address)}", this) },
        timers = timers,
        texts = texts,
        clock = { NOW },
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class LightControllerTests {
    @Test
    fun aCommandToOneLightIsAcknowledgedAndRemembersTheLight() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        assertTrue(controller.state.busy)
        assertEquals(LinkStatus.CONNECTING, controller.state.linkStatus(A))
        advanceUntilIdle()

        val state = controller.state
        assertEquals(listOf("main open A", "main send A on"), bench.events)
        assertEquals(SentState("Päälle", null, SentOutcome.ACKNOWLEDGED, 1, 1, NOW), state.sent(ControlTarget.Light(A)))
        assertEquals(A, state.lastUsed)
        assertEquals(RememberedLight(A, info(A)), bench.store.remembered)
        assertEquals(LinkStatus.CONNECTED, state.linkStatus(A))
        assertFalse(state.busy)
        assertEquals(MeshCredentials("TestMesh", "test"), bench.credentials.single())
    }

    @Test
    fun aColourCommandRecordsTheColourItAskedFor() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.Colour(255, 128, 0, 40))
        advanceUntilIdle()

        assertEquals(listOf("main open A", "main send A 0xf1"), bench.events)
        assertEquals(
            SentState("Väri 40 %", 0xFF8000, SentOutcome.ACKNOWLEDGED, 1, 1, NOW),
            controller.state.sent(ControlTarget.Light(A)),
        )
    }

    @Test
    fun aGroupCommandUsesOneLinkPerMemberAfterClosingTheSingleLightLink() = runTest {
        val bench = Bench().withGroup()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        bench.events.clear()

        controller.send(ControlTarget.Group(GROUP), QuickCommand.Off)
        advanceUntilIdle()

        assertEquals(
            listOf("main disconnect", "group A open A", "group B open B", "group A send A off", "group B send B off"),
            bench.events,
        )
        val state = controller.state
        assertEquals(SentState("Pois", null, SentOutcome.ACKNOWLEDGED, 2, 2, NOW), state.sent(ControlTarget.Group(GROUP)))
        assertEquals(SentOutcome.ACKNOWLEDGED, state.sent(ControlTarget.Light(B))?.outcome)
        assertEquals(setOf(A, B), state.connected)
        assertEquals(GroupLink(2, 2, connecting = false, unreachable = 0, timer = false), state.groupLink(state.group(GROUP)!!))
    }

    @Test
    fun anUnreachableMemberMakesTheGroupResultPartial() = runTest {
        val bench = Bench().withGroup()
        bench.connectFailures[B] = InitialConnectionException("not found")
        val controller = bench.controller(this)

        controller.send(ControlTarget.Group(GROUP), QuickCommand.On)
        advanceUntilIdle()

        val state = controller.state
        assertEquals(SentState("Päälle", null, SentOutcome.PARTIAL, 1, 2, NOW), state.sent(ControlTarget.Group(GROUP)))
        assertEquals(SentOutcome.ACKNOWLEDGED, state.sent(ControlTarget.Light(A))?.outcome)
        assertEquals(SentOutcome.FAILED, state.sent(ControlTarget.Light(B))?.outcome)
        assertEquals(LinkStatus.UNREACHABLE, state.linkStatus(B))
        assertTrue(state.status!!.text, state.status!!.text.contains("Window: ei tavoitettu yhdistettäessä"))
    }

    @Test
    fun onlyOneOperationRunsAtATime() = runTest {
        val bench = Bench()
        val gate = CompletableDeferred<Unit>()
        bench.gate = gate
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        runCurrent()
        assertEquals(RunningWork(ControlTarget.Light(A), "Päälle", program = false), controller.state.work)
        controller.send(ControlTarget.Light(B), QuickCommand.Off)
        controller.scan()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("main open A", "main send A on"), bench.events)
        assertEquals(0, bench.scanner.scans)
        assertNull(controller.state.work)
        assertFalse(controller.state.busy)
    }

    @Test
    fun theWarmConnectionOpensTheLastUsedLight() = runTest {
        val bench = Bench()
        bench.store.remembered = RememberedLight(A, info(A))
        val controller = bench.controller(this)

        controller.onScreenShown()
        assertEquals(LinkStatus.CONNECTING, controller.state.linkStatus(A))
        assertFalse(controller.state.busy)
        advanceUntilIdle()

        assertEquals(listOf("main open A"), bench.events)
        assertEquals(LinkStatus.CONNECTED, controller.state.linkStatus(A))
    }

    @Test
    fun theWarmConnectionLeavesALightThatATimerHolds() = runTest {
        val bench = Bench()
        bench.store.remembered = RememberedLight(A, info(A))
        bench.timers.locked = setOf(A)
        val controller = bench.controller(this)

        controller.onScreenShown()
        advanceUntilIdle()

        assertTrue(bench.events.isEmpty())
        assertEquals(LinkStatus.TIMER, controller.state.linkStatus(A))
    }

    @Test
    fun aManualDisconnectIsNotUndoneByTheWarmConnection() = runTest {
        val bench = Bench()
        bench.store.remembered = RememberedLight(A, info(A))
        val controller = bench.controller(this)
        controller.onScreenShown()
        advanceUntilIdle()

        controller.disconnect()
        advanceUntilIdle()
        controller.onScreenShown()
        controller.prepare(ControlTarget.Light(A))
        advanceUntilIdle()
        assertEquals(listOf("main open A", "main disconnect"), bench.events)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        assertEquals(listOf("main open A", "main disconnect", "main open A", "main send A on"), bench.events)
    }

    @Test
    fun openingAnotherLightMovesTheConnectionToIt() = runTest {
        val bench = Bench()
        bench.store.remembered = RememberedLight(A, info(A))
        val controller = bench.controller(this)
        controller.onScreenShown()
        advanceUntilIdle()

        controller.prepare(ControlTarget.Light(B))
        advanceUntilIdle()

        assertEquals(listOf("main open A", "main open B"), bench.events)
        assertEquals(B, controller.state.lastUsed)
        assertEquals(setOf(B), controller.state.connected)
    }

    @Test
    fun anInterruptedWriteIsUncertainAndTheLightStillCountsAsReachable() = runTest {
        val bench = Bench()
        bench.sendFailures[A] = CommandOutcomeUnknownException("dropped")
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()

        val state = controller.state
        assertEquals(SentState("Päälle", null, SentOutcome.UNCERTAIN, 0, 1, NOW), state.sent(ControlTarget.Light(A)))
        assertEquals(StatusMessage("Komennon lopputulos jäi epävarmaksi: dropped", true), state.status)
        assertEquals(LinkStatus.UNKNOWN, state.linkStatus(A))
    }

    @Test
    fun aLightThatCannotBeReachedIsMarkedUnreachable() = runTest {
        val bench = Bench()
        bench.connectFailures[A] = InitialConnectionException("not found")
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.Off)
        advanceUntilIdle()

        val state = controller.state
        assertEquals(SentState("Pois", null, SentOutcome.FAILED, 0, 1, NOW), state.sent(ControlTarget.Light(A)))
        assertEquals(LinkStatus.UNREACHABLE, state.linkStatus(A))
        assertTrue(bench.events.isEmpty())
    }

    @Test
    fun stoppingAScriptRecordsItAsStoppedAndClosesTheConnection() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        val program = BleMeshScript.parse("loop:\n  on\n  wait 1s\n  off\n  wait 1s", "test.blemesh")

        controller.runScript(ControlTarget.Light(A), program)
        advanceTimeBy(2_500)
        assertEquals(RunningWork(ControlTarget.Light(A), "Skripti", program = true), controller.state.work)
        controller.stopProgram()
        advanceUntilIdle()

        val state = controller.state
        assertEquals(
            listOf("main open A", "main send A on", "main send A off", "main send A on", "main disconnect"),
            bench.events,
        )
        assertEquals(SentState("Skripti", null, SentOutcome.STOPPED, 0, 1, NOW), state.sent(ControlTarget.Light(A)))
        assertNull(state.work)
        assertEquals("Skripti pysäytettiin ja BLE-yhteys katkaistaan.", state.status?.text)
    }

    @Test
    fun schedulingATimerReleasesTheTargetsConnectionFirst() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        bench.events.clear()
        val plan = TimerPlan(TimerSummary(TimerAction.OFF), "off\n", delaySeconds = 60, fireAtMillis = NOW + 60_000)

        assertTrue(controller.scheduleTimer(ControlTarget.Light(A), plan))
        advanceUntilIdle()

        assertEquals(listOf("main disconnect"), bench.events)
        val spec = bench.timers.scheduled.single()
        assertEquals(setOf(A), spec.target.addresses)
        assertFalse(spec.target.isGroup)
        assertEquals(MeshCredentials("TestMesh", "test"), spec.credentials)
        assertEquals(bench.texts.expect(R.string.timer_desc_off), spec.request.description)
        assertEquals(LinkStatus.TIMER, controller.state.linkStatus(A))
        val clock = TimerTexts(bench.texts).clock(NOW + 60_000)
        assertEquals(
            bench.texts.expect(R.string.timer_scheduled_status, spec.request.description, A, clock),
            controller.state.status?.text,
        )
    }

    @Test
    fun aTimerForAGroupKeepsConnectionsToOtherLights() = runTest {
        val bench = Bench().withGroup()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Group(GROUP), QuickCommand.On)
        advanceUntilIdle()
        bench.library.saveGroup("Only Desk", listOf(A))
        bench.events.clear()
        val plan = TimerPlan(TimerSummary(TimerAction.ON), "on\n", delaySeconds = 60, fireAtMillis = NOW + 60_000)

        assertTrue(controller.scheduleTimer(ControlTarget.Group("Only Desk"), plan))
        advanceUntilIdle()

        assertEquals(listOf("group A shutdown"), bench.events)
        assertEquals(setOf(B), controller.state.connected)
        assertTrue(bench.timers.scheduled.single().target.isGroup)
    }

    @Test
    fun aTimerServiceThatCannotStartIsReported() = runTest {
        val bench = Bench()
        bench.timers.failure = IllegalStateException("refused")
        val controller = bench.controller(this)
        val plan = TimerPlan(TimerSummary(TimerAction.ON), "on\n", delaySeconds = 60, fireAtMillis = NOW + 60_000)

        assertTrue(controller.scheduleTimer(ControlTarget.Light(A), plan))
        advanceUntilIdle()

        assertEquals(bench.texts.expect(R.string.timer_start_failed, "refused"), controller.state.status?.text)
        assertFalse(controller.state.busy)
    }

    @Test
    fun aTimerQueuedElsewhereTakesItsLightFromTheApp() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        bench.events.clear()
        // An automation's run, queued by the alarm rather than by this controller.
        bench.timers.locked = setOf(A)

        controller.releaseTimerLights()
        advanceUntilIdle()

        assertEquals(listOf("main disconnect"), bench.events)
        assertEquals(LinkStatus.TIMER, controller.state.linkStatus(A))
        assertFalse(controller.state.busy)
        // The status no longer claims that the light is connected.
        assertEquals(bench.texts.expect(R.string.automation_released_light, A), controller.state.status?.text)
    }

    @Test
    fun releasingTimerLightsKeepsTheOtherGroupConnections() = runTest {
        val bench = Bench().withGroup()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Group(GROUP), QuickCommand.On)
        advanceUntilIdle()
        bench.events.clear()
        bench.timers.locked = setOf(A)

        controller.releaseTimerLights()
        advanceUntilIdle()

        assertEquals(listOf("group A shutdown"), bench.events)
        assertEquals(setOf(B), controller.state.connected)
    }

    @Test
    fun releasingTimerLightsLeavesUnrelatedConnectionsAlone() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        bench.events.clear()
        bench.timers.locked = setOf(B)

        controller.releaseTimerLights()
        advanceUntilIdle()

        assertTrue(bench.events.isEmpty())
        assertEquals(setOf(A), controller.state.connected)
    }

    @Test
    fun aFirstScanRemembersALightAndConnectsToIt() = runTest {
        val bench = Bench()
        bench.scanner.found = listOf(info(B), info(A))
        val controller = bench.controller(this)

        controller.onScreenShown()
        advanceUntilIdle()

        val state = controller.state
        assertEquals(1, bench.scanner.scans)
        assertEquals(A, state.lastUsed)
        assertEquals(RememberedLight(A, info(A)), bench.store.remembered)
        assertEquals(setOf(A, B), state.seen)
        assertEquals(listOf(A, B), state.lights.map { it.address })
        assertEquals(listOf("main open A"), bench.events)
    }

    @Test
    fun withoutBluetoothNothingIsSent() = runTest {
        val bench = Bench()
        bench.bluetooth.ready = false
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()

        assertTrue(bench.events.isEmpty())
        assertNull(controller.state.sent(ControlTarget.Light(A)))
        assertEquals(
            StatusMessage("Bluetooth ei ole käytettävissä. Anna Bluetooth-lupa ja kytke Bluetooth päälle.", false),
            controller.state.status,
        )
    }

    @Test
    fun listenersSeeTheFinalState() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        val seen = mutableListOf<ControlState>()
        controller.addListener { seen += it }

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()

        assertTrue(seen.first().busy)
        assertFalse(seen.last().busy)
        assertEquals(SentOutcome.ACKNOWLEDGED, seen.last().sent(ControlTarget.Light(A))?.outcome)
    }

    @Test
    fun readingStatusKeepsWhatTheLightReported() = runTest {
        val bench = Bench()
        val reply = LightStatus(1, 70, 0x12, 0x34, 0x56, 0)
        bench.reports[A] = reply
        val controller = bench.controller(this)

        controller.readStatus(ControlTarget.Light(A))
        assertTrue(controller.state.busy)
        advanceUntilIdle()

        assertEquals(listOf("main open A", "main read A"), bench.events)
        assertEquals(ReportedState(reply, NOW), controller.state.reported(A))
        assertNull(controller.state.sent(ControlTarget.Light(A)))
        assertEquals(A, controller.state.lastUsed)
        assertFalse(controller.state.busy)
    }

    @Test
    fun aLightThatDoesNotAnswerIsUnknownAndACommandClearsTheReport() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        controller.readStatus(ControlTarget.Light(A))
        advanceUntilIdle()
        assertEquals(ReportedState(null, NOW), controller.state.reported(A))

        controller.send(ControlTarget.Light(A), QuickCommand.Off)
        advanceUntilIdle()
        assertNull(controller.state.reported(A))
    }

    @Test
    fun aTimerLockedLightIsNotRead() = runTest {
        val bench = Bench()
        bench.timers.locked = setOf(A)
        val controller = bench.controller(this)

        controller.readStatus(ControlTarget.Light(A))
        advanceUntilIdle()

        assertEquals(emptyList<String>(), bench.events)
        assertNull(controller.state.reported(A))
    }

    @Test
    fun aScanKeepsEachLightsSignalAndACachedConnectionDoesNotEraseIt() = runTest {
        val bench = Bench()
        bench.scanner.found = listOf(info(A).copy(rssi = -52), info(B).copy(rssi = -91))
        // Receipts without a signal, as from connections made with cached details, keep the scan's.
        bench.receiptRssi = null
        val controller = bench.controller(this)

        controller.scan()
        advanceUntilIdle()
        assertEquals(listOf("main open A"), bench.events)
        assertEquals(SignalReading(-52, NOW), controller.state.signal(A))
        assertEquals(SignalReading(-91, NOW), controller.state.signal(B))

        controller.send(ControlTarget.Light(B), QuickCommand.On)
        advanceUntilIdle()
        assertEquals(SignalReading(-91, NOW), controller.state.signal(B))
    }

    @Test
    fun theLastErrorIsKeptAfterTheStatusMovesOn() = runTest {
        val bench = Bench()
        bench.connectFailures[A] = InitialConnectionException("not found")
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()
        bench.connectFailures.clear()
        controller.send(ControlTarget.Light(A), QuickCommand.Off)
        advanceUntilIdle()

        assertFalse(controller.state.status!!.error)
        assertEquals(ErrorRecord("Bluetooth-virhe: not found", NOW), controller.state.lastError)
    }

    @Test
    fun aGroupMemberFailureBecomesTheLastError() = runTest {
        val bench = Bench().withGroup()
        bench.connectFailures[B] = InitialConnectionException("gone")
        val controller = bench.controller(this)

        controller.send(ControlTarget.Group(GROUP), QuickCommand.On)
        advanceUntilIdle()

        val error = controller.state.lastError!!
        assertTrue(error.text, error.text.startsWith("Window: ei tavoitettu"))
        assertTrue(error.text, error.text.contains("gone"))
    }

    @Test
    fun aRejectedLoginSaysToCheckTheCredentials() = runTest {
        val bench = Bench()
        bench.connectFailures[A] = io.github.topiautio.blemeshctl.protocol.LoginRejectedException()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        advanceUntilIdle()

        val expected = "Valo hylkäsi mesh-nimen tai salasanan. Tarkista ne Asetuksista."
        assertEquals(StatusMessage(expected, true), controller.state.status)
        assertEquals(ErrorRecord(expected, NOW), controller.state.lastError)
    }

    // --- Quick actions ---------------------------------------------------------------------------

    @Test
    fun aToggleReadsSendsTheOppositeAndReadsAgain() = runTest {
        val bench = Bench()
        bench.reports[A] = LightStatus(1, 70, 0x12, 0x34, 0x56, 0)
        bench.reportsAfterOff[A] = LightStatus(0, 0, 0, 0, 0, 0)
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A)))

        assertEquals(listOf("main open A", "main read A", "main send A off", "main read A"), bench.events)
        assertEquals(QuickOutcome.DONE, result.outcome)
        assertEquals(false, result.reported?.isOn)
        assertEquals(SentOutcome.ACKNOWLEDGED, controller.state.sent(ControlTarget.Light(A))?.outcome)
        assertFalse(controller.state.busy)
    }

    @Test
    fun aToggleOfALightThatIsOffTurnsItOn() = runTest {
        val bench = Bench()
        bench.reports[A] = LightStatus(0, 0, 0, 0, 0, 0)
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A)))

        assertTrue(bench.events.contains("main send A on"))
        assertEquals(QuickOutcome.DONE, result.outcome)
    }

    @Test
    fun aToggleSendsNothingWhenTheLightDoesNotReport() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A)))

        assertEquals(listOf("main open A", "main read A"), bench.events)
        assertEquals(QuickOutcome.STATE_UNKNOWN, result.outcome)
        assertNull(result.reported)
    }

    @Test
    fun aToggleThatCannotReachTheLightFails() = runTest {
        val bench = Bench()
        bench.connectFailures[A] = InitialConnectionException("not found")
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A)))

        assertEquals(QuickOutcome.FAILED, result.outcome)
        assertEquals("Bluetooth-virhe: not found", result.detail)
        assertTrue(bench.events.isEmpty())
    }

    @Test
    fun aToggleWhoseWriteIsInterruptedDoesNotReadAgain() = runTest {
        val bench = Bench()
        bench.reports[A] = LightStatus(1, 70, 0, 0, 0, 0)
        bench.sendFailures[A] = CommandOutcomeUnknownException("dropped")
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A)))

        assertEquals(QuickOutcome.FAILED, result.outcome)
        assertEquals(listOf("main open A", "main read A"), bench.events)
        assertNull(result.reported)
    }

    @Test
    fun aQuickActionDoesNotInterruptRunningWork() = runTest {
        val bench = Bench()
        bench.gate = CompletableDeferred()
        val controller = bench.controller(this)
        controller.send(ControlTarget.Light(A), QuickCommand.On)

        val result = controller.runQuickAction(QuickAction.Power(ControlTarget.Light(A), on = false))

        assertEquals(QuickOutcome.BUSY, result.outcome)
        bench.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("main open A", "main send A on"), bench.events)
    }

    @Test
    fun aQuickActionLeavesTimerLightsAndNeedsBluetooth() = runTest {
        val bench = Bench().withGroup()
        bench.timers.locked = setOf(B)
        val controller = bench.controller(this)

        assertEquals(QuickOutcome.TIMER, controller.runQuickAction(QuickAction.Power(ControlTarget.Group(GROUP), true)).outcome)
        assertEquals(QuickOutcome.TIMER, controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(B))).outcome)
        bench.bluetooth.ready = false
        assertEquals(QuickOutcome.NOT_READY, controller.runQuickAction(QuickAction.Toggle(ControlTarget.Light(A))).outcome)
        assertTrue(bench.events.isEmpty())
    }

    @Test
    fun aQuickPowerCommandReportsAGroupsPartialResult() = runTest {
        val bench = Bench().withGroup()
        bench.connectFailures[B] = InitialConnectionException("gone")
        val controller = bench.controller(this)

        val result = controller.runQuickAction(QuickAction.Power(ControlTarget.Group(GROUP), on = true))

        assertEquals(QuickOutcome.PARTIAL, result.outcome)
        assertNull(result.reported)
        assertEquals(QuickOutcome.MISSING, controller.runQuickAction(QuickAction.Power(ControlTarget.Group("Nope"), true)).outcome)
    }

    @Test
    fun aQuickSceneMustExistAndEndByItself() = runTest {
        val bench = Bench()
        bench.library.saveScene("Ilta", "color ff8800 40")
        bench.library.saveScene("Disko", "loop:\n  on\n  wait 1s\n  off\n  wait 1s")
        val controller = bench.controller(this)

        assertEquals(QuickOutcome.MISSING, controller.runQuickAction(QuickAction.ApplyScene(ControlTarget.Light(A), "Disko")).outcome)
        assertEquals(QuickOutcome.MISSING, controller.runQuickAction(QuickAction.ApplyScene(ControlTarget.Light(A), "Nope")).outcome)
        assertTrue(bench.events.isEmpty())

        val result = controller.runQuickAction(QuickAction.ApplyScene(ControlTarget.Light(A), "Ilta"))
        assertEquals(QuickOutcome.DONE, result.outcome)
        assertEquals(listOf("main open A", "main send A 0xf1"), bench.events)
    }

    @Test
    fun aQuickColourAndWhiteActionSendExpectedCommands() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        val colour = controller.runQuickAction(QuickAction.Colour(ControlTarget.Light(A), 255, 136, 0, 75))
        assertEquals(QuickOutcome.DONE, colour.outcome)
        val white = controller.runQuickAction(QuickAction.White(ControlTarget.Light(A), 60))
        assertEquals(QuickOutcome.DONE, white.outcome)

        assertEquals(listOf("main open A", "main send A 0xf1", "main send A 0xf1"), bench.events)
    }

    @Test
    fun liveColorStreamSendsBufferedUpdatesOnASingleLightAndStopsCleanly() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)
        val channel = kotlinx.coroutines.channels.Channel<QuickCommand.Colour>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val latencies = mutableListOf<Long>()

        val started = controller.startLiveColorStream(
            ControlTarget.Light(A),
            "Ääniohjaus",
            channel,
            onSent = { latencies += it },
        )
        assertEquals(true, started)

        channel.send(QuickCommand.Colour(255, 0, 0, 80))
        advanceUntilIdle()
        channel.send(QuickCommand.Colour(0, 255, 0, 60))
        channel.close()
        advanceUntilIdle()

        assertEquals(listOf("main open A", "main send A 0xf1", "main send A 0xf1"), bench.events)
        assertEquals(2, latencies.size)
        assertEquals(false, controller.state.busy)
    }

    @Test
    fun aStuckConnectionToOneLightDoesNotLockOtherLights() = runTest {
        val bench = Bench()
        bench.connectGates[A] = CompletableDeferred()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        runCurrent()
        assertTrue(controller.state.canSupersede)
        assertTrue(controller.state.isLockedFor(ControlTarget.Light(A)))
        assertFalse(controller.state.isLockedFor(ControlTarget.Light(B)))

        controller.send(ControlTarget.Light(B), QuickCommand.On)
        advanceUntilIdle()

        assertEquals(listOf("main open B", "main send B on"), bench.events)
        assertEquals(SentOutcome.ACKNOWLEDGED, controller.state.sent(ControlTarget.Light(B))?.outcome)
        assertNull(controller.state.sent(ControlTarget.Light(A)))
        assertTrue(controller.state.connecting.isEmpty())
        assertFalse(controller.state.busy)
    }

    @Test
    fun stoppingAStuckConnectionUnlocksTheApp() = runTest {
        val bench = Bench()
        bench.connectGates[A] = CompletableDeferred()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.On)
        runCurrent()
        assertTrue(controller.state.canSupersede)

        controller.stopProgram()
        advanceUntilIdle()

        assertFalse(controller.state.busy)
        assertTrue(controller.state.connecting.isEmpty())
        assertEquals("Yhdistäminen valoon $A pysäytettiin.", controller.state.status?.text)
    }

    @Test
    fun rgbWhiteAndWhiteLedHaveDistinctLabels() = runTest {
        val bench = Bench()
        val controller = bench.controller(this)

        controller.send(ControlTarget.Light(A), QuickCommand.Colour(255, 255, 255, 80))
        advanceUntilIdle()
        assertEquals("RGB-valkoinen 80 %", controller.state.sent(ControlTarget.Light(A))?.label)

        controller.send(ControlTarget.Light(A), QuickCommand.White(80))
        advanceUntilIdle()
        assertEquals("Valkoinen (LED) 80 %", controller.state.sent(ControlTarget.Light(A))?.label)
    }
}

