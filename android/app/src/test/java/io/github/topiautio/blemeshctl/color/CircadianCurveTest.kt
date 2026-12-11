package io.github.topiautio.blemeshctl.color

import io.github.topiautio.blemeshctl.protocol.Rgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CircadianCurveTests {
    @Test
    fun kelvinToRgbMatchesSharedPythonVectors() {
        val vectors = mapOf(
            1500 to Rgb(255, 108, 0),
            2200 to Rgb(255, 146, 39),
            2700 to Rgb(255, 167, 87),
            4000 to Rgb(255, 206, 166),
            6000 to Rgb(255, 246, 237),
            6500 to Rgb(255, 254, 250),
            8000 to Rgb(221, 230, 255),
        )
        for ((kelvin, expected) in vectors) {
            assertEquals("kelvin $kelvin", expected, CircadianCurve.kelvinToRgb(kelvin))
        }
    }

    @Test
    fun curveAndSolarTimesMatchPythonBehavior() {
        val night = CircadianCurve.evaluate(120.0)
        assertEquals(2200, night.kelvin)
        assertEquals(25, night.brightness)
        assertEquals("night", night.phase)

        val day = CircadianCurve.evaluate(780.0)
        assertEquals(6000, day.kelvin)
        assertEquals(100, day.brightness)
        assertEquals("day", day.phase)

        val (sr, ss) = CircadianCurve.solarTimes(2026, 6, 21, 60.1699, 24.9384, 180)
        assertTrue(sr in 200..260)
        assertTrue(ss in 1340..1410)
        assertEquals(0 to 1440, CircadianCurve.solarTimes(2026, 6, 21, 69.6492, 18.9553, 120))
        assertEquals(720 to 720, CircadianCurve.solarTimes(2026, 12, 21, 69.6492, 18.9553, 60))
    }
}
