package io.github.topiautio.blemeshctl.color

import io.github.topiautio.blemeshctl.protocol.Rgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DominantColorTests {
    @Test
    fun matchesSharedPythonGoldenVectors() {
        // 4x2 image: 5 dark grey pixels (20,20,20), 3 vivid orange pixels (240,120,10)
        val pixels = ByteArray(4 * 2 * 3)
        for (i in 0 until 5) {
            pixels[i * 3] = 20
            pixels[i * 3 + 1] = 20
            pixels[i * 3 + 2] = 20
        }
        for (i in 5 until 8) {
            pixels[i * 3] = 240.toByte()
            pixels[i * 3 + 1] = 120
            pixels[i * 3 + 2] = 10
        }
        assertEquals(Rgb(240, 120, 10), DominantColor.extract(4, 2, pixels))

        // ARGB int array path produces identical result
        val argb = IntArray(8) { idx ->
            if (idx < 5) (0xFF shl 24) or (20 shl 16) or (20 shl 8) or 20
            else (0xFF shl 24) or (240 shl 16) or (120 shl 8) or 10
        }
        assertEquals(Rgb(240, 120, 10), DominantColor.extractArgb(4, 2, argb))

        // Same 4-bit bucket averages channels accurately
        val sameBucket = byteArrayOf(0xF2.toByte(), 0x42, 0x10, 0xF8.toByte(), 0x48, 0x12)
        assertEquals(Rgb(245, 69, 17), DominantColor.extract(2, 1, sameBucket))
    }

    @Test
    fun rejectsEmptyOrTruncatedInputs() {
        assertThrows(IllegalArgumentException::class.java) { DominantColor.extract(0, 1, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { DominantColor.extract(2, 2, byteArrayOf(1, 2, 3)) }
    }
}
