package io.github.topiautio.blemeshctl.script

import io.github.topiautio.blemeshctl.protocol.Rgb
import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import io.github.topiautio.blemeshctl.protocol.TelinkProtocolException
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Raised when a light-control script cannot be read or validated; [line] is the source line, when one is to blame. */
class ScriptException(message: String, val line: Int? = null) : IllegalArgumentException(message)

/** Deterministic 32-bit LCG PRNG shared with the Python script engine for tests. */
class ScriptRandom(seed: Long = 1L) {
    private var state: Long = seed and 0xFFFFFFFFL

    fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        state = (state * 1664525L + 1013904223L) and 0xFFFFFFFFL
        return ((state * bound.toLong()) ushr 32).toInt()
    }
}

enum class ScriptVarType { INT, COLOR, DURATION }

sealed interface ValueExpr

data class IntLiteral(val value: Int) : ValueExpr

data class ColorLiteral(val red: Int, val green: Int, val blue: Int) : ValueExpr

data class DurationLiteral(val milliseconds: Long) : ValueExpr

data class VarRef(val name: String) : ValueExpr

data object RandomRainbowColor : ValueExpr

data class RandomIntRange(val low: Int, val high: Int) : ValueExpr

data class RandomColorRange(
    val lowRed: Int,
    val lowGreen: Int,
    val lowBlue: Int,
    val highRed: Int,
    val highGreen: Int,
    val highBlue: Int,
) : ValueExpr

data class RandomDurationRange(val lowMillis: Long, val highMillis: Long) : ValueExpr

data class BinaryOp(val left: ValueExpr, val operator: String, val right: ValueExpr) : ValueExpr

sealed interface ScriptStep {
    val line: Int
}

/** One validated normal light command with its source line. */
data class LightCommand(
    override val line: Int,
    val description: String,
    val opcode: Int,
    val parameters: ByteArray,
    val report: Boolean = true,
) : ScriptStep

/** One positive script delay with its source line. */
data class WaitStep(
    override val line: Int,
    val milliseconds: Long,
    val report: Boolean = true,
) : ScriptStep

/** One complete, fully saturated RGB hue sweep with a dwell per colour. */
data class RainbowStep(override val line: Int, val milliseconds: Long) : ScriptStep

/** A finite or endless block of script steps. */
data class LoopStep(override val line: Int, val count: Int?, val body: List<ScriptStep>) : ScriptStep

/** Assign an expression result to a script variable. */
data class SetVarStep(override val line: Int, val name: String, val expr: ValueExpr) : ScriptStep

/** An RGB colour command whose colour or brightness comes from a variable or random. */
data class DynamicColorStep(
    override val line: Int,
    val colorExpr: ValueExpr,
    val brightnessExpr: ValueExpr,
) : ScriptStep

/** A white-LED command whose brightness comes from a variable or random. */
data class DynamicWhiteStep(override val line: Int, val brightnessExpr: ValueExpr) : ScriptStep

/** A wait whose duration comes from a variable or random range. */
data class DynamicWaitStep(override val line: Int, val durationExpr: ValueExpr) : ScriptStep

/** A rainbow sweep whose per-colour dwell comes from a variable or random range. */
data class DynamicRainbowStep(override val line: Int, val durationExpr: ValueExpr) : ScriptStep

/** Wait until the next local wall-clock occurrence of [hour]:[minute]. */
data class WaitUntilStep(override val line: Int, val hour: Int, val minute: Int) : ScriptStep

/** Smooth colour or white transition over a duration. */
data class FadeStep(
    override val line: Int,
    val mode: String,
    val startColor: ValueExpr?,
    val startBrightness: ValueExpr?,
    val endColor: ValueExpr?,
    val endBrightness: ValueExpr?,
    val toOff: Boolean,
    val durationExpr: ValueExpr,
    val implicitStart: Boolean,
) : ScriptStep

/** A repeat block whose iteration count comes from an integer variable. */
data class DynamicRepeatStep(
    override val line: Int,
    val countVar: String,
    val body: List<ScriptStep>,
) : ScriptStep

/** One non-blank, non-comment source line on its own, as [BleMeshScript.parseLine] reads it. */
sealed interface ScriptLine {
    /** `repeat N:` / `repeat $var:` with its count, or `loop:` with none. */
    data class Header(val count: Int?, val countVar: String? = null) : ScriptLine

    data class Instruction(val step: ScriptStep) : ScriptLine
}

/**
 * Parser and executor for the same `.blemesh` language as the command-line tool.
 *
 * The format intentionally exposes only ordinary on, off, RGB, and white controls. It
 * never evaluates code, raw Telink packets, or other arbitrary input.
 */
object BleMeshScript {
    const val MAX_NESTING_DEPTH = 16
    const val MAX_VARIABLES = 64
    const val MAX_REPEAT_COUNT = 1_000_000
    const val FADE_MIN_STEP_MS = 200L
    const val FADE_MAX_INTERVALS = 300L

    private const val WAIT_UNTIL_CHUNK_MILLIS = 30_000L
    private val WHITESPACE = Regex("\\s+")
    private val IDENT_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val INT_PATTERN = Regex("-?[0-9]+")
    private val TIME_OF_DAY_PATTERN = Regex("([0-9]{1,2}):([0-9]{2})")
    private val RESERVED_NAMES = setOf(
        "on",
        "off",
        "color",
        "white",
        "wait",
        "until",
        "rainbow",
        "repeat",
        "loop",
        "set",
        "fade",
        "random",
        "to",
        "over",
        "brightness",
    )
    private val ARITH_OPS = setOf("+", "-", "*", "/", "%")
    private val secureRandom = SecureRandom()

    /** Every distinct fully saturated 8-bit RGB hue in wheel order. */
    val rainbowColors: List<Triple<Int, Int, Int>> = buildList(1530) {
        for (value in 0 until 255) add(Triple(255, value, 0))
        for (value in 0 until 255) add(Triple(255 - value, 255, 0))
        for (value in 0 until 255) add(Triple(0, 255, value))
        for (value in 0 until 255) add(Triple(0, 255 - value, 255))
        for (value in 0 until 255) add(Triple(value, 0, 255))
        for (value in 0 until 255) add(Triple(255, 0, 255 - value))
    }

    /** Parse and validate an entire script before it can send any command. */
    fun parse(text: String, source: String = "<script>"): List<ScriptStep> = Parser(text, source).parse()

    /**
     * Read one instruction or block header, [text] without its indentation, with the syntax rules
     * and messages of [parse]. Used by the block editor line by line.
     */
    fun parseLine(text: String, source: String, line: Int): ScriptLine {
        val parser = Parser("", source, allowUnknownVariables = true, allowImplicitFadeState = true)
        val sourceLine = SourceLine(line, 0, text.trimStart(' ', '\t').trimEnd())
        val env = LinkedHashMap<String, ScriptVarType>()
        val header = parser.parseLoopHeader(sourceLine, env)
        return if (header != null) header else ScriptLine.Instruction(parser.parseInstruction(sourceLine, env, true))
    }

    /** A `wait` or `rainbow` duration such as `250ms`, `1.5s` or `2m` in whole milliseconds, or null when invalid. */
    fun durationMillis(text: String): Long? = try {
        Parser("", "").parseDuration(text.trim(), SourceLine(0, 0, text))
    } catch (exception: ScriptException) {
        null
    }

    /** Deterministic fade step expansion matching Python `plan_fade_steps`. */
    fun planFadeSteps(
        mode: String,
        startRgb: Triple<Int, Int, Int>,
        startBrightness: Int,
        endRgb: Triple<Int, Int, Int>,
        endBrightness: Int,
        toOff: Boolean,
        durationMillis: Long,
        implicitStart: Boolean,
        line: Int,
    ): List<Pair<LightCommand, Long>> {
        val clampedDuration = max(1L, durationMillis)
        val intervals = max(1L, min(FADE_MAX_INTERVALS, clampedDuration / FADE_MIN_STEP_MS)).toInt()
        val spacingMs = clampedDuration.toDouble() / intervals.toDouble()
        val targetB = if (toOff) 1 else endBrightness

        data class Sample(val key: String, val opcode: Int, val params: ByteArray, val desc: String)

        fun sample(fraction: Double): Sample {
            val b = min(100, max(1, (startBrightness + (targetB - startBrightness) * fraction + 0.5).toInt()))
            if (mode == "white") {
                return Sample("w:$b", TelinkProtocol.COMMAND_WHITE, TelinkProtocol.whiteParameters(b), "fade white, brightness $b")
            }
            val r = min(255, max(0, (startRgb.first + (endRgb.first - startRgb.first) * fraction + 0.5).toInt()))
            val g = min(255, max(0, (startRgb.second + (endRgb.second - startRgb.second) * fraction + 0.5).toInt()))
            val bl = min(255, max(0, (startRgb.third + (endRgb.third - startRgb.third) * fraction + 0.5).toInt()))
            val hex = "${r.hex()}${g.hex()}${bl.hex()}"
            return Sample(
                "c:$hex:$b",
                TelinkProtocol.COMMAND_RGB,
                TelinkProtocol.rgbParameters(r, g, bl, b),
                "fade colour rgb #$hex, brightness $b",
            )
        }

        val rawSamples = mutableListOf<Pair<Sample, Double>>()
        if (toOff) {
            if (implicitStart) {
                for (idx in 1..intervals) rawSamples += sample(idx.toDouble() / intervals) to spacingMs
            } else if (intervals == 1) {
                rawSamples += sample(1.0) to clampedDuration.toDouble()
            } else {
                val denom = (intervals - 1).toDouble()
                for (idx in 0 until intervals) rawSamples += sample(idx.toDouble() / denom) to spacingMs
            }
        } else {
            val startIdx = if (implicitStart) 1 else 0
            for (idx in startIdx..intervals) {
                val waitAfter = if (implicitStart || idx < intervals) spacingMs else 0.0
                rawSamples += sample(idx.toDouble() / intervals) to waitAfter
            }
        }

        val merged = mutableListOf<Pair<Sample, Double>>()
        for ((entry, waitMs) in rawSamples) {
            if (merged.isNotEmpty() && merged.last().first.key == entry.key) {
                val last = merged.removeAt(merged.lastIndex)
                merged += last.first to (last.second + waitMs)
            } else {
                merged += entry to waitMs
            }
        }

        val result = mutableListOf<Pair<LightCommand, Long>>()
        merged.forEachIndexed { index, (entry, waitMs) ->
            val roundedWait = if (waitMs > 0.0) max(1L, (waitMs + 0.5).toLong()) else 0L
            result += LightCommand(line, entry.desc, entry.opcode, entry.params, report = index == 0) to roundedWait
        }
        if (toOff) {
            result += LightCommand(line, "off", TelinkProtocol.COMMAND_ON_OFF, TelinkProtocol.offParameters(), report = result.isEmpty()) to 0L
        }
        return result
    }

    /** First instant after [nowMillis] when [zone]'s clock reads [hour]:[minute]. */
    fun nextLocalTimeMillis(hour: Int, minute: Int, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        for (offset in 0L..2L) {
            val first = ZonedDateTime.of(today.plusDays(offset), LocalTime.of(hour, minute), zone)
            val future = listOf(first, first.withLaterOffsetAtOverlap())
                .map { it.toInstant().toEpochMilli() }
                .filter { it > nowMillis }
            if (future.isNotEmpty()) return future.min()
        }
        throw ScriptException("could not find the next %02d:%02d".format(Locale.ROOT, hour, minute))
    }

    private data class FadeSpec(val mode: String, val rgb: Triple<Int, Int, Int>, val brightness: Int)

    /**
     * Run a previously validated program in source order.
     *
     * Errors from [sendCommand] and cancellation from [wait] deliberately
     * propagate: a failed Bluetooth write has an unknown outcome, so retrying it
     * automatically could make the light do something unexpected.
     */
    suspend fun execute(
        program: List<ScriptStep>,
        sendCommand: suspend (LightCommand) -> Unit,
        wait: suspend (WaitStep) -> Unit,
        randomInt: ((Int) -> Int)? = null,
        clock: () -> Long = System::currentTimeMillis,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
        zone: ZoneId = ZoneId.systemDefault(),
        maxRuntimeMillis: Long? = null,
    ) {
        val rng: (Int) -> Int = randomInt ?: { bound -> secureRandom.nextInt(bound) }
        val deadline = maxRuntimeMillis?.let { monotonicMillis() + it }
        val variables = HashMap<String, Any>()
        var lastState: FadeSpec? = null

        fun randRange(low: Long, high: Long): Long {
            val span = high - low + 1L
            if (span <= 1L) return low
            if (span <= 0x7FFFFFFFL) return low + rng(span.toInt()).toLong()
            val value = ((rng(1 shl 30).toLong() shl 30) or rng(1 shl 30).toLong()) % span
            return low + value
        }

        fun evalInt(expr: ValueExpr, line: Int): Int = when (expr) {
            is IntLiteral -> expr.value
            is RandomIntRange -> randRange(expr.low.toLong(), expr.high.toLong()).toInt()
            is VarRef -> (variables[expr.name] as? Number)?.toInt()
                ?: throw ScriptException("line $line: variable '$${expr.name}' is not an integer", line)
            else -> throw ScriptException("line $line: expected integer value", line)
        }

        fun evalBrightness(expr: ValueExpr, line: Int): Int {
            val value = evalInt(expr, line)
            if (value !in 1..100) {
                throw ScriptException("line $line: brightness must be from 1 through 100 (got $value)", line)
            }
            return value
        }

        fun evalColor(expr: ValueExpr, line: Int): Triple<Int, Int, Int> = when (expr) {
            is ColorLiteral -> Triple(expr.red, expr.green, expr.blue)
            RandomRainbowColor -> rainbowColors[rng(rainbowColors.size)]
            is RandomColorRange -> Triple(
                randRange(min(expr.lowRed, expr.highRed).toLong(), max(expr.lowRed, expr.highRed).toLong()).toInt(),
                randRange(min(expr.lowGreen, expr.highGreen).toLong(), max(expr.lowGreen, expr.highGreen).toLong()).toInt(),
                randRange(min(expr.lowBlue, expr.highBlue).toLong(), max(expr.lowBlue, expr.highBlue).toLong()).toInt(),
            )
            is VarRef -> {
                @Suppress("UNCHECKED_CAST")
                variables[expr.name] as? Triple<Int, Int, Int>
                    ?: throw ScriptException("line $line: variable '$${expr.name}' is not a colour", line)
            }
            else -> throw ScriptException("line $line: expected colour value", line)
        }

        fun evalDurationMillis(expr: ValueExpr, line: Int): Long = when (expr) {
            is DurationLiteral -> expr.milliseconds
            is RandomDurationRange -> randRange(expr.lowMillis, expr.highMillis)
            is VarRef -> (variables[expr.name] as? Long)?.takeIf { it > 0 }
                ?: throw ScriptException("line $line: variable '$${expr.name}' is not a positive duration", line)
            else -> throw ScriptException("line $line: expected duration value", line)
        }

        fun evalAny(expr: ValueExpr, line: Int): Any = when (expr) {
            is IntLiteral -> expr.value
            is DurationLiteral -> expr.milliseconds
            is ColorLiteral -> Triple(expr.red, expr.green, expr.blue)
            RandomRainbowColor -> rainbowColors[rng(rainbowColors.size)]
            is RandomIntRange -> randRange(expr.low.toLong(), expr.high.toLong()).toInt()
            is RandomDurationRange -> randRange(expr.lowMillis, expr.highMillis)
            is RandomColorRange -> evalColor(expr, line)
            is VarRef -> variables.getValue(expr.name)
            is BinaryOp -> {
                val left = evalInt(expr.left, line)
                val right = evalInt(expr.right, line)
                when (expr.operator) {
                    "+" -> left + right
                    "-" -> left - right
                    "*" -> left * right
                    "/" -> {
                        if (right == 0) throw ScriptException("line $line: division by zero", line)
                        left / right
                    }
                    "%" -> {
                        if (right == 0) throw ScriptException("line $line: division by zero", line)
                        left % right
                    }
                    else -> throw ScriptException("line $line: unknown operator '${expr.operator}'", line)
                }
            }
        }

        fun timedOut(): Boolean = deadline != null && monotonicMillis() >= deadline

        suspend fun waitCapped(line: Int, millis: Long, report: Boolean): Boolean {
            if (millis <= 0L) return timedOut()
            if (deadline != null) {
                val remaining = deadline - monotonicMillis()
                if (remaining <= 0L) return true
                if (millis > remaining) {
                    wait(WaitStep(line, remaining, report = report))
                    return true
                }
            }
            wait(WaitStep(line, millis, report = report))
            return timedOut()
        }

        suspend fun executeSteps(steps: List<ScriptStep>) {
            for (step in steps) {
                if (timedOut()) return
                when (step) {
                    is LightCommand -> {
                        sendCommand(step)
                        if (step.opcode == TelinkProtocol.COMMAND_ON_OFF && step.parameters.contentEquals(TelinkProtocol.offParameters())) {
                            lastState = null
                        } else if (step.opcode == TelinkProtocol.COMMAND_WHITE && step.parameters.size >= 6) {
                            val b = step.parameters[0].toInt() and 0xFF
                            val r = step.parameters[1].toInt() and 0xFF
                            val g = step.parameters[2].toInt() and 0xFF
                            val bl = step.parameters[3].toInt() and 0xFF
                            val w = step.parameters[5].toInt() and 0xFF
                            lastState = if (w == 255 && r == 0 && g == 0 && bl == 0) {
                                FadeSpec("white", Triple(0, 0, 0), b)
                            } else {
                                FadeSpec("rgb", Triple(r, g, bl), b)
                            }
                        }
                    }
                    is WaitStep -> if (waitCapped(step.line, step.milliseconds, step.report)) return
                    is SetVarStep -> variables[step.name] = evalAny(step.expr, step.line)
                    is DynamicColorStep -> {
                        val (r, g, b) = evalColor(step.colorExpr, step.line)
                        val brightness = evalBrightness(step.brightnessExpr, step.line)
                        sendCommand(
                            LightCommand(
                                step.line,
                                "colour rgb #${r.hex()}${g.hex()}${b.hex()}, brightness $brightness",
                                TelinkProtocol.COMMAND_RGB,
                                TelinkProtocol.rgbParameters(r, g, b, brightness),
                            ),
                        )
                        lastState = FadeSpec("rgb", Triple(r, g, b), brightness)
                    }
                    is DynamicWhiteStep -> {
                        val brightness = evalBrightness(step.brightnessExpr, step.line)
                        sendCommand(
                            LightCommand(
                                step.line,
                                "white, brightness $brightness",
                                TelinkProtocol.COMMAND_WHITE,
                                TelinkProtocol.whiteParameters(brightness),
                            ),
                        )
                        lastState = FadeSpec("white", Triple(0, 0, 0), brightness)
                    }
                    is DynamicWaitStep -> {
                        val ms = evalDurationMillis(step.durationExpr, step.line)
                        if (waitCapped(step.line, ms, true)) return
                    }
                    is WaitUntilStep -> {
                        val target = nextLocalTimeMillis(step.hour, step.minute, clock(), zone)
                        var firstChunk = true
                        while (true) {
                            val remaining = target - clock()
                            if (remaining <= 0L) break
                            val chunk = min(remaining, WAIT_UNTIL_CHUNK_MILLIS)
                            if (waitCapped(step.line, chunk, firstChunk)) return
                            firstChunk = false
                        }
                    }
                    is RainbowStep, is DynamicRainbowStep -> {
                        val dwellMs = if (step is RainbowStep) {
                            step.milliseconds
                        } else {
                            evalDurationMillis((step as DynamicRainbowStep).durationExpr, step.line)
                        }
                        for (index in rainbowColors.indices) {
                            if (timedOut()) return
                            val (red, green, blue) = rainbowColors[index]
                            sendCommand(
                                LightCommand(
                                    step.line,
                                    "rainbow colour rgb #${red.hex()}${green.hex()}${blue.hex()}",
                                    TelinkProtocol.COMMAND_RGB,
                                    TelinkProtocol.rgbParameters(red, green, blue, 100),
                                    report = index == 0,
                                ),
                            )
                            lastState = FadeSpec("rgb", Triple(red, green, blue), 100)
                            if (waitCapped(step.line, dwellMs, false)) return
                        }
                    }
                    is FadeStep -> {
                        val durationMs = evalDurationMillis(step.durationExpr, step.line)
                        val fadeMode: String
                        val startRgb: Triple<Int, Int, Int>
                        val startB: Int
                        val endRgb: Triple<Int, Int, Int>
                        val endB: Int
                        when (step.mode) {
                            "brightness" -> {
                                val current = lastState
                                    ?: throw ScriptException("line ${step.line}: 'fade brightness' has no previous colour or white state", step.line)
                                fadeMode = current.mode
                                startRgb = current.rgb
                                startB = current.brightness
                                endRgb = startRgb
                                endB = if (step.toOff) 1 else evalBrightness(checkNotNull(step.endBrightness), step.line)
                            }
                            "white" -> {
                                fadeMode = "white"
                                startRgb = Triple(0, 0, 0)
                                endRgb = Triple(0, 0, 0)
                                startB = if (step.implicitStart) {
                                    lastState?.takeIf { it.mode == "white" }?.brightness ?: 1
                                } else {
                                    evalBrightness(checkNotNull(step.startBrightness), step.line)
                                }
                                endB = if (step.toOff) 1 else evalBrightness(checkNotNull(step.endBrightness), step.line)
                            }
                            else -> {
                                fadeMode = "rgb"
                                if (step.implicitStart) {
                                    endRgb = evalColor(checkNotNull(step.endColor), step.line)
                                    endB = evalBrightness(checkNotNull(step.endBrightness), step.line)
                                    val prev = lastState?.takeIf { it.mode == "rgb" }
                                    startRgb = prev?.rgb ?: endRgb
                                    startB = prev?.brightness ?: 1
                                } else {
                                    startRgb = evalColor(checkNotNull(step.startColor), step.line)
                                    startB = evalBrightness(checkNotNull(step.startBrightness), step.line)
                                    if (step.toOff) {
                                        endRgb = startRgb
                                        endB = 1
                                    } else {
                                        endRgb = evalColor(checkNotNull(step.endColor), step.line)
                                        endB = evalBrightness(checkNotNull(step.endBrightness), step.line)
                                    }
                                }
                            }
                        }

                        val planned = planFadeSteps(
                            mode = fadeMode,
                            startRgb = startRgb,
                            startBrightness = startB,
                            endRgb = endRgb,
                            endBrightness = endB,
                            toOff = step.toOff,
                            durationMillis = durationMs,
                            implicitStart = step.implicitStart,
                            line = step.line,
                        )
                        for ((cmd, waitMs) in planned) {
                            if (timedOut()) return
                            sendCommand(cmd)
                            if (cmd.opcode == TelinkProtocol.COMMAND_ON_OFF && cmd.parameters.contentEquals(TelinkProtocol.offParameters())) {
                                lastState = null
                            } else if (fadeMode == "white") {
                                lastState = FadeSpec("white", Triple(0, 0, 0), cmd.parameters[0].toInt() and 0xFF)
                            } else {
                                lastState = FadeSpec(
                                    "rgb",
                                    Triple(
                                        cmd.parameters[1].toInt() and 0xFF,
                                        cmd.parameters[2].toInt() and 0xFF,
                                        cmd.parameters[3].toInt() and 0xFF,
                                    ),
                                    cmd.parameters[0].toInt() and 0xFF,
                                )
                            }
                            if (waitMs > 0L && waitCapped(step.line, waitMs, false)) return
                        }
                    }
                    is DynamicRepeatStep -> {
                        val count = evalInt(VarRef(step.countVar), step.line)
                        if (count !in 1..MAX_REPEAT_COUNT) {
                            throw ScriptException(
                                "line ${step.line}: repeat count must be from 1 through $MAX_REPEAT_COUNT (got $count)",
                                step.line,
                            )
                        }
                        repeat(count) {
                            if (timedOut()) return
                            executeSteps(step.body)
                        }
                    }
                    is LoopStep -> {
                        val count = step.count
                        if (count == null) {
                            while (!timedOut()) {
                                executeSteps(step.body)
                            }
                        } else {
                            repeat(count) {
                                if (timedOut()) return
                                executeSteps(step.body)
                            }
                        }
                    }
                }
            }
        }

        executeSteps(program)
    }

    private data class SourceLine(val number: Int, val indentation: Int, val text: String)

    private data class ParseResult(val steps: List<ScriptStep>, val nextIndex: Int, val hasLightState: Boolean)

    private class Parser(
        text: String,
        private val source: String,
        private val allowUnknownVariables: Boolean = false,
        private val allowImplicitFadeState: Boolean = false,
    ) {
        private val lines = sourceLines(text)

        fun parse(): List<ScriptStep> {
            if (lines.isEmpty()) {
                throw ScriptException("$source: script contains no instructions")
            }
            if (lines.first().indentation != 0) {
                throw error(lines.first(), "the first instruction must not be indented")
            }
            val env = LinkedHashMap<String, ScriptVarType>()
            val result = parseBlock(0, 0, 0, env, false)
            if (result.nextIndex != lines.size) {
                throw error(lines[result.nextIndex], "unexpected indentation")
            }
            if (!containsLightCommand(result.steps)) {
                throw ScriptException("$source: script contains no light commands")
            }
            validateLoops(result.steps)
            return result.steps
        }

        private fun sourceLines(text: String): List<SourceLine> = buildList {
            text.splitToSequence('\n').forEachIndexed { index, rawLine ->
                val raw = rawLine.removeSuffix("\r")
                val contentStart = raw.indexOfFirst { it != ' ' && it != '\t' }
                if (contentStart < 0) return@forEachIndexed
                val content = raw.substring(contentStart).trimEnd()
                if (content.startsWith("#")) return@forEachIndexed

                val indentation = raw.substring(0, contentStart)
                val line = SourceLine(index + 1, indentation.length, content)
                if ('\t' in indentation) {
                    throw error(line.copy(indentation = 0), "tabs are not supported for indentation")
                }
                add(line)
            }
        }

        private fun parseBlock(
            startIndex: Int,
            indentation: Int,
            depth: Int,
            env: MutableMap<String, ScriptVarType>,
            initialLightState: Boolean,
        ): ParseResult {
            val steps = mutableListOf<ScriptStep>()
            var index = startIndex
            var stateKnown = initialLightState
            while (index < lines.size) {
                val line = lines[index]
                if (line.indentation < indentation) break
                if (line.indentation > indentation) {
                    throw error(line, "unexpected indentation; indent only below a loop or repeat block")
                }

                val header = parseLoopHeader(line, env)
                if (header == null) {
                    val step = parseInstruction(line, env, stateKnown)
                    steps += step
                    if (setsLightState(step)) stateKnown = true
                    index++
                    continue
                }

                if (depth >= MAX_NESTING_DEPTH) {
                    throw error(line, "blocks may be nested at most $MAX_NESTING_DEPTH levels deep")
                }
                index++
                if (index == lines.size || lines[index].indentation <= indentation) {
                    throw error(line, "loop or repeat block needs an indented body")
                }
                val body = parseBlock(index, lines[index].indentation, depth + 1, env, stateKnown)
                stateKnown = stateKnown || body.hasLightState
                steps += if (header.countVar != null) {
                    DynamicRepeatStep(line.number, header.countVar, body.steps)
                } else {
                    LoopStep(line.number, header.count, body.steps)
                }
                index = body.nextIndex
            }
            return ParseResult(steps, index, stateKnown)
        }

        private fun setsLightState(step: ScriptStep): Boolean = when (step) {
            is LightCommand -> step.opcode != TelinkProtocol.COMMAND_ON_OFF
            is DynamicColorStep, is DynamicWhiteStep, is RainbowStep, is DynamicRainbowStep, is FadeStep -> true
            else -> false
        }

        fun parseLoopHeader(line: SourceLine, env: Map<String, ScriptVarType>): ScriptLine.Header? {
            if (line.text == "loop:") return ScriptLine.Header(null)
            if (line.text == "loop" || line.text.startsWith("loop ")) {
                throw error(line, "loop blocks must be written as 'loop:'")
            }
            if (line.text == "repeat:" || line.text.startsWith("repeat ")) {
                if (!line.text.endsWith(":")) {
                    throw error(line, "repeat blocks must be written as 'repeat N:'")
                }
                val words = line.text.dropLast(1).split(WHITESPACE)
                if (words.size != 2) {
                    throw error(line, "repeat requires one positive integer count")
                }
                val countText = words[1]
                if (countText.startsWith("$")) {
                    val (ref, _) = parseVarRef(countText, env, line, expected = ScriptVarType.INT)
                    return ScriptLine.Header(null, ref.name)
                }
                val count = countText.toIntOrNull()
                if (count == null || count <= 0 || !countText.all { it in '0'..'9' }) {
                    throw error(line, "repeat count must be a positive integer")
                }
                if (count > MAX_REPEAT_COUNT) {
                    throw error(line, "repeat count must be at most $MAX_REPEAT_COUNT")
                }
                return ScriptLine.Header(count)
            }
            return null
        }

        fun parseInstruction(
            line: SourceLine,
            env: MutableMap<String, ScriptVarType>,
            hasLightState: Boolean,
        ): ScriptStep {
            val words = line.text.split(WHITESPACE)
            return when (val instruction = words.first()) {
                "on" -> {
                    if (words.size != 1) throw error(line, "on does not take arguments")
                    LightCommand(line.number, "on", TelinkProtocol.COMMAND_ON_OFF, TelinkProtocol.onParameters())
                }
                "off" -> {
                    if (words.size != 1) throw error(line, "off does not take arguments")
                    LightCommand(line.number, "off", TelinkProtocol.COMMAND_ON_OFF, TelinkProtocol.offParameters())
                }
                "color" -> parseColor(line, words, env)
                "white" -> parseWhite(line, words, env)
                "wait" -> parseWait(line, words, env)
                "rainbow" -> parseRainbow(line, words, env)
                "set" -> parseSet(line, words, env)
                "fade" -> parseFade(line, words, env, hasLightState)
                "loop", "repeat" -> throw error(line, "$instruction blocks must end with ':'")
                else -> {
                    if (line.text.endsWith(":")) {
                        throw error(line, "only 'loop:' and 'repeat N:' can introduce a block")
                    }
                    throw error(line, "unknown instruction '$instruction'")
                }
            }
        }

        private fun parseVarName(name: String, line: SourceLine, forSet: Boolean = false): String {
            if (forSet && name.startsWith("$")) {
                throw error(line, "variable name in 'set' must not start with '$'")
            }
            if (name.length > 32 || !IDENT_PATTERN.matches(name)) {
                throw error(line, "invalid variable name '$name'")
            }
            if (name in RESERVED_NAMES) {
                throw error(line, "variable name '$name' is reserved")
            }
            return name
        }

        private fun parseVarRef(
            token: String,
            env: Map<String, ScriptVarType>,
            line: SourceLine,
            expected: ScriptVarType? = null,
        ): Pair<VarRef, ScriptVarType?> {
            val name = parseVarName(token.drop(1), line)
            val varType = env[name]
            if (varType == null) {
                if (allowUnknownVariables) return VarRef(name) to expected
                throw error(line, "unknown variable '$$name'")
            }
            if (expected != null && varType != expected) {
                throw error(
                    line,
                    "variable '$$name' has type ${varType.name.lowercase(Locale.ROOT)}, expected ${expected.name.lowercase(Locale.ROOT)}",
                )
            }
            return VarRef(name) to varType
        }

        private fun isHexColorToken(token: String): Boolean =
            token.startsWith("#") || (token.length == 6 && token.any { it in 'a'..'f' || it in 'A'..'F' })

        private fun hasDurationSuffix(token: String): Boolean {
            val lowered = token.lowercase(Locale.ROOT)
            return lowered.endsWith("ms") || lowered.endsWith("s") || lowered.endsWith("m")
        }

        private fun parseRandomRange(spec: String, line: SourceLine): Pair<ValueExpr, ScriptVarType> {
            val parts = spec.split("..")
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                throw error(line, "random range must be written as 'random LOW..HIGH'")
            }
            val (lowStr, highStr) = parts
            if (isHexColorToken(lowStr) || isHexColorToken(highStr)) {
                if (hasDurationSuffix(lowStr) || hasDurationSuffix(highStr)) {
                    throw error(line, "random range endpoints must have the same type")
                }
                val lowRgb = parseRgbChecked(lowStr, line)
                val highRgb = parseRgbChecked(highStr, line)
                return RandomColorRange(lowRgb.red, lowRgb.green, lowRgb.blue, highRgb.red, highRgb.green, highRgb.blue) to ScriptVarType.COLOR
            }
            if (hasDurationSuffix(lowStr) && hasDurationSuffix(highStr)) {
                val lowMs = parseDuration(lowStr, line)
                val highMs = parseDuration(highStr, line)
                if (lowMs > highMs) throw error(line, "random duration range minimum must not exceed maximum")
                return RandomDurationRange(lowMs, highMs) to ScriptVarType.DURATION
            }
            if (INT_PATTERN.matches(lowStr) && INT_PATTERN.matches(highStr)) {
                val lowVal = lowStr.toIntOrNull() ?: throw error(line, "invalid integer in random range")
                val highVal = highStr.toIntOrNull() ?: throw error(line, "invalid integer in random range")
                if (lowVal > highVal) throw error(line, "random integer range minimum must not exceed maximum")
                return RandomIntRange(lowVal, highVal) to ScriptVarType.INT
            }
            throw error(line, "invalid random range '$spec'; use INT..INT, DURATION..DURATION, or RGB..RGB")
        }

        private fun parseRgbChecked(token: String, line: SourceLine): Rgb = try {
            TelinkProtocol.parseRgb(token)
        } catch (exception: TelinkProtocolException) {
            throw error(line, exception.message ?: "invalid RGB colour")
        }

        private fun parseColorExpr(
            tokens: List<String>,
            index: Int,
            env: Map<String, ScriptVarType>,
            line: SourceLine,
        ): Pair<ValueExpr, Int> {
            if (index >= tokens.size) throw error(line, "expected RGB colour, \$variable, or 'random'")
            val token = tokens[index]
            if (token.startsWith("$")) {
                val (ref, _) = parseVarRef(token, env, line, expected = ScriptVarType.COLOR)
                return ref to (index + 1)
            }
            if (token == "random") {
                if (index + 1 < tokens.size && ".." in tokens[index + 1]) {
                    val (expr, kind) = parseRandomRange(tokens[index + 1], line)
                    if (kind != ScriptVarType.COLOR) throw error(line, "colour 'random' range must use RGB..RGB")
                    return expr to (index + 2)
                }
                return RandomRainbowColor to (index + 1)
            }
            val rgb = parseRgbChecked(token, line)
            return ColorLiteral(rgb.red, rgb.green, rgb.blue) to (index + 1)
        }

        private fun parseBrightnessExpr(
            tokens: List<String>,
            index: Int,
            env: Map<String, ScriptVarType>,
            line: SourceLine,
        ): Pair<ValueExpr, Int> {
            if (index >= tokens.size) throw error(line, "expected brightness from 1 through 100")
            val token = tokens[index]
            if (token.startsWith("$")) {
                val (ref, _) = parseVarRef(token, env, line, expected = ScriptVarType.INT)
                return ref to (index + 1)
            }
            if (token == "random") {
                if (index + 1 >= tokens.size || ".." !in tokens[index + 1]) {
                    throw error(line, "brightness 'random' requires a range such as random 20..80")
                }
                val (expr, kind) = parseRandomRange(tokens[index + 1], line)
                if (kind != ScriptVarType.INT) throw error(line, "brightness 'random' range must use integers 1..100")
                val range = expr as RandomIntRange
                if (range.low < 1 || range.high > 100) throw error(line, "brightness must be from 1 through 100")
                return range to (index + 2)
            }
            val value = token.toIntOrNull()
                ?: throw error(line, "brightness must be an integer from 1 through 100")
            if (value !in 1..100) throw error(line, "brightness must be from 1 through 100")
            return IntLiteral(value) to (index + 1)
        }

        private fun parseDurationExpr(
            tokens: List<String>,
            index: Int,
            env: Map<String, ScriptVarType>,
            line: SourceLine,
        ): Pair<ValueExpr, Int> {
            if (index >= tokens.size) throw error(line, "expected a positive duration")
            val token = tokens[index]
            if (token.startsWith("$")) {
                val (ref, _) = parseVarRef(token, env, line, expected = ScriptVarType.DURATION)
                return ref to (index + 1)
            }
            if (token == "random") {
                if (index + 1 >= tokens.size || ".." !in tokens[index + 1]) {
                    throw error(line, "duration 'random' requires a range such as random 200ms..1s")
                }
                val (expr, kind) = parseRandomRange(tokens[index + 1], line)
                if (kind != ScriptVarType.DURATION) {
                    throw error(line, "duration 'random' range must use duration endpoints such as 200ms..1s")
                }
                return expr to (index + 2)
            }
            return DurationLiteral(parseDuration(token, line)) to (index + 1)
        }

        private fun parseSetAtom(
            token: String,
            env: Map<String, ScriptVarType>,
            line: SourceLine,
            expectedForUnknown: ScriptVarType? = null,
        ): Pair<ValueExpr, ScriptVarType?> {
            if (token.startsWith("$")) return parseVarRef(token, env, line, expected = expectedForUnknown)
            if (token.startsWith("#")) {
                val rgb = parseRgbChecked(token, line)
                return ColorLiteral(rgb.red, rgb.green, rgb.blue) to ScriptVarType.COLOR
            }
            if (INT_PATTERN.matches(token)) {
                val num = token.toIntOrNull() ?: throw error(line, "integer literal '$token' is out of range")
                return IntLiteral(num) to ScriptVarType.INT
            }
            if (hasDurationSuffix(token)) {
                return DurationLiteral(parseDuration(token, line)) to ScriptVarType.DURATION
            }
            if (isHexColorToken(token)) {
                val rgb = parseRgbChecked(token, line)
                return ColorLiteral(rgb.red, rgb.green, rgb.blue) to ScriptVarType.COLOR
            }
            throw error(line, "invalid value '$token' in 'set'")
        }

        private fun parseSet(line: SourceLine, words: List<String>, env: MutableMap<String, ScriptVarType>): SetVarStep {
            if (words.size < 4 || words[2] != "=") {
                throw error(line, "set must be written as 'set NAME = EXPR'")
            }
            val name = parseVarName(words[1], line, forSet = true)
            if (name !in env && env.size >= MAX_VARIABLES) {
                throw error(line, "at most $MAX_VARIABLES variables are allowed")
            }
            val rhs = words.drop(3)
            val expr: ValueExpr
            val varType: ScriptVarType?
            if (rhs[0] == "random") {
                when (rhs.size) {
                    1 -> {
                        expr = RandomRainbowColor
                        varType = ScriptVarType.COLOR
                    }
                    2 -> {
                        val (rExpr, rType) = parseRandomRange(rhs[1], line)
                        expr = rExpr
                        varType = rType
                    }
                    else -> throw error(line, "invalid 'random' expression in 'set'")
                }
            } else if (rhs.size == 1) {
                val (atom, atomType) = parseSetAtom(rhs[0], env, line)
                expr = atom
                varType = atomType
            } else if (rhs.size == 3 && rhs[1] in ARITH_OPS) {
                val (leftAtom, leftType) = parseSetAtom(rhs[0], env, line, ScriptVarType.INT)
                val (rightAtom, rightType) = parseSetAtom(rhs[2], env, line, ScriptVarType.INT)
                if ((leftType != null && leftType != ScriptVarType.INT) ||
                    (rightType != null && rightType != ScriptVarType.INT)
                ) {
                    throw error(line, "arithmetic requires integer values or integer variables")
                }
                if ((rhs[1] == "/" || rhs[1] == "%") && rightAtom is IntLiteral && rightAtom.value == 0) {
                    throw error(line, "division by zero")
                }
                expr = BinaryOp(leftAtom, rhs[1], rightAtom)
                varType = ScriptVarType.INT
            } else {
                throw error(line, "invalid expression in 'set'")
            }
            if (varType != null) env[name] = varType
            return SetVarStep(line.number, name, expr)
        }

        private fun parseColor(line: SourceLine, words: List<String>, env: Map<String, ScriptVarType>): ScriptStep {
            if (words.size < 2) {
                throw error(line, "color requires RRGGBB and optional brightness from 1 through 100")
            }
            val (colorExpr, nextIdx) = parseColorExpr(words, 1, env, line)
            val (brightnessExpr, endIdx) = if (nextIdx < words.size) {
                parseBrightnessExpr(words, nextIdx, env, line)
            } else {
                IntLiteral(100) to nextIdx
            }
            if (endIdx != words.size) {
                throw error(line, "color requires RRGGBB and optional brightness from 1 through 100")
            }
            if (colorExpr is ColorLiteral && brightnessExpr is IntLiteral) {
                val parameters = TelinkProtocol.rgbParameters(colorExpr.red, colorExpr.green, colorExpr.blue, brightnessExpr.value)
                return LightCommand(
                    line.number,
                    "colour rgb #${colorExpr.red.hex()}${colorExpr.green.hex()}${colorExpr.blue.hex()}, brightness ${brightnessExpr.value}",
                    TelinkProtocol.COMMAND_RGB,
                    parameters,
                )
            }
            return DynamicColorStep(line.number, colorExpr, brightnessExpr)
        }

        private fun parseWhite(line: SourceLine, words: List<String>, env: Map<String, ScriptVarType>): ScriptStep {
            val arguments = words.drop(1).toMutableList()
            val usage = "white takes an optional brightness from 1 through 100"
            val first = arguments.firstOrNull()
            if (first != null && (first.endsWith("K") || first.endsWith("k"))) {
                // Older scripts and saved scenes name a temperature such as 4600K. The light has
                // only one visible white channel, so it is accepted and ignored.
                arguments.removeAt(0)
                val kelvin = first.dropLast(1)
                if (kelvin.isEmpty() || !kelvin.all { it in '0'..'9' }) {
                    throw error(line, "a white temperature from an older script must be whole kelvin such as 4600K")
                }
            }
            val brightnessExpr = if (arguments.isEmpty()) {
                IntLiteral(100)
            } else {
                val (expr, nextIdx) = parseBrightnessExpr(arguments, 0, env, line)
                if (nextIdx != arguments.size) throw error(line, usage)
                expr
            }
            if (brightnessExpr is IntLiteral) {
                return LightCommand(
                    line.number,
                    "white, brightness ${brightnessExpr.value}",
                    TelinkProtocol.COMMAND_WHITE,
                    TelinkProtocol.whiteParameters(brightnessExpr.value),
                )
            }
            return DynamicWhiteStep(line.number, brightnessExpr)
        }

        private fun parseWait(line: SourceLine, words: List<String>, env: Map<String, ScriptVarType>): ScriptStep {
            if (words.size >= 2 && words[1] == "until") {
                if (words.size != 3) throw error(line, "wait until must be written as 'wait until HH:MM'")
                val match = TIME_OF_DAY_PATTERN.matchEntire(words[2])
                    ?: throw error(line, "invalid time '${words[2]}'; use 24-hour HH:MM such as 07:00")
                val hour = match.groupValues[1].toInt()
                val minute = match.groupValues[2].toInt()
                if (hour > 23 || minute > 59) {
                    throw error(line, "invalid time '${words[2]}'; use 24-hour HH:MM such as 07:00")
                }
                return WaitUntilStep(line.number, hour, minute)
            }
            val (expr, nextIdx) = parseDurationExpr(words, 1, env, line)
            if (nextIdx != words.size) throw error(line, "wait requires one positive duration")
            return if (expr is DurationLiteral) WaitStep(line.number, expr.milliseconds) else DynamicWaitStep(line.number, expr)
        }

        private fun parseRainbow(line: SourceLine, words: List<String>, env: Map<String, ScriptVarType>): ScriptStep {
            val (expr, nextIdx) = parseDurationExpr(words, 1, env, line)
            if (nextIdx != words.size) throw error(line, "rainbow requires one positive duration per colour")
            return if (expr is DurationLiteral) RainbowStep(line.number, expr.milliseconds) else DynamicRainbowStep(line.number, expr)
        }

        private fun parseFade(
            line: SourceLine,
            words: List<String>,
            env: Map<String, ScriptVarType>,
            hasLightState: Boolean,
        ): FadeStep {
            val tail = words.drop(1)
            val relOver = tail.lastIndexOf("over")
            if (relOver <= 0 || relOver + 1 >= tail.size) {
                throw error(line, "fade requires 'over DURATION'")
            }
            val overIndex = relOver + 1
            val (durationExpr, durEnd) = parseDurationExpr(words, overIndex + 1, env, line)
            if (durEnd != words.size) throw error(line, "unexpected extra arguments after fade duration")

            val spec = words.subList(1, overIndex)
            if (spec.first() == "brightness") {
                if (!hasLightState && !allowImplicitFadeState) {
                    throw error(line, "'fade brightness' requires an earlier color, white, rainbow, or fade command")
                }
                if (spec.size < 2) {
                    throw error(line, "fade brightness requires a target brightness (1-100) or 'off'")
                }
                if (spec[1] == "off") {
                    if (spec.size != 2) throw error(line, "unexpected extra arguments after 'off'")
                    return FadeStep(line.number, "brightness", null, null, null, null, true, durationExpr, true)
                }
                val (endB, endIdx) = parseBrightnessExpr(spec, 1, env, line)
                if (endIdx != spec.size) throw error(line, "unexpected extra arguments in 'fade brightness'")
                return FadeStep(line.number, "brightness", null, null, null, endB, false, durationExpr, true)
            }

            val toIndex = spec.indexOf("to")
            if (toIndex >= 0) {
                if (toIndex == 0 || toIndex + 1 >= spec.size || "to" in spec.subList(toIndex + 1, spec.size)) {
                    throw error(line, "fade 'to' requires a start and end target")
                }
                val lhs = spec.subList(0, toIndex)
                val rhs = spec.subList(toIndex + 1, spec.size)
                if (lhs.first() == "white") {
                    val startB = if (lhs.size == 1) {
                        IntLiteral(100)
                    } else {
                        val (expr, idx) = parseBrightnessExpr(lhs, 1, env, line)
                        if (idx != lhs.size) throw error(line, "invalid start brightness in 'fade white'")
                        expr
                    }
                    if (rhs == listOf("off")) {
                        return FadeStep(line.number, "white", null, startB, null, null, true, durationExpr, false)
                    }
                    val (endB, rEnd) = parseBrightnessExpr(rhs, 0, env, line)
                    if (rEnd != rhs.size) throw error(line, "invalid end brightness in 'fade white'")
                    return FadeStep(line.number, "white", null, startB, null, endB, false, durationExpr, false)
                }

                val (startC, cIdx) = parseColorExpr(lhs, 0, env, line)
                val (startB, lEnd) = if (cIdx < lhs.size) parseBrightnessExpr(lhs, cIdx, env, line) else IntLiteral(100) to cIdx
                if (lEnd != lhs.size) throw error(line, "invalid start colour in 'fade'")
                if (rhs == listOf("off")) {
                    return FadeStep(line.number, "color", startC, startB, null, null, true, durationExpr, false)
                }
                val (endC, rCIdx) = parseColorExpr(rhs, 0, env, line)
                val (endB, rEnd) = if (rCIdx < rhs.size) parseBrightnessExpr(rhs, rCIdx, env, line) else IntLiteral(100) to rCIdx
                if (rEnd != rhs.size) throw error(line, "invalid end colour in 'fade'")
                return FadeStep(line.number, "color", startC, startB, endC, endB, false, durationExpr, false)
            }

            if (spec.first() == "white") {
                val endB = if (spec.size == 1) {
                    IntLiteral(100)
                } else {
                    val (expr, idx) = parseBrightnessExpr(spec, 1, env, line)
                    if (idx != spec.size) throw error(line, "invalid brightness in 'fade white'")
                    expr
                }
                return FadeStep(line.number, "white", null, null, null, endB, false, durationExpr, true)
            }

            val (endC, cIdx) = parseColorExpr(spec, 0, env, line)
            val (endB, specEnd) = if (cIdx < spec.size) parseBrightnessExpr(spec, cIdx, env, line) else IntLiteral(100) to cIdx
            if (specEnd != spec.size) throw error(line, "invalid colour or brightness in 'fade'")
            return FadeStep(line.number, "color", null, null, endC, endB, false, durationExpr, true)
        }

        /** Return a positive duration in whole milliseconds, rounding fractions up. */
        fun parseDuration(value: String, line: SourceLine): Long {
            var number = value.lowercase(Locale.ROOT)
            var multiplier = 1000.0
            for ((suffix, suffixMultiplier) in listOf("ms" to 1.0, "s" to 1000.0, "m" to 60_000.0)) {
                if (number.endsWith(suffix)) {
                    number = number.dropLast(suffix.length)
                    multiplier = suffixMultiplier
                    break
                }
            }
            val amount = number.toDoubleOrNull()
                ?: throw error(line, "wait must be a positive duration such as 250ms, 1s, or 2m")
            val milliseconds = amount * multiplier
            if (!(abs(milliseconds) <= Double.MAX_VALUE) || milliseconds <= 0.0 || milliseconds > Long.MAX_VALUE.toDouble()) {
                throw error(line, "wait must be a positive, finite duration")
            }
            return ceil(milliseconds).toLong().coerceAtLeast(1)
        }

        private fun containsLightCommand(steps: List<ScriptStep>): Boolean = steps.any { step ->
            step is LightCommand ||
                step is DynamicColorStep ||
                step is DynamicWhiteStep ||
                step is RainbowStep ||
                step is DynamicRainbowStep ||
                step is FadeStep ||
                (step is LoopStep && containsLightCommand(step.body)) ||
                (step is DynamicRepeatStep && containsLightCommand(step.body))
        }

        private fun containsDelay(steps: List<ScriptStep>): Boolean = steps.any { step ->
            step is WaitStep ||
                step is DynamicWaitStep ||
                step is WaitUntilStep ||
                step is RainbowStep ||
                step is DynamicRainbowStep ||
                step is FadeStep ||
                (step is LoopStep && containsDelay(step.body)) ||
                (step is DynamicRepeatStep && containsDelay(step.body))
        }

        private fun validateLoops(steps: List<ScriptStep>) {
            for (step in steps) {
                val body = when (step) {
                    is LoopStep -> step.body
                    is DynamicRepeatStep -> step.body
                    else -> continue
                }
                validateLoops(body)
                if (step is LoopStep && step.count == null && !containsDelay(body)) {
                    throw ScriptException("$source:${step.line}: an endless loop needs at least one wait command", step.line)
                }
            }
        }

        private fun error(line: SourceLine, message: String): ScriptException =
            ScriptException("$source:${line.number}: $message", line.number)
    }
}

private fun Int.hex(): String = toString(16).padStart(2, '0')
