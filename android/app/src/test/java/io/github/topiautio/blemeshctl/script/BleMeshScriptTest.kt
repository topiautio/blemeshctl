package io.github.topiautio.blemeshctl.script

import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// Unit tests run from the app module directory.
private val appAssets = File("src/main/assets")
private val cliExamples = File("../../examples")

class ScriptParserTests {
    @Test
    fun bundledAndCliRgbCycleAreValidEndlessLoops() {
        for (file in listOf(File(appAssets, "rgb-cycle.blemesh"), File(cliExamples, "rgb-cycle.blemesh"))) {
            val program = BleMeshScript.parse(file.readText(), file.name)

            assertEquals(2, program.size)
            assertArrayEquals(TelinkProtocol.onParameters(), (program[0] as LightCommand).parameters)
            val loop = program[1] as LoopStep
            assertNull(loop.count)
            assertEquals(
                listOf(
                    TelinkProtocol.rgbParameters(255, 0, 0, 100).toList(),
                    TelinkProtocol.rgbParameters(0, 255, 0, 100).toList(),
                    TelinkProtocol.rgbParameters(0, 0, 255, 100).toList(),
                ),
                loop.body.filterIsInstance<LightCommand>().map { it.parameters.toList() },
            )
            assertEquals(listOf(1000L, 1000L, 1000L), loop.body.filterIsInstance<WaitStep>().map { it.milliseconds })
        }
    }

    @Test
    fun bundledAndCliRainbowAreSaturatedAndContainNoWhite() {
        for (file in listOf(File(appAssets, "rainbow.blemesh"), File(cliExamples, "rainbow.blemesh"))) {
            val program = BleMeshScript.parse(file.readText(), file.name)

            assertEquals(2, program.size)
            val loop = program[1] as LoopStep
            assertEquals(1, loop.body.size)
            assertEquals(100L, (loop.body.single() as RainbowStep).milliseconds)
        }

        val colors = BleMeshScript.rainbowColors
        assertEquals(1530, colors.size)
        assertEquals(1530, colors.toSet().size)
        assertEquals(Triple(255, 0, 0), colors.first())
        assertEquals(Triple(255, 0, 1), colors.last())
        assertTrue(colors.all { (red, green, blue) -> maxOf(red, green, blue) == 255 && minOf(red, green, blue) == 0 })
        assertFalse(Triple(255, 255, 255) in colors)
    }

    @Test
    fun acceptsCommentsCrlfHashColoursAndFiniteRepeat() {
        val program = BleMeshScript.parse(
            "# A comment\r\non\r\nrepeat 2:\r\n  color #00ff00 65\r\n  wait 250ms",
            "scene.blemesh",
        )

        assertEquals(2, program.size)
        val repeat = program[1] as LoopStep
        assertEquals(2, repeat.count)
        assertArrayEquals(TelinkProtocol.rgbParameters(0, 255, 0, 65), (repeat.body[0] as LightCommand).parameters)
        assertEquals(WaitStep(5, 250), repeat.body[1])
    }

    @Test
    fun roundsFractionalMillisecondsUp() {
        val program = BleMeshScript.parse("on\nwait 0.0001s\nwait 1.5ms\nwait 2m", "durations.blemesh")

        assertEquals(listOf(1L, 2L, 120_000L), program.filterIsInstance<WaitStep>().map { it.milliseconds })
    }

    @Test
    fun whiteTakesAnOptionalBrightnessAndIgnoresAnOldTemperature() {
        // The same cases as tests/test_script.py.
        val cases = mapOf(
            "white" to ("white, brightness 100" to "6400000000ff0000"),
            "white 60" to ("white, brightness 60" to "3c00000000ff0000"),
            "white 2700K" to ("white, brightness 100" to "6400000000ff0000"),
            "white 5000k 60" to ("white, brightness 60" to "3c00000000ff0000"),
            "white 99999999999K 1" to ("white, brightness 1" to "0100000000ff0000"),
        )
        for ((text, expected) in cases) {
            val command = BleMeshScript.parse(text, "white.blemesh").single() as LightCommand
            assertEquals(text, TelinkProtocol.COMMAND_WHITE, command.opcode)
            assertEquals(text, expected.first, command.description)
            assertEquals(text, expected.second, command.parameters.joinToString("") { "%02x".format(it) })
        }
    }

    @Test
    fun rejectsInvalidScriptsWithASourceLine() {
        val cases = mapOf(
            "color ff0000\nunknown" to "unknown instruction",
            "color ff0000\n  wait 1s" to "unexpected indentation",
            "loop:\n  color ff0000" to "endless loop needs at least one wait",
            "repeat 0:\n  color ff0000" to "repeat count must be a positive integer",
            "color gg0000" to "only hexadecimal digits",
            "wait 0" to "wait must be a positive, finite duration",
            "rainbow 0" to "wait must be a positive, finite duration",
            "on\n\tcolor ff0000" to "tabs are not supported",
            "color ff0000 101" to "brightness must be from 1 through 100",
            "loop\n  on" to "loop blocks must be written as 'loop:'",
            "wait 1s" to "script contains no light commands",
            "# only a comment" to "script contains no instructions",
            "white 60 2700K" to "white takes an optional brightness",
            "white 2700K 60 1" to "white takes an optional brightness",
            "white 27O0K" to "whole kelvin",
            "white K" to "whole kelvin",
            "white 4600K 0" to "brightness must be from 1 through 100",
            "white bright" to "brightness must be an integer",
        )
        for ((text, expected) in cases) {
            val error = assertThrows(ScriptException::class.java) { BleMeshScript.parse(text, "bad.blemesh") }
            val message = error.message.orEmpty()
            assertTrue("'$message' should name the source", Regex("^bad\\.blemesh(:\\d+)?: ").containsMatchIn(message))
            assertTrue("'$message' should contain '$expected'", expected in message)
        }
    }
}

class ScriptLineTests {
    @Test
    fun readsOneLineWithTheRulesOfAWholeScript() {
        assertEquals(ScriptLine.Header(3), BleMeshScript.parseLine("repeat 3:", "x", 1))
        assertEquals(ScriptLine.Header(null), BleMeshScript.parseLine("  loop:", "x", 1))
        val colour = BleMeshScript.parseLine("color ff8800 40  ", "x", 7) as ScriptLine.Instruction
        assertEquals(parametersOf("color ff8800 40"), (colour.step as LightCommand).parameters.toList())
        assertEquals(7, colour.step.line)

        val error = assertThrows(ScriptException::class.java) { BleMeshScript.parseLine("colour ff0000", "editor.blemesh", 4) }
        assertEquals("editor.blemesh:4: unknown instruction 'colour'", error.message)
        assertEquals(4, error.line)
    }

    @Test
    fun errorsNameTheirLine() {
        assertEquals(3, assertThrows(ScriptException::class.java) { BleMeshScript.parse("on\n\nbad") }.line)
        assertEquals(1, assertThrows(ScriptException::class.java) { BleMeshScript.parse("loop:\n  on") }.line)
        // Some errors are about the whole script, not one line.
        assertNull(assertThrows(ScriptException::class.java) { BleMeshScript.parse("wait 1s") }.line)
    }

    @Test
    fun readsDurationsOnTheirOwn() {
        assertEquals(250L, BleMeshScript.durationMillis("250ms"))
        assertEquals(1500L, BleMeshScript.durationMillis(" 1.5s "))
        assertEquals(120_000L, BleMeshScript.durationMillis("2m"))
        assertEquals(1000L, BleMeshScript.durationMillis("1"))
        for (bad in listOf("", "0", "-1s", "soon", "1h", "NaNs", "Infinitym")) assertNull(bad, BleMeshScript.durationMillis(bad))
    }

    private fun parametersOf(text: String): List<Byte> = (BleMeshScript.parse(text).single() as LightCommand).parameters.toList()
}

class ScriptExecutorTests {
    @Test
    fun rainbowVisitsEverySaturatedHue() = runTest {
        val program = BleMeshScript.parse("rainbow 100ms", "rainbow.blemesh")
        val sent = mutableListOf<LightCommand>()
        val waited = mutableListOf<WaitStep>()

        BleMeshScript.execute(program, sendCommand = { sent += it }, wait = { waited += it })

        assertEquals(1530, sent.size)
        assertEquals(
            BleMeshScript.rainbowColors.map { (red, green, blue) ->
                TelinkProtocol.rgbParameters(red, green, blue, 100).toList()
            },
            sent.map { it.parameters.toList() },
        )
        assertEquals("rainbow colour rgb #ff0000", sent.first().description)
        assertTrue(sent.first().report)
        assertTrue(sent.drop(1).none { it.report })
        assertEquals(List(1530) { WaitStep(1, 100, report = false) }, waited)
    }

    @Test
    fun finiteRepeatRunsInOrder() = runTest {
        val program = BleMeshScript.parse("repeat 2:\n  color ff0000\n  wait 0.25\n  color 0000ff", "repeat.blemesh")
        val sent = mutableListOf<List<Byte>>()
        val waited = mutableListOf<Long>()

        BleMeshScript.execute(
            program,
            sendCommand = { sent += it.parameters.toList() },
            wait = { waited += it.milliseconds },
        )

        val red = TelinkProtocol.rgbParameters(255, 0, 0, 100).toList()
        val blue = TelinkProtocol.rgbParameters(0, 0, 255, 100).toList()
        assertEquals(listOf(red, blue, red, blue), sent)
        assertEquals(listOf(250L, 250L), waited)
    }

    @Test
    fun doesNotRetryAfterASendFailure() = runTest {
        val program = BleMeshScript.parse("color ff0000\nwait 1s\ncolor 0000ff", "failure.blemesh")
        val sent = mutableListOf<List<Byte>>()

        val error = runCatching {
            BleMeshScript.execute(
                program,
                sendCommand = {
                    sent += it.parameters.toList()
                    throw IllegalStateException("connection dropped")
                },
                wait = { fail("unexpected wait: $it") },
            )
        }.exceptionOrNull()

        assertEquals("connection dropped", error?.message)
        assertEquals(listOf(TelinkProtocol.rgbParameters(255, 0, 0, 100).toList()), sent)
    }
}

class ExtendedScriptTests {
    @Test
    fun allShippedAndAssetExamplesParseAndRunWithMaxRuntime() = runTest {
        val dirs = listOf(File(appAssets.path), File(cliExamples.path))
        val files = dirs.flatMap { it.listFiles { f -> f.extension == "blemesh" }.orEmpty().toList() }
        assertTrue(files.size >= 14)
        for (file in files) {
            val program = BleMeshScript.parse(file.readText(), file.name)
            var now = 0L
            val sent = mutableListOf<LightCommand>()
            val rng = ScriptRandom(42L)
            BleMeshScript.execute(
                program,
                sendCommand = { sent += it },
                wait = { now += it.milliseconds },
                randomInt = rng::nextInt,
                monotonicMillis = { now },
                maxRuntimeMillis = 2000L,
            )
            assertTrue("${file.name} should send at least one command", sent.isNotEmpty())
        }
    }

    @Test
    fun variablesAndArithmeticMatchPythonVectors() = runTest {
        val text = """
            set b = 20
            set b = ${'$'}b + 30
            set b = ${'$'}b * 2
            set b = ${'$'}b - 40
            set b = ${'$'}b / 3
            set rem = ${'$'}b % 7
            set n = 2
            set c = #123456
            set d = 250ms
            repeat ${'$'}n:
              color ${'$'}c ${'$'}b
              wait ${'$'}d
            white ${'$'}rem
        """.trimIndent()
        val program = BleMeshScript.parse(text, "vars.blemesh")
        val sent = mutableListOf<String>()
        val waited = mutableListOf<Long>()

        BleMeshScript.execute(
            program,
            sendCommand = { sent += it.parameters.joinToString("") { b -> "%02x".format(b) } },
            wait = { waited += it.milliseconds },
        )

        val expectedRgb = TelinkProtocol.rgbParameters(0x12, 0x34, 0x56, 20).joinToString("") { "%02x".format(it) }
        assertEquals(listOf(expectedRgb, expectedRgb, "0600000000ff0000"), sent)
        assertEquals(listOf(250L, 250L), waited)
    }

    @Test
    fun seededRandomMatchesCrossPlatformVectors() = runTest {
        val text = """
            set c = random ff0000..ff8040
            set b = random 20..80
            set w = random 100ms..500ms
            color ${'$'}c ${'$'}b
            wait ${'$'}w
            color random 50
            white random 10..20
        """.trimIndent()
        val program = BleMeshScript.parse(text, "random.blemesh")
        val sent = mutableListOf<String>()
        val waited = mutableListOf<Long>()

        val rng = ScriptRandom(12345L)
        BleMeshScript.execute(
            program,
            sendCommand = { sent += it.parameters.joinToString("") { b -> "%02x".format(b) } },
            wait = { waited += it.milliseconds },
            randomInt = rng::nextInt,
        )

        val verify = ScriptRandom(12345L)
        val g = verify.nextInt(0x80 + 1)
        val bl = verify.nextInt(0x40 + 1)
        val bright = 20 + verify.nextInt(61)
        val waitMs = 100L + verify.nextInt(401)
        val rc = BleMeshScript.rainbowColors[verify.nextInt(BleMeshScript.rainbowColors.size)]
        val wb = 10 + verify.nextInt(11)

        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        assertEquals(
            listOf(
                hex(TelinkProtocol.rgbParameters(255, g, bl, bright)),
                hex(TelinkProtocol.rgbParameters(rc.first, rc.second, rc.third, 50)),
                "%02x00000000ff0000".format(wb),
            ),
            sent,
        )
        assertEquals(listOf(waitMs), waited)
    }

    @Test
    fun fadeFormsProduceExpectedStepsAndWaits() = runTest {
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
        val prog1 = BleMeshScript.parse("fade ff0000 10 to 00ff00 90 over 1s", "fade1.blemesh")
        val sent1 = mutableListOf<String>()
        val waits1 = mutableListOf<Long>()
        BleMeshScript.execute(prog1, sendCommand = { sent1 += hex(it.parameters) }, wait = { waits1 += it.milliseconds })
        assertEquals(
            listOf(
                hex(TelinkProtocol.rgbParameters(255, 0, 0, 10)),
                hex(TelinkProtocol.rgbParameters(204, 51, 0, 26)),
                hex(TelinkProtocol.rgbParameters(153, 102, 0, 42)),
                hex(TelinkProtocol.rgbParameters(102, 153, 0, 58)),
                hex(TelinkProtocol.rgbParameters(51, 204, 0, 74)),
                hex(TelinkProtocol.rgbParameters(0, 255, 0, 90)),
            ),
            sent1,
        )
        assertEquals(listOf(200L, 200L, 200L, 200L, 200L), waits1)

        val prog2 = BleMeshScript.parse("color 00aaff 20\nfade brightness 80 over 600ms\nfade white 60 to off over 600ms")
        val sent2 = mutableListOf<Pair<Int, String>>()
        val waits2 = mutableListOf<Long>()
        BleMeshScript.execute(
            prog2,
            sendCommand = { sent2 += it.opcode to hex(it.parameters) },
            wait = { waits2 += it.milliseconds },
        )
        assertEquals(
            listOf(
                TelinkProtocol.COMMAND_RGB to hex(TelinkProtocol.rgbParameters(0, 0xAA, 0xFF, 20)),
                TelinkProtocol.COMMAND_RGB to hex(TelinkProtocol.rgbParameters(0, 0xAA, 0xFF, 40)),
                TelinkProtocol.COMMAND_RGB to hex(TelinkProtocol.rgbParameters(0, 0xAA, 0xFF, 60)),
                TelinkProtocol.COMMAND_RGB to hex(TelinkProtocol.rgbParameters(0, 0xAA, 0xFF, 80)),
                TelinkProtocol.COMMAND_WHITE to "3c00000000ff0000",
                TelinkProtocol.COMMAND_WHITE to "1f00000000ff0000",
                TelinkProtocol.COMMAND_WHITE to "0100000000ff0000",
                TelinkProtocol.COMMAND_ON_OFF to "000000",
            ),
            sent2,
        )
        assertEquals(listOf(200L, 200L, 200L, 200L, 200L, 200L), waits2)
    }

    @Test
    fun waitUntilChunksSleepsAgainstClock() = runTest {
        val zone = ZoneId.of("Europe/Helsinki")
        var now = LocalDateTime.of(2026, 6, 15, 6, 58, 55).atZone(zone).toInstant().toEpochMilli()
        val waits = mutableListOf<Pair<Long, Boolean>>()
        val sent = mutableListOf<String>()
        val program = BleMeshScript.parse("on\nwait until 07:00\noff", "until.blemesh")
        BleMeshScript.execute(
            program,
            sendCommand = { sent += it.description },
            wait = {
                waits += it.milliseconds to it.report
                now += it.milliseconds
            },
            clock = { now },
            zone = zone,
        )
        assertEquals(listOf("on", "off"), sent)
        assertEquals(listOf(30_000L to true, 30_000L to false, 5_000L to false), waits)
    }

    @Test
    fun enforcesSafetyLimitsAndValidatesSyntax() {
        val deep = (0..BleMeshScript.MAX_NESTING_DEPTH).joinToString("") { "  ".repeat(it) + "repeat 1:\n" } +
            "  ".repeat(BleMeshScript.MAX_NESTING_DEPTH + 1) + "on\n"
        assertTrue(assertThrows(ScriptException::class.java) { BleMeshScript.parse(deep) }.message!!.contains("levels deep"))

        val manyVars = (0..BleMeshScript.MAX_VARIABLES).joinToString("") { "set v$it = $it\n" } + "on\n"
        assertTrue(assertThrows(ScriptException::class.java) { BleMeshScript.parse(manyVars) }.message!!.contains("variables"))

        val bigRepeat = "repeat ${BleMeshScript.MAX_REPEAT_COUNT + 1}:\n  on"
        assertTrue(assertThrows(ScriptException::class.java) { BleMeshScript.parse(bigRepeat) }.message!!.contains("at most"))
    }
}
