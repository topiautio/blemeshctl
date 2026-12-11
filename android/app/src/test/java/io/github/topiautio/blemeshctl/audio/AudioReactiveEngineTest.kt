package io.github.topiautio.blemeshctl.audio

import io.github.topiautio.blemeshctl.protocol.Rgb
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioReactiveEngineTest {
    private fun sinePcm16(freqHz: Double, amplitude: Int = 16000, samples: Int = 800, rate: Int = 16000): ShortArray =
        ShortArray(samples) { i ->
            (amplitude * sin(2.0 * PI * freqHz * i / rate)).toInt().toShort()
        }

    @Test
    fun analyzePcm16MatchesPythonGoldenVectors() {
        val silence = AudioReactiveEngine.analyzePcm16(ShortArray(800), 16000)
        assertEquals(AudioFrame(0.0, 0.0, 0.0, 0.0), silence)

        val bass = AudioReactiveEngine.analyzePcm16(sinePcm16(120.0), 16000)
        assertEquals(0.34525373, bass.rms, 1e-6)
        assertEquals(0.30885225, bass.bass, 1e-6)
        assertEquals(0.12679875, bass.mid, 1e-6)
        assertEquals(0.02056779, bass.treble, 1e-6)
        assertTrue(bass.bass > bass.mid && bass.mid > bass.treble)

        val mid = AudioReactiveEngine.analyzePcm16(sinePcm16(1000.0), 16000)
        assertEquals(0.34525699, mid.rms, 1e-6)
        assertEquals(0.08109356, mid.bass, 1e-6)
        assertEquals(0.23336539, mid.mid, 1e-6)
        assertEquals(0.14253368, mid.treble, 1e-6)
        assertTrue(mid.mid > mid.bass && mid.mid > mid.treble)

        val treble = AudioReactiveEngine.analyzePcm16(sinePcm16(4000.0), 16000)
        assertEquals(0.34526698, treble.rms, 1e-6)
        assertEquals(0.02289757, treble.bass, 1e-6)
        assertEquals(0.11044087, treble.mid, 1e-6)
        assertEquals(0.23854014, treble.treble, 1e-6)
        assertTrue(treble.treble > treble.mid && treble.mid > treble.bass)
    }

    @Test
    fun mapperBandsRateLimitDeadbandAndSilenceMatchPython() {
        val mapper = AudioLightMapper(
            mode = AudioMode.BANDS,
            minBrightness = 5,
            maxBrightness = 100,
            smoothing = 0.5,
            minIntervalSeconds = 0.2,
            minChange = 6,
        )
        val bass = AudioReactiveEngine.analyzePcm16(sinePcm16(120.0), 16000)
        val treble = AudioReactiveEngine.analyzePcm16(sinePcm16(4000.0), 16000)
        val silent = AudioReactiveEngine.analyzePcm16(ShortArray(800), 16000)

        assertEquals(AudioCommand(255, 105, 17, 100), mapper.feed(bass, 0.0))
        assertNull(mapper.feed(treble, 0.1))
        assertEquals(AudioCommand(82, 115, 195, 100), mapper.feed(treble, 0.2))
        assertEquals(AudioCommand(82, 115, 195, 53), mapper.feed(silent, 0.4))

        val stats = mapper.stats()
        assertEquals(4, stats.framesAnalyzed)
        assertEquals(3, stats.commandsSent)
        assertEquals(1, stats.skippedRateLimit)
        assertEquals(0, stats.skippedDeadband)
        assertEquals(7.5, stats.effectiveHz, 1e-6)

        val mapper2 = AudioLightMapper(
            mode = AudioMode.PULSE,
            baseColor = Rgb(200, 100, 50),
            smoothing = 0.0,
            minIntervalSeconds = 0.2,
            minChange = 6,
        )
        val quiet = AudioFrame(0.001, 0.001, 0.001, 0.001)
        assertNotNull(mapper2.feed(quiet, 0.0))
        assertNull(mapper2.feed(quiet, 0.3))
        assertEquals(1, mapper2.skippedDeadband)
    }
}
