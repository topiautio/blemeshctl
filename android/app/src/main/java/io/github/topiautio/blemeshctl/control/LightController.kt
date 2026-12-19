package io.github.topiautio.blemeshctl.control

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.ble.BleMeshException
import io.github.topiautio.blemeshctl.ble.CommandOutcomeUnknownException
import io.github.topiautio.blemeshctl.ble.InitialConnectionException
import io.github.topiautio.blemeshctl.ble.MeshCredentials
import io.github.topiautio.blemeshctl.group.FailureKind
import io.github.topiautio.blemeshctl.group.GroupRunner
import io.github.topiautio.blemeshctl.group.MemberResult
import io.github.topiautio.blemeshctl.library.LibraryException
import io.github.topiautio.blemeshctl.library.LightGroup
import io.github.topiautio.blemeshctl.library.LightLibrary
import io.github.topiautio.blemeshctl.library.LightNames
import io.github.topiautio.blemeshctl.library.Scene
import io.github.topiautio.blemeshctl.protocol.AdvertisementInfo
import io.github.topiautio.blemeshctl.protocol.LightStatus
import io.github.topiautio.blemeshctl.protocol.LoginRejectedException
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.protocol.TelinkProtocolException
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.script.LightCommand
import io.github.topiautio.blemeshctl.script.ScriptException
import io.github.topiautio.blemeshctl.script.ScriptStep
import io.github.topiautio.blemeshctl.timer.LightRef
import io.github.topiautio.blemeshctl.timer.TextSource
import io.github.topiautio.blemeshctl.timer.TimerPlan
import io.github.topiautio.blemeshctl.timer.TimerRequest
import io.github.topiautio.blemeshctl.timer.TimerRunner
import io.github.topiautio.blemeshctl.timer.TimerSpec
import io.github.topiautio.blemeshctl.timer.TimerTarget
import io.github.topiautio.blemeshctl.timer.TimerTexts
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A command with fixed parameters: the on/off buttons, the colour wheel or the white button. */
sealed interface QuickCommand {
    data object On : QuickCommand

    data object Off : QuickCommand

    data class Colour(val red: Int, val green: Int, val blue: Int, val brightness: Int) : QuickCommand

    data class White(val brightness: Int) : QuickCommand
}

/**
 * Owns every Bluetooth connection, the light library and what runs on the lights.
 *
 * One controller serves all screens: they call its methods and redraw from [state] whenever a
 * listener fires. Every method must be called on [scope]'s thread, which is the main thread in
 * the app. Only one scan, command, script or scene runs at a time; the single-light connection
 * moves to whichever light was used last, and a group gets one connection per member.
 */
class LightController(
    private val scope: CoroutineScope,
    /** Settings the screens read and write directly. */
    val settings: ControlStore,
    private val library: LightLibrary,
    private val bluetooth: BluetoothAccess,
    private val scanner: LightScanner?,
    private val mainLink: LightLink?,
    private val newLink: (String) -> LightLink,
    private val timers: TimerGateway,
    private val texts: TextSource,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val timerTexts = TimerTexts(texts)
    private val listeners = mutableListOf<(ControlState) -> Unit>()

    /** Advertisement details seen this session, so lights connect without a scan. */
    private val lightInfo = HashMap<String, AdvertisementInfo>()

    /** Lights scanned or connected this session. */
    private val discovered = LinkedHashSet<String>()

    /** Lights in the latest scan. */
    private val seen = HashSet<String>()
    private val connecting = HashSet<String>()

    /** Lights whose last connection attempt failed. */
    private val unreachable = HashSet<String>()

    /** One link per group member, so a group keeps one connection per light. */
    private val groupLinks = LinkedHashMap<String, LightLink>()
    private val sent = LinkedHashMap<String, SentState>()
    private val reported = LinkedHashMap<String, ReportedState>()

    /** Signal strengths from advertisements; a connection from cached details carries none. */
    private val signals = LinkedHashMap<String, SignalReading>()
    private var lastError: ErrorRecord? = null

    /** Counts [record] calls, so a quick action can tell whether its command ran at all. */
    private var records = 0L
    private var lastUsed: String? = null
    private var operationJob: Job? = null
    private var programJob: Job? = null
    private var warmJob: Job? = null

    /** The user closed the connection, so it is not reopened until they send or scan again. */
    private var warmHeld = false
    private var scanning = false
    private var work: RunningWork? = null
    private var status: StatusMessage? = null
    private val stopObservingTimers: () -> Unit

    init {
        settings.lastLight()?.let { remembered ->
            val address = remembered.address.uppercase(Locale.ROOT)
            lastUsed = address
            remembered.info?.let { lightInfo[address] = it }
        }
        status = when {
            !bluetooth.hasAdapter -> StatusMessage("Tämä Android-laite ei tarjoa Bluetooth-sovitinta.", true)
            lastUsed != null -> StatusMessage(
                "Viimeksi käytetty valo ${displayName(lastUsed!!)} löytyi muistista. Yhteys avataan automaattisesti.",
                false,
            )
            else -> StatusMessage("Valmis. Anna Bluetooth-lupa ja skannaa valot ensimmäisellä käyttökerralla.", false)
        }
        stopObservingTimers = timers.observe { notifyChanged() }
    }

    val state: ControlState
        get() = ControlState(
            hasAdapter = bluetooth.hasAdapter,
            lights = knownLights(),
            groups = library.groups,
            scenes = library.scenes,
            lastUsed = lastUsed,
            connected = connectedAddresses(),
            connecting = connecting.toSet(),
            unreachable = unreachable.toSet(),
            seen = seen.toSet(),
            timerLocked = timers.lockedAddresses(),
            scanning = scanning,
            busy = busy,
            work = work,
            status = status,
            sent = sent.toMap(),
            reported = reported.toMap(),
            signals = signals.toMap(),
            lastError = lastError,
        )

    /** A scan, command, script or scene is running. */
    val busy: Boolean
        get() = operationJob?.isActive == true || programJob?.isActive == true

    fun addListener(listener: (ControlState) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (ControlState) -> Unit) {
        listeners -= listener
    }

    /** Tell the screens to redraw, for example after a connection closed by itself. */
    fun refresh() = notifyChanged()

    fun postStatus(text: String) {
        status = StatusMessage(text, false)
        notifyChanged()
    }

    fun showError(exception: Throwable) {
        val prefix = when (exception) {
            is CommandOutcomeUnknownException -> "Komennon lopputulos jäi epävarmaksi"
            is TelinkProtocolException -> "Telink-protokollavirhe"
            is ScriptException -> "Skriptivirhe"
            is LibraryException -> "Tallennus epäonnistui"
            is BleMeshException -> "Bluetooth-virhe"
            else -> "Virhe"
        }
        val text = if (exception is LoginRejectedException) {
            "Valo hylkäsi mesh-nimen tai salasanan. Tarkista ne Asetuksista."
        } else {
            "$prefix: ${exception.message ?: exception.javaClass.simpleName}"
        }
        status = StatusMessage(text, true)
        lastError = ErrorRecord(text, clock())
        notifyChanged()
    }

    fun displayName(address: String): String = library.displayName(address)

    /** The light's saved name, or null when it has none. */
    fun alias(address: String): String? = library.alias(address)

    fun displayName(target: ControlTarget): String = when (target) {
        is ControlTarget.Light -> displayName(target.address)
        is ControlTarget.Group -> target.name
    }

    fun infoFor(address: String): AdvertisementInfo? = lightInfo[address.uppercase(Locale.ROOT)]

    fun credentials(): MeshCredentials = MeshCredentials(settings.meshName, settings.password)

    // --- Connections ---------------------------------------------------------------------------

    /** The home screen became visible: reconnect the last used light, or scan on first use. */
    fun onScreenShown() {
        if (lastUsed != null || discovered.isNotEmpty()) {
            startWarmConnection()
            return
        }
        if (busy || scanner == null) return
        if (bluetooth.isReady()) scan()
    }

    /** A light's own screen opened: connect to it ahead of time so its first command is quick. */
    fun prepare(target: ControlTarget) {
        if (target !is ControlTarget.Light || busy) return
        val address = target.address.uppercase(Locale.ROOT)
        if (address in timers.lockedAddresses()) return
        if (lastUsed != address) {
            cancelWarmConnection()
            setLastUsed(address)
        }
        // The light accepts one connection, so a group's connection to it must go first.
        releaseGroupLinks(keep = groupLinks.keys - address)
        startWarmConnection()
    }

    fun scan() {
        val activeScanner = scanner ?: return
        if (busy || !readyOrExplain()) return
        warmHeld = false
        scanning = true
        startOperation(null, after = ::startWarmConnection) {
            try {
                postStatus("Skannataan yhteensopivia Telink-valoja 8 sekuntia…")
                val found = activeScanner.scan()
                seen.clear()
                for (info in found) {
                    learn(info, remember = false)
                    seen += info.address.uppercase(Locale.ROOT)
                }
                if (lastUsed == null) {
                    found.map { it.address.uppercase(Locale.ROOT) }.minOrNull()?.let(::setLastUsed)
                }
                val remembered = lastUsed
                postStatus(
                    when {
                        found.isNotEmpty() -> "Skannaus valmistui: löytyi ${found.size} yhteensopivaa valoa."
                        remembered != null ->
                            "Skannaus valmistui: valo ${displayName(remembered)} ei mainostanut juuri nyt. Se säilyy listalla."
                        else -> "Skannaus valmistui: yhteensopivia Telink-valoja ei löytynyt."
                    },
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                showError(exception)
            } finally {
                scanning = false
            }
        }
    }

    fun disconnect() {
        val link = mainLink ?: return
        if (busy) return
        cancelWarmConnection()
        warmHeld = true
        startOperation(null) {
            link.disconnect()
            releaseGroupLinks()
            postStatus("BLE-yhteys katkaistiin. Valon tilaa ei muutettu. Uusi yhteys avataan, kun lähetät seuraavan komennon.")
        }
    }

    // --- Commands, scripts and scenes ------------------------------------------------------------

    fun send(target: ControlTarget, command: QuickCommand) {
        val spec = describe(command)
        when (target) {
            is ControlTarget.Light -> sendToLight(target, spec)
            is ControlTarget.Group -> {
                val group = groupOrExplain(target) ?: return
                val program = listOf(LightCommand(1, spec.description, spec.opcode, spec.parameters))
                runGroup(program, "Komento '${spec.description}'", spec.label, spec.rgb, group, target)
            }
        }
    }

    /** Run an already validated script. */
    fun runScript(target: ControlTarget, program: List<ScriptStep>) = runProgram(target, program, ProgramTexts.script())

    /** Apply a stored scene, validating it again first. */
    fun applyScene(target: ControlTarget, scene: Scene) {
        val program = try {
            library.program(scene)
        } catch (exception: IllegalArgumentException) {
            showError(exception)
            return
        }
        runProgram(target, program, ProgramTexts.scene(scene.name))
    }

    fun stopProgram() {
        val running = programJob
        if (running != null) {
            running.cancel(CancellationException("stopped by user"))
            scope.launch {
                runCatching { mainLink?.disconnect() }
                groupLinks.values.toList().forEach { runCatching { it.disconnect() } }
                notifyChanged()
            }
            return
        }
        val connectingOp = operationJob?.takeIf { state.canSupersede } ?: return
        connectingOp.cancel(CancellationException("stopped by user"))
        notifyChanged()
    }

    private fun runProgram(target: ControlTarget, program: List<ScriptStep>, texts: ProgramTexts) {
        when (target) {
            is ControlTarget.Light -> runSingleProgram(target, program, texts)
            is ControlTarget.Group -> {
                val group = groupOrExplain(target) ?: return
                runGroup(program, texts.title, texts.label, null, group, target)
            }
        }
    }

    private fun sendToLight(target: ControlTarget.Light, command: CommandSpec) {
        val link = mainLink ?: return
        val address = target.address.uppercase(Locale.ROOT)
        if (!canStartFor(target) || !readyOrExplain()) return
        val previous = supersedeConnecting(target)
        val credentials = credentials()
        cancelWarmConnection()
        warmHeld = false
        releaseGroupLinks()
        val alreadyConnected = previous == null && link.connectedAddress?.uppercase(Locale.ROOT) == address
        if (!alreadyConnected) connecting += address
        startOperation(RunningWork(target, command.label, program = false)) {
            try {
                previous?.let { runCatching { it.join() } }
                postStatus("Avataan tarvittaessa yhteys ja lähetetään komento: ${command.description}…")
                val connectReceipt = if (alreadyConnected) {
                    null
                } else {
                    link.connect(address, lightInfo[address], credentials).also {
                        connecting -= address
                        notifyChanged()
                    }
                }
                val receipt = link.send(
                    address,
                    connectReceipt?.info ?: lightInfo[address],
                    credentials,
                    command.opcode,
                    command.parameters,
                )
                learn(receipt.info, remember = true)
                record(target, SentState(command.label, command.rgb, SentOutcome.ACKNOWLEDGED, 1, 1, clock()))
                val kind = connectionKind(
                    connectReceipt?.reusedConnection ?: receipt.reusedConnection,
                    connectReceipt?.connectedDirectlyFromCache ?: receipt.connectedDirectlyFromCache,
                )
                postStatus(
                    "Komento '${command.description}' kirjoitettiin valolle ${displayName(address)} ($kind). " +
                        "Fyysistä lopputilaa ei voida vahvistaa Androidin GATT-kuittauksesta.",
                )
            } catch (exception: CancellationException) {
                if (operationJob == coroutineContext[Job]) {
                    postStatus("Yhdistäminen valoon ${displayName(address)} pysäytettiin.")
                }
                throw exception
            } catch (exception: Exception) {
                if (exception is InitialConnectionException) unreachable += address
                record(target, SentState(command.label, command.rgb, outcomeOf(exception), 0, 1, clock()))
                showError(exception)
            } finally {
                connecting -= address
            }
        }
    }

    /**
     * Ask one light for its status and keep what it reports. Nothing that changes the light is
     * sent. A light that does not answer is recorded as unknown, never as a guessed state.
     */
    fun readStatus(target: ControlTarget.Light) {
        val link = mainLink ?: return
        val address = target.address.uppercase(Locale.ROOT)
        if (!canStartFor(target) || !readyOrExplain()) return
        if (address in timers.lockedAddresses()) {
            postStatus("Ajastin pitää valoa ${displayName(address)} varattuna, joten sen tilaa ei voi nyt lukea.")
            return
        }
        val previous = supersedeConnecting(target)
        val credentials = credentials()
        cancelWarmConnection()
        warmHeld = false
        releaseGroupLinks()
        val alreadyConnected = previous == null && link.connectedAddress?.uppercase(Locale.ROOT) == address
        if (!alreadyConnected) connecting += address
        startOperation(RunningWork(target, "Tilan luku", program = false)) {
            try {
                previous?.let { runCatching { it.join() } }
                postStatus("Kysytään valon ${displayName(address)} tilaa…")
                val connectReceipt = if (alreadyConnected) {
                    null
                } else {
                    link.connect(address, lightInfo[address], credentials).also {
                        connecting -= address
                        notifyChanged()
                    }
                }
                val reading = link.readStatus(address, connectReceipt?.info ?: lightInfo[address], credentials)
                learn(reading.info, remember = true)
                reported[address] = ReportedState(reading.status, clock())
                postStatus(
                    if (reading.status == null) {
                        "Valo ${displayName(address)} ei vastannut tilakyselyyn, joten sen tila on tuntematon."
                    } else {
                        "Valo ${displayName(address)} ilmoitti tilansa."
                    },
                )
            } catch (exception: CancellationException) {
                if (operationJob == coroutineContext[Job]) {
                    postStatus("Yhdistäminen valoon ${displayName(address)} pysäytettiin.")
                }
                throw exception
            } catch (exception: Exception) {
                if (exception is InitialConnectionException) unreachable += address
                showError(exception)
            } finally {
                connecting -= address
            }
        }
    }

    /** Run [program] on one light, waiting for it if it is not reachable yet. */
    private fun runSingleProgram(target: ControlTarget.Light, program: List<ScriptStep>, texts: ProgramTexts) {
        val link = mainLink ?: return
        val address = target.address.uppercase(Locale.ROOT)
        if (!canStartFor(target) || !readyOrExplain()) return
        val previous = supersedeConnecting(target)
        val credentials = credentials()
        cancelWarmConnection()
        warmHeld = false
        releaseGroupLinks()
        startProgram(RunningWork(target, texts.label, program = true)) {
            try {
                previous?.let { runCatching { it.join() } }
                postStatus("${texts.started} Ensimmäinen yhteys avataan tarvittaessa…")
                BleMeshScript.execute(
                    program,
                    sendCommand = { command ->
                        while (true) {
                            if (link.connectedAddress?.uppercase(Locale.ROOT) != address && connecting.add(address)) {
                                notifyChanged()
                            }
                            try {
                                val receipt = link.send(
                                    address,
                                    lightInfo[address],
                                    credentials,
                                    command.opcode,
                                    command.parameters,
                                )
                                connecting -= address
                                learn(receipt.info, remember = true)
                                if (command.report) {
                                    postStatus(
                                        "Rivi ${command.line}: ${command.description} kirjoitettiin valolle " +
                                            "${displayName(address)}. Fyysistä tilaa ei vahvistettu.",
                                    )
                                }
                                break
                            } catch (exception: InitialConnectionException) {
                                // Nothing was written yet, so waiting for the light is safe.
                                postStatus(
                                    "Odotetaan valoa ${displayName(address)}: ${exception.message}. " +
                                        "Pysäytä-painike lopettaa odotuksen.",
                                )
                                delay(RETRY_MILLIS)
                            }
                        }
                    },
                    wait = { step ->
                        if (step.report) postStatus("Rivi ${step.line}: odotetaan ${step.milliseconds} ms…")
                        delay(step.milliseconds)
                    },
                )
                record(target, SentState(texts.label, null, SentOutcome.ACKNOWLEDGED, 1, 1, clock()))
                postStatus(texts.finished)
            } catch (exception: CancellationException) {
                record(target, SentState(texts.label, null, SentOutcome.STOPPED, 0, 1, clock()))
                postStatus("${texts.stopped} ja BLE-yhteys katkaistaan.")
                throw exception
            } catch (exception: Exception) {
                record(target, SentState(texts.label, null, outcomeOf(exception), 0, 1, clock()))
                showError(exception)
            } finally {
                connecting -= address
            }
        }
    }

    /**
     * Run [program] once for every light in [group], fanning out each command.
     *
     * Each command is written to every member that is still responding before the next command
     * or wait. A member that fails is reported and skipped for the rest of the run; it is never
     * retried, because an interrupted write has an unknown outcome.
     */
    private fun runGroup(
        program: List<ScriptStep>,
        title: String,
        label: String,
        rgb: Int?,
        group: LightGroup,
        target: ControlTarget,
    ) {
        val main = mainLink ?: return
        if (!canStartFor(target) || !readyOrExplain()) return
        val previous = supersedeConnecting(target)
        val credentials = credentials()
        cancelWarmConnection()
        warmHeld = false
        startProgram(RunningWork(target, label, program = true)) {
            var runner: GroupRunner? = null
            try {
                previous?.let { runCatching { it.join() } }
                // Each member gets its own link; the single-light connection would duplicate one.
                main.disconnect()
                releaseGroupLinks(keep = group.members.toSet())
                locateGroupMembers(group)
                val groupRunner = GroupRunner(
                    group.members,
                    connect = { member ->
                        connecting += member
                        notifyChanged()
                        try {
                            val receipt = groupLink(member).connect(member, lightInfo[member], credentials)
                            learn(receipt.info, remember = false)
                        } finally {
                            connecting -= member
                            notifyChanged()
                        }
                    },
                    send = { member, command ->
                        groupLink(member).send(member, lightInfo[member], credentials, command.opcode, command.parameters)
                    },
                )
                runner = groupRunner
                var lastProgress = ""
                val results = groupRunner.run(
                    program,
                    wait = { step ->
                        if (step.report) postStatus("$lastProgress\nRivi ${step.line}: odotetaan ${step.milliseconds} ms…")
                        delay(step.milliseconds)
                    },
                    onConnecting = { member ->
                        postStatus("$title ryhmälle '${group.name}': yhdistetään valoon ${displayName(member)}…")
                    },
                    onMemberFailed = { result ->
                        if (result.failure == FailureKind.UNREACHABLE) unreachable += result.address
                        lastError = ErrorRecord(failureText(result).removePrefix("• "), clock())
                        postStatus("$lastProgress\n${failureText(result)}".trim())
                    },
                    onCommand = { command, snapshot ->
                        if (command.report) {
                            lastProgress = commandProgress(command, snapshot)
                            postStatus(lastProgress)
                        }
                    },
                )
                recordGroup(target, label, rgb, results, stopped = false)
                postStatus(groupSummary(title, group, results))
            } catch (exception: CancellationException) {
                runner?.let { recordGroup(target, label, rgb, it.snapshot, stopped = true) }
                postStatus("$title pysäytettiin ja ryhmän BLE-yhteydet katkaistaan.")
                throw exception
            } catch (exception: Exception) {
                showError(exception)
            }
        }
    }

    /**
     * Stream real-time RGB commands to one light or a group while holding connections open.
     *
     * Runs as a stoppable [RunningWork] program and consumes from a conflated channel so BLE link
     * latency drops intermediate frames instead of queuing a backlog.
     */
    fun startLiveColorStream(
        target: ControlTarget,
        title: String,
        commands: ReceiveChannel<QuickCommand.Colour>,
        onSent: (Long) -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ): Boolean {
        if (!canStartFor(target) || !readyOrExplain()) return false
        return when (target) {
            is ControlTarget.Light -> {
                val link = mainLink ?: return false
                val previous = supersedeConnecting(target)
                val address = target.address.uppercase(Locale.ROOT)
                val credentials = credentials()
                cancelWarmConnection()
                warmHeld = false
                releaseGroupLinks()
                startProgram(RunningWork(target, title, program = true)) {
                    var sentCount = 0
                    var lastRgb: Int? = null
                    var lastLabel = title
                    try {
                        previous?.let { runCatching { it.join() } }
                        postStatus("$title käynnistetään…")
                        for (cmd in commands) {
                            val t0 = clock()
                            val spec = describe(cmd)
                            if (link.connectedAddress?.uppercase(Locale.ROOT) != address && connecting.add(address)) {
                                notifyChanged()
                            }
                            val receipt = link.send(address, lightInfo[address], credentials, spec.opcode, spec.parameters)
                            connecting -= address
                            learn(receipt.info, remember = true)
                            sentCount++
                            lastRgb = spec.rgb
                            lastLabel = spec.label
                            record(target, SentState(spec.label, spec.rgb, SentOutcome.ACKNOWLEDGED, 1, 1, clock()))
                            onSent((clock() - t0).coerceAtLeast(0L))
                        }
                        if (sentCount > 0) {
                            postStatus("$title päättyi ($sentCount komentoa). Fyysistä tilaa ei vahvistettu.")
                        } else {
                            postStatus("$title päättyi.")
                        }
                    } catch (exception: CancellationException) {
                        record(target, SentState(lastLabel, lastRgb, SentOutcome.STOPPED, 0, 1, clock()))
                        postStatus("$title pysäytettiin ja BLE-yhteys katkaistaan.")
                        throw exception
                    } catch (exception: Exception) {
                        if (exception is InitialConnectionException) unreachable += address
                        record(target, SentState(lastLabel, lastRgb, outcomeOf(exception), 0, 1, clock()))
                        showError(exception)
                        onError(exception)
                    } finally {
                        connecting -= address
                    }
                }
                true
            }
            is ControlTarget.Group -> {
                val main = mainLink ?: return false
                val group = groupOrExplain(target) ?: return false
                val previous = supersedeConnecting(target)
                val credentials = credentials()
                cancelWarmConnection()
                warmHeld = false
                startProgram(RunningWork(target, title, program = true)) {
                    val activeMembers = LinkedHashSet<String>()
                    var sentCount = 0
                    var lastRgb: Int? = null
                    var lastLabel = title
                    try {
                        previous?.let { runCatching { it.join() } }
                        main.disconnect()
                        releaseGroupLinks(keep = group.members.toSet())
                        locateGroupMembers(group)
                        for (member in group.members) {
                            connecting += member
                            notifyChanged()
                            try {
                                val receipt = groupLink(member).connect(member, lightInfo[member], credentials)
                                learn(receipt.info, remember = false)
                                activeMembers += member
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                if (exception is InitialConnectionException) unreachable += member
                            } finally {
                                connecting -= member
                                notifyChanged()
                            }
                        }
                        if (activeMembers.isEmpty()) {
                            postStatus("Yhtäkään ryhmän '${group.name}' valoa ei saatu kiinni.")
                            return@startProgram
                        }
                        postStatus("$title käynnissä ryhmälle '${group.name}' (${activeMembers.size}/${group.members.size} valoa)…")
                        for (cmd in commands) {
                            val t0 = clock()
                            val spec = describe(cmd)
                            var acked = 0
                            val iterator = activeMembers.iterator()
                            while (iterator.hasNext()) {
                                val member = iterator.next()
                                try {
                                    groupLink(member).send(member, lightInfo[member], credentials, spec.opcode, spec.parameters)
                                    acked++
                                    record(ControlTarget.Light(member), SentState(spec.label, spec.rgb, SentOutcome.ACKNOWLEDGED, 1, 1, clock()))
                                } catch (exception: CancellationException) {
                                    throw exception
                                } catch (exception: Exception) {
                                    iterator.remove()
                                    runCatching { groupLink(member).disconnect() }
                                    record(ControlTarget.Light(member), SentState(spec.label, spec.rgb, outcomeOf(exception), 0, 1, clock()))
                                }
                            }
                            if (acked == 0) {
                                record(target, SentState(spec.label, spec.rgb, SentOutcome.FAILED, 0, group.members.size, clock()))
                                postStatus("$title katkesi: yhteys ryhmän '${group.name}' valoihin katkesi.")
                                break
                            }
                            sentCount++
                            lastRgb = spec.rgb
                            lastLabel = spec.label
                            val outcome = if (acked == group.members.size) SentOutcome.ACKNOWLEDGED else SentOutcome.PARTIAL
                            record(target, SentState(spec.label, spec.rgb, outcome, acked, group.members.size, clock()))
                            onSent((clock() - t0).coerceAtLeast(0L))
                        }
                        if (sentCount > 0) postStatus("$title päättyi ($sentCount päivitystä).")
                    } catch (exception: CancellationException) {
                        record(target, SentState(lastLabel, lastRgb, SentOutcome.STOPPED, 0, group.members.size, clock()))
                        postStatus("$title pysäytettiin ja ryhmän BLE-yhteydet katkaistaan.")
                        throw exception
                    } catch (exception: Exception) {
                        showError(exception)
                        onError(exception)
                    }
                }
                true
            }
        }
    }

    // --- Quick actions ---------------------------------------------------------------------------

    /** Suspend until no scan, command, script or scene is running. */
    suspend fun awaitIdle() {
        while (true) {
            val job = listOfNotNull(operationJob, programJob).firstOrNull { it.isActive } ?: return
            job.join()
        }
    }

    /**
     * Run a quick-settings tile's or widget's [action] to its end and say how it went.
     *
     * Work already running is never interrupted: the action is refused as busy instead. A scene
     * must end by itself, since nobody watches a tile's run. Only a toggle reads the light, and
     * its result carries what the light reported after the command, never what was sent.
     */
    suspend fun runQuickAction(action: QuickAction): QuickResult {
        if (busy) return quickResult(QuickOutcome.BUSY, detail = null)
        if (!bluetooth.isReady()) return quickResult(QuickOutcome.NOT_READY, detail = null)
        val addresses = when (val target = action.target) {
            is ControlTarget.Light -> setOf(target.address.uppercase(Locale.ROOT))
            is ControlTarget.Group -> library.group(target.name)?.members?.toSet()
                ?: return quickResult(QuickOutcome.MISSING, detail = null)
        }
        val locked = timers.lockedAddresses()
        if (addresses.any { it in locked }) return quickResult(QuickOutcome.TIMER, detail = null)
        return when (action) {
            is QuickAction.Toggle -> quickToggle(action.target)
            is QuickAction.Power -> {
                val before = records
                send(action.target, if (action.on) QuickCommand.On else QuickCommand.Off)
                awaitIdle()
                sentResult(action.target, before)
            }
            is QuickAction.Colour -> {
                val before = records
                send(action.target, QuickCommand.Colour(action.red, action.green, action.blue, action.brightness))
                awaitIdle()
                sentResult(action.target, before)
            }
            is QuickAction.White -> {
                val before = records
                send(action.target, QuickCommand.White(action.brightness))
                awaitIdle()
                sentResult(action.target, before)
            }
            is QuickAction.ApplyScene -> {
                val scene = library.scene(action.scene) ?: return quickResult(QuickOutcome.MISSING, detail = null)
                val program = runCatching { library.program(scene) }.getOrNull()
                if (program == null || TimerRunner.countCommands(program) == null) {
                    return quickResult(QuickOutcome.MISSING, detail = null)
                }
                val before = records
                runProgram(action.target, program, ProgramTexts.scene(scene.name))
                awaitIdle()
                sentResult(action.target, before)
            }
        }
    }

    private suspend fun quickToggle(target: ControlTarget.Light): QuickResult {
        val address = target.address.uppercase(Locale.ROOT)
        reported.remove(address)
        readStatus(target)
        awaitIdle()
        // No report at all means the read itself failed; its error is in the status.
        val before = reported[address] ?: return quickResult(QuickOutcome.FAILED)
        val current = before.status ?: return quickResult(QuickOutcome.STATE_UNKNOWN)
        val recorded = records
        send(target, if (current.isOn) QuickCommand.Off else QuickCommand.On)
        awaitIdle()
        val written = sentResult(target, recorded)
        if (written.outcome != QuickOutcome.DONE) return written
        // Give the light a moment to apply the command before asking again.
        delay(QUICK_CONFIRM_DELAY_MILLIS)
        readStatus(target)
        awaitIdle()
        return quickResult(QuickOutcome.DONE, reported = reported[address]?.status)
    }

    private fun sentResult(target: ControlTarget, recordsBefore: Long): QuickResult {
        val state = sent[target.key]
        if (records == recordsBefore || state == null) return quickResult(QuickOutcome.FAILED)
        return quickResult(
            when (state.outcome) {
                SentOutcome.ACKNOWLEDGED -> QuickOutcome.DONE
                SentOutcome.PARTIAL -> QuickOutcome.PARTIAL
                else -> QuickOutcome.FAILED
            },
        )
    }

    private fun quickResult(outcome: QuickOutcome, reported: LightStatus? = null, detail: String? = status?.text) =
        QuickResult(outcome, reported, detail, clock())

    // --- Timers ----------------------------------------------------------------------------------

    /**
     * Hand a validated timer to the timer service, after letting go of the target's connections.
     *
     * Returns false when nothing was handed over; the reason is in the status.
     */
    fun scheduleTimer(target: ControlTarget, plan: TimerPlan): Boolean {
        if (busy) {
            postStatus(texts.get(R.string.timer_busy))
            return false
        }
        val timerTarget = when (target) {
            is ControlTarget.Light -> {
                val address = target.address.uppercase(Locale.ROOT)
                TimerTarget(displayName(address), listOf(lightRef(address)), false)
            }
            is ControlTarget.Group -> {
                val group = groupOrExplain(target) ?: return false
                TimerTarget(texts.get(R.string.timer_target_group, group.name), group.members.map(::lightRef), true)
            }
        }
        if (!readyOrExplain()) return false

        val request = TimerRequest(
            description = timerTexts.describe(plan.summary),
            target = timerTarget.label,
            fireAtMillis = plan.fireAtMillis,
            programText = plan.programText,
        )
        val spec = TimerSpec(request, timerTarget, credentials())
        cancelWarmConnection()
        startOperation(null) {
            // The light accepts one connection, so release ours before the service takes over.
            releaseLights(timerTarget.addresses)
            try {
                timers.schedule(spec)
                postStatus(
                    texts.get(
                        R.string.timer_scheduled_status,
                        request.description,
                        timerTarget.label,
                        timerTexts.clock(plan.fireAtMillis),
                    ),
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                postStatus(texts.get(R.string.timer_start_failed, exception.message ?: exception.javaClass.simpleName))
            }
        }
        return true
    }

    /**
     * Let go of connections to lights that a queued or running timer needs, as [scheduleTimer]
     * does; for timers handed over elsewhere, such as an automation. Nothing happens while a
     * command or script runs: it keeps its connection.
     */
    fun releaseTimerLights() {
        if (busy) return
        val locked = timers.lockedAddresses()
        if (locked.isEmpty()) return
        val warm = lastUsed?.let { it in locked } == true
        val connected = connectedAddresses().any { it in locked }
        if (!warm && !connected) return
        if (warm) cancelWarmConnection()
        // Read before the links go, so the status names what was let go.
        val released = (listOfNotNull(lastUsed) + connectedAddresses()).distinct().filter { it in locked }
        startOperation(null) {
            releaseLights(locked)
            // The last status may still promise an open connection.
            postStatus(texts.get(R.string.automation_released_light, released.joinToString { displayName(it) }))
        }
    }

    private suspend fun releaseLights(locked: Set<String>) {
        val main = mainLink
        if (main != null && main.connectedAddress?.uppercase(Locale.ROOT)?.let { it in locked } == true) {
            main.disconnect()
        }
        releaseGroupLinks(keep = groupLinks.keys.filter { it !in locked }.toSet())
    }

    // --- Library -----------------------------------------------------------------------------------

    /** Name or rename a light, or remove its name when [alias] is blank; returns the status text. */
    fun renameLight(address: String, alias: String?) {
        val normalized = address.uppercase(Locale.ROOT)
        library.setAlias(normalized, alias)
        postStatus(
            library.alias(normalized)
                ?.let { "Valo $normalized on nyt '$it'. Valolle ei lähetetty mitään." }
                ?: "Valon $normalized nimi poistettiin. Valolle ei lähetetty mitään.",
        )
    }

    /** Lights a group may contain: named lights, group members, and lights seen this session. */
    fun groupCandidates(): List<String> =
        (library.knownAddresses.map { it.uppercase(Locale.ROOT) } + discovered + lightInfo.keys + listOfNotNull(lastUsed))
            .distinct()
            .sortedWith(compareBy({ library.alias(it) == null }, { LightNames.key(displayName(it)) }))

    fun saveGroup(name: String, members: List<String>, replacing: String?): LightGroup {
        val group = library.saveGroup(name, members, discoveredAddresses = groupCandidates().toSet(), replacing = replacing)
        postStatus(
            "Ryhmä '${group.name}' tallennettiin: ${group.members.joinToString { displayName(it) }}. " +
                "Valoihin ei lähetetty mitään.",
        )
        return group
    }

    fun deleteGroup(name: String) {
        val group = library.group(name) ?: return
        library.deleteGroup(group.name)
        if (!busy) releaseGroupLinks()
        postStatus("Ryhmä '${group.name}' poistettiin. Valot ja niiden nimet säilyvät; valoihin ei lähetetty mitään.")
    }

    fun scene(name: String): Scene? = library.scene(name)

    fun saveScene(name: String, script: String): Scene {
        val scene = library.saveScene(name, script)
        postStatus("Kohtaus '${scene.name}' tallennettiin. Sitä ei ole vielä ajettu.")
        return scene
    }

    fun renameScene(oldName: String, newName: String): Scene {
        val scene = library.renameScene(oldName, newName)
        postStatus("Kohtaus '$oldName' on nyt '${scene.name}'.")
        return scene
    }

    fun deleteScene(name: String) {
        library.deleteScene(name)
        postStatus("Kohtaus '$name' poistettiin.")
    }

    /** Close every connection and stop all work; the app's last screen has closed. */
    fun shutdown() {
        stopObservingTimers()
        listeners.clear()
        operationJob?.cancel()
        programJob?.cancel()
        warmJob?.cancel()
        mainLink?.shutdown()
        releaseGroupLinks()
    }

    // --- Internals -----------------------------------------------------------------------------------

    private fun startWarmConnection() {
        val address = lastUsed ?: return
        val link = mainLink ?: return
        if (warmHeld || warmJob?.isActive == true || busy || !scope.isActive) return
        if (link.connectedAddress?.uppercase(Locale.ROOT) == address || address in groupLinks) return
        if (address in timers.lockedAddresses()) return
        if (!bluetooth.isReady()) return

        val credentials = credentials()
        connecting += address
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                postStatus("Yhdistetään valoon ${displayName(address)} valmiiksi… Ohjaimet ovat jo käytettävissä.")
                val receipt = link.connect(address, lightInfo[address], credentials)
                learn(receipt.info, remember = true)
                val kind = connectionKind(receipt.reusedConnection, receipt.connectedDirectlyFromCache)
                postStatus("Valo ${displayName(address)} on valmiina ($kind). Seuraava komento lähtee heti.")
            } catch (exception: CancellationException) {
                // A command or script replaced the warm connection on purpose.
                throw exception
            } catch (exception: Exception) {
                if (exception is InitialConnectionException) unreachable += address
                showError(exception)
            } finally {
                connecting -= address
                if (warmJob == coroutineContext[Job]) warmJob = null
                notifyChanged()
            }
        }
        warmJob = job
        job.start()
        notifyChanged()
    }

    private fun cancelWarmConnection() {
        val job = warmJob ?: return
        warmJob = null
        job.cancel()
        lastUsed?.let { connecting -= it }
    }

    private fun canStartFor(target: ControlTarget): Boolean = !state.isLockedFor(target)

    /**
     * Cancel a pending single-light connection attempt for another target so it does not lock out
     * other lights while waiting for an unreachable device.
     */
    private fun supersedeConnecting(target: ControlTarget): Job? {
        if (!state.canSupersede || work?.target == target) return null
        val previous = operationJob ?: return null
        operationJob = null
        work = null
        connecting.clear()
        previous.cancel(CancellationException("superseded"))
        return previous
    }

    /**
     * Start a scan, command, disconnect or timer hand-over; [busy] stays true until [block] ends.
     *
     * [after] runs once the operation no longer counts as busy.
     */
    private fun startOperation(
        running: RunningWork?,
        after: (() -> Unit)? = null,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (operationJob == coroutineContext[Job]) {
                    operationJob = null
                    if (running != null) work = null
                }
                notifyChanged()
                after?.invoke()
            }
        }
        operationJob = job
        if (running != null) work = running
        // Started before listeners hear of it, so they see it as busy.
        job.start()
        notifyChanged()
    }

    /** Start a script, scene or group run, which [stopProgram] can cancel. */
    private fun startProgram(running: RunningWork, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (programJob == coroutineContext[Job]) {
                    programJob = null
                    work = null
                }
                notifyChanged()
            }
        }
        programJob = job
        work = running
        job.start()
        notifyChanged()
    }

    private fun notifyChanged() {
        if (listeners.isEmpty()) return
        val snapshot = state
        listeners.toList().forEach { it(snapshot) }
    }

    private fun readyOrExplain(): Boolean {
        if (bluetooth.isReady()) return true
        postStatus("Bluetooth ei ole käytettävissä. Anna Bluetooth-lupa ja kytke Bluetooth päälle.")
        return false
    }

    private fun groupOrExplain(target: ControlTarget.Group): LightGroup? =
        library.group(target.name) ?: null.also { postStatus("Ryhmää '${target.name}' ei ole enää.") }

    private fun learn(info: AdvertisementInfo, remember: Boolean) {
        val address = info.address.uppercase(Locale.ROOT)
        lightInfo[address] = info
        info.rssi?.let { signals[address] = SignalReading(it, clock()) }
        discovered += address
        unreachable -= address
        if (remember) setLastUsed(address)
    }

    private fun setLastUsed(address: String) {
        lastUsed = address
        settings.rememberLight(address, lightInfo[address])
    }

    private fun record(target: ControlTarget, state: SentState) {
        records++
        sent[target.key] = state
        // A later command may have changed the light, so its earlier report no longer holds.
        if (target is ControlTarget.Light) reported.remove(target.address.uppercase(Locale.ROOT))
    }

    private fun recordGroup(
        target: ControlTarget,
        label: String,
        rgb: Int?,
        results: List<MemberResult>,
        stopped: Boolean,
    ) {
        val now = clock()
        val acknowledged = results.count { !it.failed && it.commandsWritten > 0 }
        val outcome = when {
            stopped -> SentOutcome.STOPPED
            acknowledged == results.size -> SentOutcome.ACKNOWLEDGED
            acknowledged > 0 -> SentOutcome.PARTIAL
            results.any { it.failure == FailureKind.UNCERTAIN } -> SentOutcome.UNCERTAIN
            else -> SentOutcome.FAILED
        }
        record(target, SentState(label, rgb, outcome, acknowledged, results.size, now))
        for (result in results) {
            val memberOutcome = when {
                stopped -> SentOutcome.STOPPED
                !result.failed && result.commandsWritten > 0 -> SentOutcome.ACKNOWLEDGED
                result.failure == FailureKind.UNCERTAIN -> SentOutcome.UNCERTAIN
                else -> SentOutcome.FAILED
            }
            val acked = if (memberOutcome == SentOutcome.ACKNOWLEDGED) 1 else 0
            record(ControlTarget.Light(result.address), SentState(label, rgb, memberOutcome, acked, 1, now))
        }
    }

    private fun outcomeOf(exception: Exception): SentOutcome =
        if (exception is CommandOutcomeUnknownException) SentOutcome.UNCERTAIN else SentOutcome.FAILED

    /**
     * Find several uncached members with one shared scan.
     *
     * Android silently stops scans started more than about five times in 30 seconds, so many
     * members must not each start their own.
     */
    private suspend fun locateGroupMembers(group: LightGroup) {
        val missing = group.members.filter { lightInfo[it] == null }
        val activeScanner = scanner ?: return
        if (missing.size <= MAX_INDIVIDUAL_MEMBER_SCANS) return
        postStatus("Etsitään ryhmän '${group.name}' ${missing.size} valoa yhdellä 8 sekunnin skannauksella…")
        try {
            activeScanner.scan().forEach { learn(it, remember = false) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            // Members still missing then scan for themselves while connecting.
        }
    }

    private fun groupLink(address: String): LightLink = groupLinks.getOrPut(address) { newLink(address) }

    /** Close group connections, except those to [keep]. */
    private fun releaseGroupLinks(keep: Set<String> = emptySet()) {
        val released = groupLinks.keys.filter { it !in keep }
        for (address in released) {
            groupLinks.remove(address)?.shutdown()
        }
    }

    private fun lightRef(address: String): LightRef = LightRef(address, displayName(address), lightInfo[address])

    private fun knownLights(): List<KnownLight> {
        val addresses = LinkedHashSet<String>()
        library.knownAddresses.forEach { addresses += it.uppercase(Locale.ROOT) }
        addresses += discovered
        lastUsed?.let { addresses += it }
        return addresses
            .map { KnownLight(it, library.alias(it), lightInfo[it]) }
            .sortedWith(compareBy({ it.alias == null }, { LightNames.key(it.alias ?: it.address) }))
    }

    private fun connectedAddresses(): Set<String> = buildSet {
        mainLink?.connectedAddress?.let { add(it.uppercase(Locale.ROOT)) }
        groupLinks.forEach { (address, link) -> if (link.connectedAddress != null) add(address) }
    }

    private fun connectionKind(reusedConnection: Boolean, connectedDirectlyFromCache: Boolean): String = when {
        reusedConnection -> "avoin yhteys"
        connectedDirectlyFromCache -> "suora muistiyhteys"
        else -> "uusi skannattu yhteys"
    }

    private fun commandProgress(command: LightCommand, snapshot: List<MemberResult>): String {
        val written = snapshot.filter { !it.failed }
        return "Rivi ${command.line}: ${command.description} kirjoitettiin ${written.size}/${snapshot.size} " +
            "valolle (${written.joinToString { displayName(it.address) }.ifEmpty { "ei yhdellekään" }}). " +
            "Fyysistä tilaa ei vahvistettu."
    }

    private fun failureText(result: MemberResult): String {
        val name = displayName(result.address)
        val where = result.failedLine?.let { "rivillä $it" } ?: "yhdistettäessä"
        val reason = when (result.failure) {
            FailureKind.UNREACHABLE -> "ei tavoitettu $where"
            FailureKind.UNCERTAIN -> "lopputulos epävarma $where"
            else -> "virhe $where"
        }
        val before = if (result.commandsWritten > 0) " (aiemmin kirjoitettu ${result.commandsWritten} komentoa)" else ""
        val message = result.error?.message ?: result.error?.javaClass?.simpleName ?: ""
        return "• $name: $reason$before: $message. Valolle ei lähetetä enempää komentoja."
    }

    private fun groupSummary(title: String, group: LightGroup, results: List<MemberResult>): String = buildString {
        val written = results.filter { !it.failed && it.commandsWritten > 0 }
        val failed = results.filter { it.failed }
        append("$title ryhmälle '${group.name}' päättyi.")
        if (written.isEmpty()) {
            append("\nYksikään ryhmän valo ei kuitannut komentoja.")
        } else {
            append("\nKirjoitettu ${written.size}/${results.size} valolle: ")
            append(written.joinToString { "${displayName(it.address)} (${it.commandsWritten} komentoa)" })
            append(". Fyysistä tilaa ei vahvistettu.")
        }
        if (failed.isNotEmpty()) {
            append("\nEpäonnistui:")
            failed.forEach { append("\n").append(failureText(it)) }
        }
    }

    private class CommandSpec(
        val opcode: Int,
        val parameters: ByteArray,
        val description: String,
        val label: String,
        val rgb: Int?,
    )

    private fun describe(command: QuickCommand): CommandSpec = when (command) {
        QuickCommand.On -> CommandSpec(TelinkProtocol.COMMAND_ON_OFF, TelinkProtocol.onParameters(), "päälle", "Päälle", null)
        QuickCommand.Off -> CommandSpec(TelinkProtocol.COMMAND_ON_OFF, TelinkProtocol.offParameters(), "pois", "Pois", null)
        is QuickCommand.Colour -> {
            val isRgbWhite = command.red == 255 && command.green == 255 && command.blue == 255
            CommandSpec(
                TelinkProtocol.COMMAND_RGB,
                TelinkProtocol.rgbParameters(command.red, command.green, command.blue, command.brightness),
                "RGB-väri #${hex(command.red)}${hex(command.green)}${hex(command.blue)}, kirkkaus ${command.brightness} %",
                if (isRgbWhite) "RGB-valkoinen ${command.brightness} %" else "Väri ${command.brightness} %",
                (command.red shl 16) or (command.green shl 8) or command.blue,
            )
        }
        is QuickCommand.White -> CommandSpec(
            TelinkProtocol.COMMAND_WHITE,
            TelinkProtocol.whiteParameters(command.brightness),
            "valkoinen (LED), kirkkaus ${command.brightness} %",
            "Valkoinen (LED) ${command.brightness} %",
            WHITE_SWATCH,
        )
    }

    private class ProgramTexts(
        val label: String,
        val title: String,
        val started: String,
        val finished: String,
        val stopped: String,
    ) {
        companion object {
            fun script() = ProgramTexts(
                label = "Skripti",
                title = "Skripti",
                started = "Skripti käynnissä.",
                finished = "Skripti valmistui.",
                stopped = "Skripti pysäytettiin",
            )

            fun scene(name: String) = ProgramTexts(
                label = "Kohtaus '$name'",
                title = "Kohtaus '$name'",
                started = "Kohtaus '$name' käynnissä.",
                finished = "Kohtauksen '$name' komennot kirjoitettiin. Fyysistä tilaa ei vahvistettu.",
                stopped = "Kohtaus '$name' pysäytettiin",
            )
        }
    }

    private companion object {
        /** Up to this many uncached group members may each scan for themselves. */
        const val MAX_INDIVIDUAL_MEMBER_SCANS = 3
        const val RETRY_MILLIS = 1_000L

        /** Pause between a toggle's command and the read that checks it. */
        const val QUICK_CONFIRM_DELAY_MILLIS = 500L
        const val WHITE_SWATCH = 0xFFFFFF

        fun hex(value: Int): String = value.toString(16).padStart(2, '0').lowercase(Locale.ROOT)
    }
}
