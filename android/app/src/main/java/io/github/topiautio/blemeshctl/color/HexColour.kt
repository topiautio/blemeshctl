package io.github.topiautio.blemeshctl.color

import java.util.Locale

/** A colour written as six hexadecimal digits, such as `FF8800`, the way scripts and the CLI write it. */
object HexColour {
    const val DIGITS = 6

    /** 0xRRGGBB for six hexadecimal digits with an optional leading `#`, or null for anything else. */
    fun parse(text: CharSequence): Int? {
        val digits = text.trim().removePrefix("#")
        if (digits.length != DIGITS || !digits.all(::isHexDigit)) return null
        return digits.toString().toInt(16)
    }

    /** `FF8800` for 0xFF8800. */
    fun format(rgb: Int): String = String.format(Locale.ROOT, "%06X", rgb and 0xFFFFFF)

    /** [text] without anything that cannot be part of a code, so a pasted `#ff8800` becomes `ff8800`. */
    fun clean(text: CharSequence): String = text.filter(::isHexDigit).toString()

    fun isHexDigit(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'

    fun rgb(colour: WheelRgb): Int = (colour.red shl 16) or (colour.green shl 8) or colour.blue

    fun wheelRgb(rgb: Int): WheelRgb = WheelRgb(rgb shr 16 and 0xFF, rgb shr 8 and 0xFF, rgb and 0xFF)
}
