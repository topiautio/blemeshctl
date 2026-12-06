package io.github.topiautio.blemeshctl.script

import io.github.topiautio.blemeshctl.protocol.TelinkProtocol
import java.math.BigDecimal
import java.util.Locale

/** One step of a script in the block editor. Values are checked here, so every block writes a valid line. */
sealed interface Block {
    data object On : Block

    data object Off : Block

    /** `color rrggbb brightness`, with [rgb] as 0xRRGGBB. */
    data class Colour(val rgb: Int, val brightness: Int = 100) : Block {
        init {
            require(rgb in 0..0xFFFFFF) { "colour must be 0xRRGGBB" }
            require(brightness in 1..100) { "brightness must be from 1 through 100" }
        }
    }

    data class White(val brightness: Int = 100) : Block {
        init {
            require(brightness in 1..100) { "brightness must be from 1 through 100" }
        }
    }

    data class Wait(val millis: Long) : Block {
        init {
            require(millis > 0) { "a wait must be positive" }
        }
    }

    /** One sweep through every colour, [millis] on each. */
    data class Rainbow(val millis: Long) : Block {
        init {
            require(millis > 0) { "a rainbow step must be positive" }
        }
    }

    /** A `#` line: a note that sends nothing. */
    data class Comment(val text: String) : Block

    /** A block with other blocks inside it. */
    sealed interface Container : Block {
        val body: List<Block>

        fun withBody(body: List<Block>): Container
    }

    /** `repeat N:` */
    data class Repeat(val count: Int, override val body: List<Block> = emptyList()) : Container {
        init {
            require(count > 0) { "a repeat count must be positive" }
        }

        override fun withBody(body: List<Block>): Repeat = copy(body = body)
    }

    /** `loop:`, which runs until the script is stopped. */
    data class Forever(override val body: List<Block> = emptyList()) : Container {
        override fun withBody(body: List<Block>): Forever = copy(body = body)
    }
}

/** A place between blocks: before the block at [index] in the body of the container at [parent], or at the top level when [parent] is empty. */
data class Slot(val parent: List<Int>, val index: Int)

/** The blocks after an edit, and where the edited block now is. */
data class BlockEdit(val blocks: List<Block>, val path: List<Int>)

/** One line of the block editor, in reading order; [depth] is how many containers it is inside. */
sealed interface BlockRow {
    val depth: Int

    /** A block; for a container, its first line. */
    data class Line(val path: List<Int>, val block: Block, override val depth: Int) : BlockRow

    /** The inside of a container that has nothing in it yet. */
    data class Empty(val container: List<Int>, override val depth: Int) : BlockRow

    /** The last line of a container, below everything inside it. */
    data class End(val container: List<Int>, val block: Block.Container, override val depth: Int) : BlockRow
}

/** Something that stops the script from running. [path] is the block to fix, or null for the whole script. */
data class BlockProblem(val path: List<Int>?, val kind: Kind) {
    enum class Kind {
        /** No blocks at all, comments aside. */
        EMPTY_SCRIPT,

        /** Nothing would change the light: no on, off, colour, white or rainbow. */
        NO_LIGHT_COMMAND,

        /** A repeat or forever block with nothing inside, comments aside. */
        EMPTY_BODY,

        /** A forever block with no wait or rainbow inside, which would flood the light. */
        ENDLESS_WITHOUT_WAIT,
    }
}

/**
 * Converts between `.blemesh` text and blocks, and edits blocks.
 *
 * [fromText] reads the same syntax as [BleMeshScript.parse], line for line through
 * [BleMeshScript.parseLine], with the same messages. It also accepts a script that is still being
 * built: an empty repeat, or no light command yet. [problems] lists what has to change before the
 * script can run; when it is empty, [toText] gives a script that [BleMeshScript.parse] accepts.
 * Blank lines and the ignored kelvin of `white 4600K` do not survive the trip through blocks.
 */
object ScriptBlocks {
    const val INDENT = "  "

    private val WHITESPACE = Regex("\\s+")
    private val LINE_BREAKS = Regex("[\\r\\n]+")

    // Reading text.

    fun fromText(text: String, source: String = "<script>"): List<Block> = Reader(source).read(text)

    private class Frame(
        /** The indentation of the lines inside, or null while a new container waits for its first line. */
        var indentation: Int?,
        val headerIndentation: Int,
        val count: Int?,
    ) {
        val body = mutableListOf<Block>()

        fun container(): Block = if (count == null) Block.Forever(body.toList()) else Block.Repeat(count, body.toList())

        /** Comments indented at least this much belong inside. */
        fun commentIndentation(): Int = indentation ?: (headerIndentation + 1)
    }

    private class PendingComment(val indentation: Int, val text: String)

    private class Reader(private val source: String) {
        private val stack = mutableListOf(Frame(0, -1, null))
        private val comments = mutableListOf<PendingComment>()
        private var seenInstruction = false

        fun read(text: String): List<Block> {
            text.splitToSequence('\n').forEachIndexed { index, rawLine -> readLine(index + 1, rawLine.removeSuffix("\r")) }
            closeFrames(keep = 1, lineFrame = 0)
            return stack.single().body.toList()
        }

        private fun readLine(number: Int, raw: String) {
            val contentStart = raw.indexOfFirst { it != ' ' && it != '\t' }
            if (contentStart < 0) return
            val content = raw.substring(contentStart).trimEnd()
            val indentation = raw.substring(0, contentStart)
            if (content.startsWith("#")) {
                comments += PendingComment(indentation.length, content.removePrefix("#").trim())
                return
            }
            if ('\t' in indentation) throw error(number, "tabs are not supported for indentation")
            val indent = indentation.length
            if (!seenInstruction && indent != 0) throw error(number, "the first instruction must not be indented")
            seenInstruction = true

            val top = stack.last()
            if (top.indentation == null && indent > top.headerIndentation) top.indentation = indent
            // A container with nothing inside closes as soon as a line is not indented below it.
            var keep = stack.size
            while (keep > 1 && (stack[keep - 1].indentation ?: Int.MAX_VALUE) > indent) keep--
            closeFrames(keep, lineFrame = keep - 1)
            if (stack.last().indentation != indent) {
                throw error(number, "unexpected indentation; indent only below a loop or repeat block")
            }

            when (val parsed = BleMeshScript.parseLine(content, source, number)) {
                is ScriptLine.Header -> stack += Frame(null, indent, parsed.count)
                is ScriptLine.Instruction -> stack.last().body += instruction(content)
            }
        }

        /**
         * Close every frame above [keep], placing waiting comments first: a comment goes in the
         * innermost closing container it is indented into, or else beside the next line in
         * [lineFrame]. Comments keep their order, so a later one never goes deeper than an earlier.
         */
        private fun closeFrames(keep: Int, lineFrame: Int) {
            var deepest = stack.lastIndex
            val targets = comments.map { comment ->
                var target = deepest
                while (target > lineFrame && stack[target].commentIndentation() > comment.indentation) target--
                deepest = target
                target
            }
            // From the inside out, so a comment lands after the containers that close inside its frame.
            var next = 0
            for (frame in stack.lastIndex downTo lineFrame) {
                while (next < comments.size && targets[next] == frame) {
                    stack[frame].body += Block.Comment(comments[next++].text)
                }
                if (frame >= keep) {
                    val closed = stack.removeAt(frame)
                    stack.last().body += closed.container()
                }
            }
            comments.clear()
        }

        private fun error(number: Int, message: String) = ScriptException("$source:$number: $message", number)
    }

    /** The block for a line that [BleMeshScript.parseLine] has accepted. */
    private fun instruction(content: String): Block {
        val words = content.split(WHITESPACE)
        return when (words.first()) {
            "on" -> Block.On
            "off" -> Block.Off
            "color" -> {
                val rgb = TelinkProtocol.parseRgb(words[1])
                Block.Colour((rgb.red shl 16) or (rgb.green shl 8) or rgb.blue, words.getOrNull(2)?.toInt() ?: 100)
            }
            // An older script's temperature, such as 4600K, is ignored by the light and dropped here.
            "white" -> Block.White(words.drop(1).lastOrNull { !it.endsWith("K") && !it.endsWith("k") }?.toInt() ?: 100)
            "wait" -> Block.Wait(checkNotNull(BleMeshScript.durationMillis(words[1])))
            "rainbow" -> Block.Rainbow(checkNotNull(BleMeshScript.durationMillis(words[1])))
            else -> error("unexpected instruction ${words.first()}")
        }
    }

    // Writing text.

    /** The script with two spaces of indentation per container, ending in a line break. */
    fun toText(blocks: List<Block>): String = buildString { write(blocks, 0) }

    private fun StringBuilder.write(blocks: List<Block>, depth: Int) {
        for (block in blocks) {
            repeat(depth) { append(INDENT) }
            append(line(block)).append('\n')
            if (block is Block.Container) write(block.body, depth + 1)
        }
    }

    /** One block's own line, without indentation. */
    fun line(block: Block): String = when (block) {
        Block.On -> "on"
        Block.Off -> "off"
        is Block.Colour -> String.format(Locale.ROOT, "color %06x %d", block.rgb, block.brightness)
        is Block.White -> "white ${block.brightness}"
        is Block.Wait -> "wait ${formatDuration(block.millis)}"
        is Block.Rainbow -> "rainbow ${formatDuration(block.millis)}"
        is Block.Repeat -> "repeat ${block.count}:"
        is Block.Forever -> "loop:"
        is Block.Comment -> commentText(block.text).let { if (it.isEmpty()) "#" else "# $it" }
    }

    /** A comment's text on one line: a line break in it would end the comment. */
    fun commentText(text: String): String = text.replace(LINE_BREAKS, " ").trim()

    /** The shortest of `2m`, `1s`, `1.5s` or `250ms` that reads back as exactly [millis]. */
    fun formatDuration(millis: Long): String {
        require(millis > 0) { "a duration must be positive" }
        val candidates = buildList {
            if (millis % 60_000 == 0L) add("${millis / 60_000}m")
            if (millis % 1000 == 0L) add("${millis / 1000}s")
            if (millis < 1000) add("${millis}ms")
            add(BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString() + "s")
        }
        return candidates.firstOrNull { BleMeshScript.durationMillis(it) == millis } ?: "${millis}ms"
    }

    // Checking.

    fun problems(blocks: List<Block>): List<BlockProblem> {
        val problems = mutableListOf<BlockProblem>()
        fun check(blocks: List<Block>, parent: List<Int>) {
            blocks.forEachIndexed { index, block ->
                if (block !is Block.Container) return@forEachIndexed
                val path = parent + index
                if (block.body.none { it !is Block.Comment }) {
                    problems += BlockProblem(path, BlockProblem.Kind.EMPTY_BODY)
                } else if (block is Block.Forever && !containsDelay(block.body)) {
                    problems += BlockProblem(path, BlockProblem.Kind.ENDLESS_WITHOUT_WAIT)
                }
                check(block.body, path)
            }
        }
        if (blocks.none { it !is Block.Comment }) return listOf(BlockProblem(null, BlockProblem.Kind.EMPTY_SCRIPT))
        check(blocks, emptyList())
        if (!containsLightCommand(blocks)) problems += BlockProblem(null, BlockProblem.Kind.NO_LIGHT_COMMAND)
        return problems
    }

    private fun containsDelay(blocks: List<Block>): Boolean = blocks.any { block ->
        block is Block.Wait || block is Block.Rainbow || (block is Block.Container && containsDelay(block.body))
    }

    private fun containsLightCommand(blocks: List<Block>): Boolean = blocks.any { block ->
        when (block) {
            Block.On, Block.Off, is Block.Colour, is Block.White, is Block.Rainbow -> true
            is Block.Container -> containsLightCommand(block.body)
            else -> false
        }
    }

    // Editing. Paths are indexes from the top level down; every edit returns new lists.

    fun get(blocks: List<Block>, path: List<Int>): Block {
        require(path.isNotEmpty()) { "a block path cannot be empty" }
        var current = blocks
        for (index in path.dropLast(1)) {
            current = (current[index] as Block.Container).body
        }
        return current[path.last()]
    }

    /** The body of the container at [parent], or the top level for an empty path. */
    fun body(blocks: List<Block>, parent: List<Int>): List<Block> =
        if (parent.isEmpty()) blocks else (get(blocks, parent) as Block.Container).body

    fun insert(blocks: List<Block>, slot: Slot, block: Block): BlockEdit {
        val edited = editBody(blocks, slot.parent) { body ->
            require(slot.index in 0..body.size) { "no place ${slot.index} in a body of ${body.size}" }
            body.toMutableList().apply { add(slot.index, block) }
        }
        return BlockEdit(edited, slot.parent + slot.index)
    }

    fun remove(blocks: List<Block>, path: List<Int>): List<Block> =
        editBody(blocks, path.dropLast(1)) { body -> body.toMutableList().apply { removeAt(path.last()) } }

    fun replace(blocks: List<Block>, path: List<Int>, block: Block): List<Block> =
        editBody(blocks, path.dropLast(1)) { body -> body.toMutableList().apply { set(path.last(), block) } }

    /** A copy of the block at [path] just below it. */
    fun duplicate(blocks: List<Block>, path: List<Int>): BlockEdit =
        insert(blocks, Slot(path.dropLast(1), path.last() + 1), get(blocks, path))

    /** Whether a block at [path] could be put at [slot]: a container cannot go inside itself. */
    fun canMove(path: List<Int>, slot: Slot): Boolean =
        !(slot.parent.size >= path.size && slot.parent.subList(0, path.size) == path)

    /** Take the block at [path] and put it at [slot], which is counted before the block is taken out. Null when [canMove] is false. */
    fun move(blocks: List<Block>, path: List<Int>, slot: Slot): BlockEdit? {
        if (!canMove(path, slot)) return null
        val block = get(blocks, path)
        val removed = remove(blocks, path)
        // Taking the block out shifts later places in the same body, and the containers after it.
        val parent = path.dropLast(1)
        val taken = path.last()
        val depth = parent.size
        val target = when {
            slot.parent == parent && slot.index > taken -> slot.copy(index = slot.index - 1)
            slot.parent.size > depth && slot.parent.subList(0, depth) == parent && slot.parent[depth] > taken ->
                slot.copy(parent = slot.parent.toMutableList().also { it[depth]-- })
            else -> slot
        }
        return insert(removed, target, block)
    }

    /** One line up in reading order: past the block above, into the end of a container above, or out of the top of its own. */
    fun moveUp(blocks: List<Block>, path: List<Int>): BlockEdit? {
        val parent = path.dropLast(1)
        val index = path.last()
        if (index > 0) {
            val above = body(blocks, parent)[index - 1]
            return if (above is Block.Container) {
                move(blocks, path, Slot(parent + (index - 1), above.body.size))
            } else {
                move(blocks, path, Slot(parent, index - 1))
            }
        }
        if (parent.isEmpty()) return null
        return move(blocks, path, Slot(parent.dropLast(1), parent.last()))
    }

    /** One line down in reading order: past the block below, into the start of a container below, or out of the end of its own. */
    fun moveDown(blocks: List<Block>, path: List<Int>): BlockEdit? {
        val parent = path.dropLast(1)
        val index = path.last()
        val siblings = body(blocks, parent)
        if (index < siblings.lastIndex) {
            return if (siblings[index + 1] is Block.Container) {
                move(blocks, path, Slot(parent + (index + 1), 0))
            } else {
                move(blocks, path, Slot(parent, index + 2))
            }
        }
        if (parent.isEmpty()) return null
        return move(blocks, path, Slot(parent.dropLast(1), parent.last() + 1))
    }

    private fun editBody(blocks: List<Block>, parent: List<Int>, edit: (List<Block>) -> List<Block>): List<Block> {
        if (parent.isEmpty()) return edit(blocks)
        val index = parent.first()
        val container = blocks[index] as Block.Container
        return blocks.toMutableList().apply { set(index, container.withBody(editBody(container.body, parent.drop(1), edit))) }
    }

    // Layout.

    fun rows(blocks: List<Block>): List<BlockRow> = buildList { addRows(blocks, emptyList(), 0) }

    private fun MutableList<BlockRow>.addRows(blocks: List<Block>, parent: List<Int>, depth: Int) {
        blocks.forEachIndexed { index, block ->
            val path = parent + index
            add(BlockRow.Line(path, block, depth))
            if (block is Block.Container) {
                if (block.body.isEmpty()) add(BlockRow.Empty(path, depth + 1)) else addRows(block.body, path, depth + 1)
                add(BlockRow.End(path, block, depth))
            }
        }
    }

    /**
     * Where a block dropped on [row] goes: above or below it, by the half it is dropped on. The
     * lower half of a container's first line is the start of its inside, and the upper half of its
     * last line is the end of its inside.
     */
    fun dropSlot(row: BlockRow, lowerHalf: Boolean): Slot = when (row) {
        is BlockRow.Line -> when {
            lowerHalf && row.block is Block.Container -> Slot(row.path, 0)
            lowerHalf -> Slot(row.path.dropLast(1), row.path.last() + 1)
            else -> Slot(row.path.dropLast(1), row.path.last())
        }
        is BlockRow.Empty -> Slot(row.container, 0)
        is BlockRow.End ->
            if (lowerHalf) Slot(row.container.dropLast(1), row.container.last() + 1) else Slot(row.container, row.block.body.size)
    }
}
