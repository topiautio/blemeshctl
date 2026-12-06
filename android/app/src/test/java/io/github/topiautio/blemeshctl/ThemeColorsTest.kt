package io.github.topiautio.blemeshctl

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

private val resources = File("src/main/res")

class ThemeColorsTests {
    private val day = colors("values")
    private val night = colors("values-night")
    private val black = colors("values", "colors_black.xml")

    @Test
    fun nightModeDefinesEveryColour() {
        // A colour missing from values-night silently stays light in dark mode.
        assertEquals(day.keys, night.keys)
    }

    @Test
    fun layoutsUseNamedColours() {
        val layouts = File(resources, "layout").listFiles { file -> file.extension == "xml" }.orEmpty()
        assertTrue(layouts.isNotEmpty())
        for (layout in layouts) {
            val elements = parse(layout).getElementsByTagName("*")
            for (index in 0 until elements.length) {
                val attributes = elements.item(index).attributes
                for (attribute in 0 until attributes.length) {
                    val node = attributes.item(attribute)
                    assertTrue(
                        "${layout.name}: ${node.nodeName}=\"${node.nodeValue}\" ignores dark mode",
                        !node.nodeValue.startsWith("#"),
                    )
                }
            }
        }
    }

    @Test
    fun textIsReadableInEveryTheme() {
        // Theme.BleMeshCtl.PureBlack keeps the night text colours on black backgrounds.
        val pureBlack = night + mapOf(
            "window_background" to black.getValue("black_background"),
            "status_background" to black.getValue("black_surface"),
            "editor_background" to black.getValue("black_surface"),
            "card_background" to black.getValue("black_surface"),
            "control_background" to black.getValue("black_background"),
        )
        val texts = listOf("text_primary", "text_secondary", "warning_text", "accent", "destructive")
        val backgrounds = listOf(
            "window_background",
            "status_background",
            "editor_background",
            "card_background",
            "control_background",
        )
        for ((mode, palette) in listOf("day" to day, "night" to night, "pure black" to pureBlack)) {
            for (text in texts) {
                for (background in backgrounds) {
                    val ratio = contrast(palette.getValue(text), palette.getValue(background))
                    assertTrue("$mode $text on $background is only $ratio:1", ratio >= 4.5)
                }
            }
            val onAccent = contrast(palette.getValue("on_accent"), palette.getValue("accent"))
            assertTrue("$mode on_accent on accent is only $onAccent:1", onAccent >= 4.5)
        }
    }

    @Test
    fun blockTextIsReadable() {
        // Blocks keep their night colours in the pure black theme.
        val kinds = listOf("block_light", "block_time", "block_repeat", "block_effect", "block_note")
        for ((mode, palette) in listOf("day" to day, "night" to night)) {
            for (kind in kinds) {
                // Accent is the Lisää tähän button at the bottom of a repeat.
                for (text in listOf("text_primary", "text_secondary", "warning_text", "accent")) {
                    val ratio = contrast(palette.getValue(text), palette.getValue(kind))
                    assertTrue("$mode $text on $kind is only $ratio:1", ratio >= 4.5)
                }
                // The edge draws the block's icon and outline, which need 3:1.
                val edge = contrast(palette.getValue("${kind}_edge"), palette.getValue(kind))
                assertTrue("$mode ${kind}_edge on $kind is only $edge:1", edge >= 3.0)
            }
        }
    }

    @Test
    fun pureBlackReplacesEveryThemedBackground() {
        // A background attribute the pure black theme forgets stays dark green on black.
        val styles = parse(File(resources, "values/styles.xml")).getElementsByTagName("style")
        fun items(name: String): Set<String> {
            val style = (0 until styles.length).map { styles.item(it) as Element }.single { it.getAttribute("name") == name }
            val items = style.getElementsByTagName("item")
            return (0 until items.length).map { (items.item(it) as Element).getAttribute("name") }.toSet()
        }
        val attrs = parse(File(resources, "values/attrs.xml")).getElementsByTagName("attr")
        val backgrounds = (0 until attrs.length).map { (attrs.item(it) as Element).getAttribute("name") }
            .filter { it.endsWith("Background") }
        assertTrue(backgrounds.isNotEmpty())
        assertTrue(items("Theme.BleMeshCtl").containsAll(backgrounds))
        assertTrue(items("Theme.BleMeshCtl.PureBlack").containsAll(backgrounds))
    }

    @Test
    fun iconsFollowTheTextColour() {
        // An icon without a tint draws white on the light theme; notification icons must stay white.
        val icons = File(resources, "drawable").listFiles { file ->
            file.name.startsWith("ic_") && !file.name.startsWith("ic_launcher") && !file.name.startsWith("ic_stat_")
        }.orEmpty()
        assertTrue(icons.isNotEmpty())
        for (icon in icons) {
            val root = parse(icon).documentElement
            assertEquals(icon.name, "vector", root.tagName)
            assertEquals(icon.name, "@color/text_primary", root.getAttribute("android:tint"))
        }
    }

    private fun colors(directory: String, file: String = "colors.xml"): Map<String, Int> {
        val elements = parse(File(resources, "$directory/$file")).getElementsByTagName("color")
        return (0 until elements.length).associate { index ->
            val element = elements.item(index) as Element
            element.getAttribute("name") to element.textContent.trim().removePrefix("#").toInt(16)
        }
    }

    private fun parse(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    /** WCAG 2 contrast ratio between two opaque RGB colours. */
    private fun contrast(first: Int, second: Int): Double {
        val a = luminance(first)
        val b = luminance(second)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private fun luminance(rgb: Int): Double {
        fun channel(shift: Int): Double {
            val value = (rgb shr shift and 0xff) / 255.0
            return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
