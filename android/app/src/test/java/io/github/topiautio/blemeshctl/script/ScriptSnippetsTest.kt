package io.github.topiautio.blemeshctl.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScriptSnippetsTests {
    /** The text after the insert, with the selection in brackets. */
    private fun insert(text: String, cursor: Int, block: Block): String {
        val insertion = ScriptSnippets.insert(text, cursor, block)
        val result = insertion.applyTo(text)
        return result.substring(0, insertion.selectionStart) + "[" +
            result.substring(insertion.selectionStart, insertion.selectionEnd) + "]" +
            result.substring(insertion.selectionEnd)
    }

    @Test
    fun fillsAnEmptyScriptAndSelectsTheFirstValue() {
        assertEquals("color [ff0000] 100", insert("", 0, Block.Colour(0xFF0000)))
        assertEquals("white [100]", insert("", 0, Block.White()))
        assertEquals("rainbow [100ms]", insert("", 0, Block.Rainbow(100)))
    }

    @Test
    fun addsALineBelowTheCursorsLine() {
        assertEquals("on\nwait [1s]", insert("on", 2, Block.Wait(1000)))
        // From the middle of a line too, so the line is not split.
        assertEquals("on\nwhite [100]\noff", insert("on\noff", 1, Block.White()))
        assertEquals("on\noff[]", insert("on", 0, Block.Off))
    }

    @Test
    fun indentsBelowABlockLineAndKeepsTheIndentationInsideOne() {
        assertEquals("repeat 3:\n  on[]", insert("repeat 3:", 0, Block.On))
        assertEquals("repeat 3:\n  on\n  off[]", insert("repeat 3:\n  on", 14, Block.Off))
        // The cursor is on the loop line, so the new wait goes first inside the loop.
        assertEquals("loop:\n  wait [1s]\n  wait 1s\n# a note:\non", insert("loop:\n  wait 1s\n# a note:\non", 3, Block.Wait(1000)))
        // A comment that ends with a colon does not open a block.
        assertEquals("# note:\noff[]", insert("# note:", 7, Block.Off))
    }

    @Test
    fun fillsAnEmptyLineLikeTheLineAbove() {
        assertEquals("repeat 3:\n  on\n  wait [1s]\noff", insert("repeat 3:\n  on\n\noff", 15, Block.Wait(1000)))
        assertEquals("loop:\n  # first\n  on[]", insert("loop:\n  # first\n", 16, Block.On))
        // Spaces typed on the empty line are kept.
        assertEquals("repeat 3:\n    on[]\noff", insert("repeat 3:\n    \noff", 12, Block.On))
    }

    @Test
    fun insertsContainersWithAWaitInside() {
        assertEquals("on\nrepeat [3]:\n  wait 1s", insert("on", 2, Block.Repeat(3, listOf(Block.Wait(1000)))))
        assertEquals("repeat 2:\n  loop:\n    wait 1s[]", insert("repeat 2:", 9, Block.Forever(listOf(Block.Wait(1000)))))
    }

    @Test
    fun aCommentLeavesTheCursorAfterTheHash() {
        assertEquals("on\n# []", insert("on", 2, Block.Comment("")))
    }

    @Test
    fun findsLinesAsErrorMessagesCountThem() {
        val text = "on\r\noff\n\nwhite"
        assertEquals(0 until 2, ScriptSnippets.lineRange(text, 1))
        assertEquals(4 until 7, ScriptSnippets.lineRange(text, 2))
        assertEquals(8 until 8, ScriptSnippets.lineRange(text, 3))
        assertEquals(9 until 14, ScriptSnippets.lineRange(text, 4))
        assertNull(ScriptSnippets.lineRange(text, 5))
        assertNull(ScriptSnippets.lineRange(text, 0))
    }
}
