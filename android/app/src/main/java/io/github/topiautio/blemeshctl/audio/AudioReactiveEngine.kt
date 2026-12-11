package io.github.topiautio.blemeshctl.audio

import io.github.topiautio.blemeshctl.protocol.Rgb
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class AudioMode {
    BANDS,
    DRIFT,
    PULSE,
}

data class AudioFrame(
    val rms: Double,
    val bass: Double,
    val mid: Double,
    val treble: Double,
)

data class AudioCommand(
    val red: Int,
    val green: Int,
    val blue: Int,
    val brightness: Int,
)

data class AudioRateStats(
    val framesAnalyzed: Int,
    val commandsSent: Int,
    val skippedRateLimit: Int,
    val skippedDeadband: Int,
    val durationSeconds: Double,
    val effectiveHz: Double,
    val minSendMs: Double?,
    val avgSendMs: Double?,
    val maxSendMs: Double?,
)

/**
 * Pure JVM DSP and rate-limited light mapper mirroring Python `blemeshctl.audio`.
 */
object AudioReactiveEngine {
    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = 800
    const val DEFAULT_INTERVAL_SECONDS = 0.2
    const val MIN_INTERVAL_SECONDS = 0.08
    const val DEFAULT_SILENCE_THRESHOLD = 0.005

    fun analyzePcm16(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): AudioFrame {
        val n = samples.size
        if (n == 0 || sampleRate <= 0) return AudioFrame(0.0, 0.0, 0.0, 0.0)

        val dt = 1.0 / sampleRate
        val rcLp = 1.0 / (2.0 * PI * 250.0)
        val alphaLp = dt / (rcLp + dt)
        val rcHp = 1.0 / (2.0 * PI * 2000.0)
        val alphaHp = rcHp / (rcHp + dt)

        var lp = 0.0
        var hp = 0.0
        var prevX = 0.0
        var sumSq = 0.0
        var sumBass = 0.0
        var sumMid = 0.0
        var sumTreble = 0.0

        for (raw in samples) {
            val x = raw / 32768.0
            lp += alphaLp * (x - lp)
            hp = alphaHp * (hp + x - prevX)
            val mid = x - lp - hp
            prevX = x
            sumSq += x * x
            sumBass += lp * lp
            sumMid += mid * mid
            sumTreble += hp * hp
        }

        return AudioFrame(
            rms = min(1.0, sqrt(sumSq / n)),
            bass = min(1.0, sqrt(sumBass / n)),
            mid = min(1.0, sqrt(sumMid / n)),
            treble = min(1.0, sqrt(sumTreble / n)),
        )
    }

    internal fun hsvToRgbFloats(hueDeg: Double): Triple<Double, Double, Double> {
        val wrapped = ((hueDeg % 360.0) + 360.0) % 360.0
        val h = wrapped / 60.0
        val sector = h.toInt() % 6
        val f = h - h.toInt()
        val (r, g, b) = when (sector) {
            0 -> Triple(1.0, f, 0.0)
            1 -> Triple(1.0 - f, 1.0, 0.0)
            2 -> Triple(0.0, 1.0, f)
            3 -> Triple(0.0, 1.0 - f, 1.0)
            4 -> Triple(f, 0.0, 1.0)
            else -> Triple(1.0, 0.0, 1.0 - f)
        }
        return Triple(r * 255.0, g * 255.0, b * 255.0)
    }
}

class AudioLightMapper(
    private val mode: AudioMode = AudioMode.BANDS,
    private val baseColor: Rgb = Rgb(255, 136, 0),
    private val minBrightness: Int = 5,
    private val maxBrightness: Int = 100,
    private val smoothing: Double = 0.5,
    private val minIntervalSeconds: Double = AudioReactiveEngine.DEFAULT_INTERVAL_SECONDS,
    private val minChange: Int = 6,
    private val silenceThreshold: Double = AudioReactiveEngine.DEFAULT_SILENCE_THRESHOLD,
) {
    init {
        require(minBrightness in 1..100 && maxBrightness in minBrightness..100)
        require(smoothing in 0.0..0.95)
        require(minIntervalSeconds >= AudioReactiveEngine.MIN_INTERVAL_SECONDS)
        require(minChange in 0..255)
    }

    private var peak = 0.05
    private var hueDeg = 0.0
    private var emaRgb: Triple<Double, Double, Double>? = null
    private var emaBrightness: Double? = null
    private var lastSentTime: Double? = null
    private var lastSent: AudioCommand? = null

    var framesAnalyzed = 0
        private set
    var commandsSent = 0
        private set
    var skippedRateLimit = 0
        private set
    var skippedDeadband = 0
        private set

    private var firstTime: Double? = null
    private var lastTime: Double? = null
    private val latenciesMs = mutableListOf<Double>()

    fun feed(frame: AudioFrame, nowSeconds: Double): AudioCommand? {
        framesAnalyzed++
        if (firstTime == null) firstTime = nowSeconds
        lastTime = nowSeconds

        peak = max(0.05, max(frame.rms, peak * 0.96))
        val level = if (frame.rms < silenceThreshold) 0.0 else min(1.0, frame.rms / peak)
        val targetBrightness = minBrightness + level * (maxBrightness - minBrightness)

        val rawRgb = when {
            level == 0.0 -> emaRgb ?: Triple(baseColor.red.toDouble(), baseColor.green.toDouble(), baseColor.blue.toDouble())
            mode == AudioMode.PULSE -> Triple(baseColor.red.toDouble(), baseColor.green.toDouble(), baseColor.blue.toDouble())
            mode == AudioMode.BANDS -> {
                val bandPeak = max(max(frame.bass, frame.mid), max(frame.treble, 1e-6))
                Triple(
                    min(255.0, (frame.bass / bandPeak) * 255.0),
                    min(255.0, (frame.mid / bandPeak) * 255.0),
                    min(255.0, (frame.treble / bandPeak) * 255.0),
                )
            }
            else -> {
                hueDeg = (hueDeg + 8.0 + 28.0 * level) % 360.0
                AudioReactiveEngine.hsvToRgbFloats(hueDeg)
            }
        }

        val currentEma = emaRgb
        if (currentEma == null || emaBrightness == null) {
            emaRgb = rawRgb
            emaBrightness = targetBrightness
        } else {
            val alpha = 1.0 - smoothing
            emaRgb = Triple(
                alpha * rawRgb.first + smoothing * currentEma.first,
                alpha * rawRgb.second + smoothing * currentEma.second,
                alpha * rawRgb.third + smoothing * currentEma.third,
            )
            emaBrightness = alpha * targetBrightness + smoothing * emaBrightness!!
        }

        val rgb = emaRgb!!
        val qr = (rgb.first + 0.5).toInt().coerceIn(0, 255)
        val qg = (rgb.second + 0.5).toInt().coerceIn(0, 255)
        val qb = (rgb.third + 0.5).toInt().coerceIn(0, 255)
        val qbright = (emaBrightness!! + 0.5).toInt().coerceIn(minBrightness, maxBrightness)
        val candidate = AudioCommand(qr, qg, qb, qbright)

        val prevTime = lastSentTime
        if (prevTime != null && (nowSeconds - prevTime) + 1e-9 < minIntervalSeconds) {
            skippedRateLimit++
            return null
        }

        val prev = lastSent
        if (prev != null) {
            val delta = max(
                max(abs(candidate.red - prev.red), abs(candidate.green - prev.green)),
                max(abs(candidate.blue - prev.blue), abs(candidate.brightness - prev.brightness)),
            )
            if (delta < minChange) {
                skippedDeadband++
                return null
            }
        }

        lastSentTime = nowSeconds
        lastSent = candidate
        commandsSent++
        return candidate
    }

    fun recordSend(latencyMs: Double) {
        latenciesMs += latencyMs
    }

    fun stats(durationSeconds: Double? = null): AudioRateStats {
        val duration = when {
            durationSeconds != null -> max(0.0, durationSeconds)
            firstTime != null && lastTime != null -> max(0.0, lastTime!! - firstTime!!)
            else -> 0.0
        }
        val sent = if (latenciesMs.isNotEmpty()) latenciesMs.size else commandsSent
        val hz = if (duration > 0.0 && sent > 0) sent / duration else 0.0
        return AudioRateStats(
            framesAnalyzed = framesAnalyzed,
            commandsSent = commandsSent,
            skippedRateLimit = skippedRateLimit,
            skippedDeadband = skippedDeadband,
            durationSeconds = duration,
            effectiveHz = hz,
            minSendMs = latenciesMs.minOrNull(),
            avgSendMs = if (latenciesMs.isNotEmpty()) latenciesMs.average() else null,
            maxSendMs = latenciesMs.maxOrNull(),
        )
    }
}
