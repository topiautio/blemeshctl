package io.github.topiautio.blemeshctl.script

/**
 * An edit for the text editor: put [replacement] in place of [start]..[end], then select
 * [selectionStart]..[selectionEnd] of the new text, the value to type over.
 */
data class TextInsertion(
    val start: Int,
    val end: Int,
    val replacement: String,
    val selectionStart: Int,
    val selectionEnd: Int,
) {
    fun applyTo(text: String): String = text.replaceRange(start, end, replacement)
}

/** Ready-made lines for the text editor's insert buttons, so a script can be built without knowing the syntax. */
object ScriptSnippets {
    /**
     * Add [block] at [cursor]: in place of an empty line, or else on a new line below the cursor's
     * line. It is indented like that line, one step deeper below a `repeat` or `loop` line, and its
     * first value, such as the colour of `color ff0000 100`, is selected.
     */
    fun insert(text: String, cursor: Int, block: Block): TextInsertion {
        val at = cursor.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', at - 1) + 1
        val lineEnd = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        val current = text.substring(lineStart, lineEnd)
        val lines = if (block is Block.Comment) listOf("# ") else ScriptBlocks.toText(listOf(block)).trimEnd('\n').split('\n')

        val blank = current.isBlank()
        val indentation = when {
            blank && current.isNotEmpty() && current.all { it == ' ' } -> current
            blank -> indentationAfter(text, lineStart)
            else -> indentationBelow(current)
        }
        val prefix = if (blank) "" else "\n"
        val replacement = prefix + lines.joinToString("\n") { indentation + it }
        val start = if (blank) lineStart else lineEnd
        val end = lineEnd

        val first = start + prefix.length + indentation.length
        val words = lines.first().split(' ')
        val valueIndex = when (block) {
            is Block.WaitUntil -> 2
            is Block.SetVar -> 3
            else -> 1
        }
        val value = words.getOrNull(valueIndex)?.removeSuffix(":")
        return if (value.isNullOrEmpty()) {
            val caret = start + replacement.length
            TextInsertion(start, end, replacement, caret, caret)
        } else {
            val offsetBefore = words.take(valueIndex).sumOf { it.length + 1 }
            val valueStart = first + offsetBefore
            TextInsertion(start, end, replacement, valueStart, valueStart + value.length)
        }
    }

    /** Offsets of source line [line], counted from 1 as error messages count them, without its line break; null past the end. */
    fun lineRange(text: String, line: Int): IntRange? {
        if (line < 1) return null
        var start = 0
        repeat(line - 1) {
            val next = text.indexOf('\n', start)
            if (next < 0) return null
            start = next + 1
        }
        val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        return start until end.let { if (it > start && text[it - 1] == '\r') it - 1 else it }
    }

    /** For an empty line: like the nearest line above with an instruction, one step deeper below a block line. */
    private fun indentationAfter(text: String, lineStart: Int): String {
        val above = text.substring(0, lineStart).split('\n').lastOrNull { line ->
            val content = line.trimStart(' ', '\t')
            content.isNotBlank() && !content.startsWith("#")
        } ?: return ""
        return indentationBelow(above)
    }

    /** The indentation for a line below [line]: the same, or one step deeper when [line] opens a block. */
    private fun indentationBelow(line: String): String {
        val own = line.takeWhile { it == ' ' }
        val content = line.trim()
        val opensBlock = content.endsWith(":") && !content.startsWith("#")
        return if (opensBlock) own + ScriptBlocks.INDENT else own
    }
}
