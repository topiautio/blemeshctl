package io.github.topiautio.blemeshctl

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LayoutStateTests {
    @Test
    fun switchesDoNotRestoreTheirOwnState() {
        // A switch shows a saved setting. Were Android to restore it when a screen is recreated, its
        // listener would change that setting; the automation cards share one id, so the last card's
        // position would also switch every other automation on or off.
        val switches = File("src/main/res/layout").listFiles { file -> file.extension == "xml" }.orEmpty().flatMap { layout ->
            val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(layout).getElementsByTagName("Switch")
            (0 until elements.length).map { layout.name to elements.item(it) as Element }
        }
        assertTrue(switches.any { (layout, _) -> layout == "item_automation.xml" })
        for ((layout, switch) in switches) {
            assertEquals("$layout: ${switch.getAttribute("android:id")}", "false", switch.getAttribute("android:saveEnabled"))
        }
    }
}
