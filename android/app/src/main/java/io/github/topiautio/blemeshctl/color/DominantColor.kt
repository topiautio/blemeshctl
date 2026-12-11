package io.github.topiautio.blemeshctl.color

import io.github.topiautio.blemeshctl.protocol.Rgb
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic dominant colour extraction from sampled image pixels.
 *
 * Mirrors `blemeshctl.imaging.dominant_color` in Python so shared test vectors match bit-for-bit.
 */
object DominantColor {
    fun extract(width: Int, height: Int, rgbBytes: ByteArray): Rgb {
        require(width > 0 && height > 0) { "image dimensions must be positive" }
        require(rgbBytes.size >= width * height * 3) { "image pixel buffer is smaller than width * height * 3" }
        val stepX = max(1, width / 64)
        val stepY = max(1, height / 64)
        val buckets = HashMap<Int, DoubleArray>()

        var y = 0
        while (y < height) {
            val rowOffset = y * width * 3
            var x = 0
            while (x < width) {
                val offset = rowOffset + x * 3
                val red = rgbBytes[offset].toInt() and 0xFF
                val green = rgbBytes[offset + 1].toInt() and 0xFF
                val blue = rgbBytes[offset + 2].toInt() and 0xFF
                accumulate(buckets, red, green, blue)
                x += stepX
            }
            y += stepY
        }
        return finish(buckets)
    }

    fun extractArgb(width: Int, height: Int, argbPixels: IntArray): Rgb {
        require(width > 0 && height > 0) { "image dimensions must be positive" }
        require(argbPixels.size >= width * height) { "pixel array is smaller than width * height" }
        val stepX = max(1, width / 64)
        val stepY = max(1, height / 64)
        val buckets = HashMap<Int, DoubleArray>()

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val argb = argbPixels[rowOffset + x]
                val red = (argb ushr 16) and 0xFF
                val green = (argb ushr 8) and 0xFF
                val blue = argb and 0xFF
                accumulate(buckets, red, green, blue)
                x += stepX
            }
            y += stepY
        }
        return finish(buckets)
    }

    private fun accumulate(buckets: HashMap<Int, DoubleArray>, red: Int, green: Int, blue: Int) {
        val mx = max(red, max(green, blue))
        val mn = min(red, min(green, blue))
        val sat = if (mx == 0) 0.0 else (mx - mn).toDouble() / mx.toDouble()
        val value = mx.toDouble() / 255.0
        val weight = 0.25 + 1.5 * sat * value
        val bucket = ((red ushr 4) shl 8) or ((green ushr 4) shl 4) or (blue ushr 4)
        val entry = buckets[bucket]
        if (entry == null) {
            buckets[bucket] = doubleArrayOf(weight, weight * red, weight * green, weight * blue)
        } else {
            entry[0] += weight
            entry[1] += weight * red
            entry[2] += weight * green
            entry[3] += weight * blue
        }
    }

    private fun finish(buckets: HashMap<Int, DoubleArray>): Rgb {
        var bestBucket = Int.MAX_VALUE
        var bestWeight = Double.NEGATIVE_INFINITY
        for ((bucket, entry) in buckets) {
            if (entry[0] > bestWeight || (entry[0] == bestWeight && bucket < bestBucket)) {
                bestWeight = entry[0]
                bestBucket = bucket
            }
        }
        val entry = buckets.getValue(bestBucket)
        val w = entry[0]
        return Rgb(
            min(255, max(0, (entry[1] / w + 0.5).toInt())),
            min(255, max(0, (entry[2] / w + 0.5).toInt())),
            min(255, max(0, (entry[3] / w + 0.5).toInt())),
        )
    }
}
