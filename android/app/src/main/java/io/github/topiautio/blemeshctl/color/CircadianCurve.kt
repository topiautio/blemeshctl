package io.github.topiautio.blemeshctl.color

import io.github.topiautio.blemeshctl.protocol.Rgb
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

data class CircadianState(
    val kelvin: Int,
    val rgb: Rgb,
    val brightness: Int,
    val phase: String,
    val sunriseMinute: Int,
    val sunsetMinute: Int,
)

/**
 * Circadian time-of-day colour temperature approximation and NOAA solar calculator.
 *
 * Mirrors `blemeshctl.circadian` in Python so shared test vectors match bit-for-bit.
 * Uses RGB commands because the tested Briloner light has no usable warm-white LED channel.
 */
object CircadianCurve {
    fun kelvinToRgb(kelvin: Int): Rgb {
        val clamped = min(10_000, max(1500, kelvin))
        val temp = clamped / 100.0

        val red: Double
        val green: Double
        val blue: Double

        if (temp <= 66.0) {
            red = 255.0
            green = 99.4708025861 * ln(temp) - 161.1195681661
            blue = if (temp <= 19.0) {
                0.0
            } else {
                138.5177312231 * ln(temp - 10.0) - 305.0447927307
            }
        } else {
            red = 329.698727446 * (temp - 60.0).pow(-0.1332047592)
            green = 288.1221695283 * (temp - 60.0).pow(-0.0755148492)
            blue = 255.0
        }

        fun clampByte(v: Double): Int = min(255, max(0, (v + 0.5).toInt()))
        return Rgb(clampByte(red), clampByte(green), clampByte(blue))
    }

    fun solarTimes(
        year: Int,
        month: Int,
        day: Int,
        lat: Double,
        lon: Double,
        utcOffsetMinutes: Int,
    ): Pair<Int, Int> {
        require(lat in -90.0..90.0) { "latitude must be between -90 and 90" }
        require(lon in -180.0..180.0) { "longitude must be between -180 and 180" }

        val dayOfYear = LocalDate.of(year, month, day).dayOfYear
        val gamma = (2.0 * PI / 365.0) * (dayOfYear - 1 + 0.5)
        val eqtime = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) -
                0.032077 * sin(gamma) -
                0.014615 * cos(2.0 * gamma) -
                0.040849 * sin(2.0 * gamma)
            )
        val decl = 0.006918 -
            0.399912 * cos(gamma) +
            0.070257 * sin(gamma) -
            0.006758 * cos(2.0 * gamma) +
            0.000907 * sin(2.0 * gamma) -
            0.002697 * cos(3.0 * gamma) +
            0.00148 * sin(3.0 * gamma)

        val latRad = Math.toRadians(lat)
        val denom = cos(latRad) * cos(decl)
        val zenith = Math.toRadians(90.833)
        val cosHa = if (abs(denom) < 1e-12) {
            if (lat * decl >= 0) -2.0 else 2.0
        } else {
            (cos(zenith) / denom) - tan(latRad) * tan(decl)
        }

        if (cosHa < -1.0) return 0 to 1440
        if (cosHa > 1.0) return 720 to 720

        val haDeg = Math.toDegrees(acos(cosHa))
        val sunriseUtc = 720.0 - 4.0 * (lon + haDeg) - eqtime
        val sunsetUtc = 720.0 - 4.0 * (lon - haDeg) - eqtime
        var sunriseLocal = min(1440, max(0, (sunriseUtc + utcOffsetMinutes + 0.5).toInt()))
        var sunsetLocal = min(1440, max(0, (sunsetUtc + utcOffsetMinutes + 0.5).toInt()))
        if (sunsetLocal < sunriseLocal) {
            val tmp = sunriseLocal
            sunriseLocal = sunsetLocal
            sunsetLocal = tmp
        }
        return sunriseLocal to sunsetLocal
    }

    fun evaluate(
        minuteOfDay: Double,
        sunriseMin: Int = 390,
        sunsetMin: Int = 1170,
        minKelvin: Int = 2200,
        maxKelvin: Int = 6000,
        minBrightness: Int = 25,
        maxBrightness: Int = 100,
    ): CircadianState {
        require(minKelvin <= maxKelvin) { "minKelvin must not exceed maxKelvin" }
        require(minBrightness in 1..maxBrightness && maxBrightness <= 100) { "invalid brightness bounds" }
        require(sunriseMin in 0..sunsetMin && sunsetMin <= 1440) { "sunrise must not be after sunset" }

        val minute = ((minuteOfDay % 1440.0) + 1440.0) % 1440.0
        val dawnStart = sunriseMin - 30.0
        val noon = (sunriseMin + sunsetMin) / 2.0
        val morningEnd = min(sunriseMin + 90.0, noon)
        val duskStart = max(sunsetMin - 90.0, noon)
        val eveningEnd = sunsetMin + 120.0

        val factor: Double
        val phase: String
        when {
            minute < dawnStart || minute >= eveningEnd -> {
                factor = 0.0
                phase = "night"
            }
            minute < morningEnd -> {
                val t = (minute - dawnStart) / max(1.0, morningEnd - dawnStart)
                factor = 0.5 * (1.0 - cos(PI * t))
                phase = "morning"
            }
            minute < duskStart -> {
                factor = 1.0
                phase = "day"
            }
            else -> {
                val t = (minute - duskStart) / max(1.0, eveningEnd - duskStart)
                factor = 0.5 * (1.0 + cos(PI * t))
                phase = "evening"
            }
        }

        val kelvin = (minKelvin + (maxKelvin - minKelvin) * factor + 0.5).toInt()
        val brightness = min(100, max(1, (minBrightness + (maxBrightness - minBrightness) * factor + 0.5).toInt()))
        return CircadianState(
            kelvin = kelvin,
            rgb = kelvinToRgb(kelvin),
            brightness = brightness,
            phase = phase,
            sunriseMinute = sunriseMin,
            sunsetMinute = sunsetMin,
        )
    }
}
