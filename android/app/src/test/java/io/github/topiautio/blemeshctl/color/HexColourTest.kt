package io.github.topiautio.blemeshctl.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HexColourTests {
    @Test
    fun parsesSixDigitsInEitherCaseWithOrWithoutHash() {
        assertEquals(0xFF8800, HexColour.parse("FF8800"))
        assertEquals(0xFF8800, HexColour.parse("ff8800"))
        assertEquals(0xFF8800, HexColour.parse("#ff8800"))
        assertEquals(0x00FF00, HexColour.parse(" 00ff00 "))
        assertEquals(0x402010, HexColour.parse("402010"))
    }

    @Test
    fun refusesAnythingButSixHexDigits() {
        for (text in listOf("", "#", "ff880", "ff88000", "gg0000", "f80", "ff 880", "#ff88", "0xff8800")) {
            assertNull(text, HexColour.parse(text))
        }
    }

    @Test
    fun formatsSixUpperCaseDigits() {
        assertEquals("FF8800", HexColour.format(0xFF8800))
        assertEquals("00000A", HexColour.format(0x00000A))
        // Only the RGB bits count, so an opaque Android colour formats the same.
        assertEquals("123456", HexColour.format(0xFF123456.toInt()))
    }

    @Test
    fun cleaningKeepsOnlyHexDigits() {
        assertEquals("ff8800", HexColour.clean("#ff8800"))
        assertEquals("AB12", HexColour.clean("A-B 1/2"))
        assertEquals("", HexColour.clean("xyz#"))
    }

    @Test
    fun convertsToAndFromWheelColours() {
        assertEquals(WheelRgb(0x40, 0x20, 0x10), HexColour.wheelRgb(0x402010))
        assertEquals(0x402010, HexColour.rgb(WheelRgb(0x40, 0x20, 0x10)))
        for (rgb in listOf(0x000000, 0xFFFFFF, 0xFF8800, 0x0A0B0C)) {
            assertEquals(rgb, HexColour.rgb(HexColour.wheelRgb(rgb)))
        }
    }
}
