package io.github.topiautio.blemeshctl.script

import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// Unit tests run from the app module directory.
private val examples = listOf(File("src/main/assets"), File("../../examples"))
    .flatMap { it.listFiles { file -> file.extension == "blemesh" }.orEmpty().toList() }

/** What a parsed program does, without source lines, which blocks renumber. */
private fun behaviour(steps: List<ScriptStep>): List<String> = steps.map { step ->
    when (step) {
        is LightCommand -> "${step.description} ${step.opcode} ${step.parameters.toList()}"
        is WaitStep -> "wait ${step.milliseconds}"
        is RainbowStep -> "rainbow ${step.milliseconds}"
        is LoopStep -> "loop ${step.count} ${behaviour(step.body)}"
        is SetVarStep -> "set ${step.name} ${step.expr}"
        is DynamicColorStep -> "dcolor ${step.colorExpr} ${step.brightnessExpr}"
        is DynamicWhiteStep -> "dwhite ${step.brightnessExpr}"
        is DynamicWaitStep -> "dwait ${step.durationExpr}"
        is DynamicRainbowStep -> "drainbow ${step.durationExpr}"
        is WaitUntilStep -> "until ${step.hour}:${step.minute}"
        is FadeStep -> "fade ${step.mode} ${step.startColor} ${step.startBrightness} ${step.endColor} ${step.endBrightness} ${step.toOff} ${step.durationExpr} ${step.implicitStart}"
        is DynamicRepeatStep -> "drepeat ${step.countVar} ${behaviour(step.body)}"
    }
}

private val red = Block.Colour(0xFF0000)
private val second = Block.Wait(1000)

class ScriptBlocksTextTests {
    @Test
    fun readsEveryInstruction() {
        val text = """
            on
            off
            color FF8800 40
            color #00ff00
            white
            white 60
            white 4600K
            white 2700k 30
            wait 250ms
            wait 1.5s
            rainbow 2m
            repeat 3:
              loop:
                wait 1
        """.trimIndent()

        assertEquals(
            listOf(
                Block.On,
                Block.Off,
                Block.Colour(0xFF8800, 40),
                Block.Colour(0x00FF00, 100),
                Block.White(100),
                Block.White(60),
                Block.White(100),
                Block.White(30),
                Block.Wait(250),
                Block.Wait(1500),
                Block.Rainbow(120_000),
                Block.Repeat(3, listOf(Block.Forever(listOf(Block.Wait(1000))))),
            ),
            ScriptBlocks.fromText(text),
        )
    }

    @Test
    fun writesTwoSpaceIndentationAndFullValues() {
        val blocks = listOf(
            Block.Comment("Start"),
            Block.On,
            Block.Repeat(
                2,
                listOf(Block.Colour(0x0A0B0C, 7), Block.Wait(1500), Block.Forever(listOf(Block.Rainbow(10), Block.Off))),
            ),
            Block.White(60),
            Block.Comment(""),
        )

        assertEquals(
            """
            # Start
            on
            repeat 2:
              color 0a0b0c 7
              wait 1.5s
              loop:
                rainbow 10ms
                off
            white 60
            #

            """.trimIndent(),
            ScriptBlocks.toText(blocks),
        )
    }

    @Test
    fun aCommentStaysOnOneLine() {
        assertEquals("# two lines\n", ScriptBlocks.toText(listOf(Block.Comment(" two\r\nlines "))))
    }

    @Test
    fun formatsDurationsThatReadBackExactly() {
        val expected = mapOf(
            1L to "1ms",
            250L to "250ms",
            999L to "999ms",
            1000L to "1s",
            1001L to "1.001s",
            1500L to "1.5s",
            59_000L to "59s",
            60_000L to "1m",
            90_000L to "90s",
            3_600_000L to "60m",
        )
        for ((millis, text) in expected) assertEquals(text, ScriptBlocks.formatDuration(millis))
        val samples = (1L..5000L) + listOf(123_456L, 86_400_000L, 9_007_199_254_740_992L)
        for (millis in samples) {
            assertEquals(millis, BleMeshScript.durationMillis(ScriptBlocks.formatDuration(millis)))
        }
    }

    @Test
    fun examplesKeepTheirBehaviourThroughBlocks() {
        assertTrue(examples.size >= 14)
        for (file in examples) {
            val text = file.readText()
            val blocks = ScriptBlocks.fromText(text, file.name)
            val written = ScriptBlocks.toText(blocks)

            assertEquals(file.name, emptyList<BlockProblem>(), ScriptBlocks.problems(blocks))
            assertEquals(file.name, behaviour(BleMeshScript.parse(text)), behaviour(BleMeshScript.parse(written)))
            // Written text reads back as the same blocks.
            assertEquals(file.name, blocks, ScriptBlocks.fromText(written))
        }
    }

    @Test
    fun keepsBehaviourOfIrregularButValidText() {
        val text = "on\r\n\r\nrepeat 2:\n    color ff0000 50\n    repeat 3:\n         wait 0.25s\n    white 4600K 80\noff   \n"
        val blocks = ScriptBlocks.fromText(text)

        assertEquals(behaviour(BleMeshScript.parse(text)), behaviour(BleMeshScript.parse(ScriptBlocks.toText(blocks))))
        assertEquals(
            "on\nrepeat 2:\n  color ff0000 50\n  repeat 3:\n    wait 250ms\n  white 80\noff\n",
            ScriptBlocks.toText(blocks),
        )
    }

    @Test
    fun refusesWhatTheParserRefusesWithTheSameMessageAndLine() {
        val cases = listOf(
            "on\nunknown",
            "on\n  wait 1s",
            "repeat 0:\n  on",
            "color gg0000",
            "wait 0",
            "rainbow 0",
            "on\n\tcolor ff0000",
            "color ff0000 101",
            "loop\n  on",
            "repeat 2\n  on",
            "on:",
            "  on",
            "# note\n   on",
            "repeat 2:\n    on\n  off",
            "white 60 2700K",
            "white bright",
        )
        for (text in cases) {
            val strict = assertThrows(text, ScriptException::class.java) { BleMeshScript.parse(text, "bad.blemesh") }
            val blocks = assertThrows(text, ScriptException::class.java) { ScriptBlocks.fromText(text, "bad.blemesh") }
            assertEquals(text, strict.message, blocks.message)
            assertEquals(text, strict.line, blocks.line)
        }
    }

    @Test
    fun acceptsUnfinishedScriptsAndNamesTheProblem() {
        val cases = mapOf(
            "" to listOf(BlockProblem(null, BlockProblem.Kind.EMPTY_SCRIPT)),
            "# only a note" to listOf(BlockProblem(null, BlockProblem.Kind.EMPTY_SCRIPT)),
            "wait 1s" to listOf(BlockProblem(null, BlockProblem.Kind.NO_LIGHT_COMMAND)),
            "on\nrepeat 3:" to listOf(BlockProblem(listOf(1), BlockProblem.Kind.EMPTY_BODY)),
            "on\nloop:\n  # later\noff" to listOf(BlockProblem(listOf(1), BlockProblem.Kind.EMPTY_BODY)),
            "loop:\n  on" to listOf(BlockProblem(listOf(0), BlockProblem.Kind.ENDLESS_WITHOUT_WAIT)),
            "loop:\n  repeat 2:\n    on\n  repeat 2:" to listOf(
                BlockProblem(listOf(0), BlockProblem.Kind.ENDLESS_WITHOUT_WAIT),
                BlockProblem(listOf(0, 1), BlockProblem.Kind.EMPTY_BODY),
            ),
        )
        for ((text, problems) in cases) {
            val blocks = ScriptBlocks.fromText(text)
            assertEquals(text, problems, ScriptBlocks.problems(blocks))
            assertThrows(text, ScriptException::class.java) { BleMeshScript.parse(ScriptBlocks.toText(blocks)) }
        }
    }

    @Test
    fun anEmptyContainerEndsAtTheNextLineThatIsNotIndentedBelowIt() {
        assertEquals(
            listOf(Block.Repeat(2), Block.Forever(listOf(Block.Repeat(3), Block.On)), Block.Off),
            ScriptBlocks.fromText("repeat 2:\nloop:\n  repeat 3:\n  on\noff"),
        )
    }

    @Test
    fun commentsStayWhereTheirIndentationPutsThem() {
        val text = """
            # top
            repeat 2:
            # first inside, as the body follows
              on
              # last inside
            # after the repeat
            off
            loop:
              # inside an empty loop
            # at the end
        """.trimIndent()

        assertEquals(
            listOf(
                Block.Comment("top"),
                Block.Repeat(2, listOf(Block.Comment("first inside, as the body follows"), Block.On, Block.Comment("last inside"))),
                Block.Comment("after the repeat"),
                Block.Off,
                Block.Forever(listOf(Block.Comment("inside an empty loop"))),
                Block.Comment("at the end"),
            ),
            ScriptBlocks.fromText(text),
        )
    }

    @Test
    fun aCommentBetweenLinesOfABodyStaysInIt() {
        // The body goes on below the comment, so the comment cannot go after the repeat.
        assertEquals(
            listOf(Block.Repeat(2, listOf(Block.On, Block.Comment("note"), Block.Off))),
            ScriptBlocks.fromText("repeat 2:\n  on\n# note\n  off"),
        )
    }

    @Test
    fun commentsKeepTheirOrder() {
        // The second comment is indented deeper, but it cannot go before the first.
        assertEquals(
            listOf(Block.Repeat(2, listOf(Block.On)), Block.Comment("one"), Block.Comment("two"), Block.Off),
            ScriptBlocks.fromText("repeat 2:\n  on\n# one\n  # two\noff"),
        )
    }

    @Test
    fun valuesOutOfRangeCannotBeBlocks() {
        assertThrows(IllegalArgumentException::class.java) { Block.Colour(0xFF0000, 0) }
        assertThrows(IllegalArgumentException::class.java) { Block.Colour(0x1000000) }
        assertThrows(IllegalArgumentException::class.java) { Block.White(101) }
        assertThrows(IllegalArgumentException::class.java) { Block.Wait(0) }
        assertThrows(IllegalArgumentException::class.java) { Block.Rainbow(-1) }
        assertThrows(IllegalArgumentException::class.java) { Block.Repeat(0) }
        assertThrows(IllegalArgumentException::class.java) { Block.WaitUntil(24, 0) }
        assertThrows(IllegalArgumentException::class.java) { Block.Fade("not-valid") }
        assertThrows(IllegalArgumentException::class.java) { Block.SetVar("loop", "1") }
    }

    @Test
    fun roundTripsExtendedInstructionsAndReportsSemanticProblems() {
        val text = """
            set n = 2
            set c = #ff8800
            wait until 07:00
            repeat ${'$'}n:
              color ${'$'}c random 20..80
              wait random 100ms..300ms
            fade brightness 50 over 1s
        """.trimIndent()
        val blocks = ScriptBlocks.fromText(text, "ext.blemesh")
        assertEquals(emptyList<BlockProblem>(), ScriptBlocks.problems(blocks))
        assertEquals(text + "\n", ScriptBlocks.toText(blocks))
        assertEquals(blocks, ScriptBlocks.fromText(ScriptBlocks.toText(blocks)))

        val badFade = ScriptBlocks.fromText("fade brightness 50 over 1s")
        assertEquals(listOf(BlockProblem(listOf(0), BlockProblem.Kind.FADE_WITHOUT_STATE)), ScriptBlocks.problems(badFade))

        val badVar = ScriptBlocks.fromText("color \$missing 50")
        assertEquals(listOf(BlockProblem(listOf(0), BlockProblem.Kind.UNKNOWN_VARIABLE)), ScriptBlocks.problems(badVar))
    }

    @Test
    fun scriptsWithoutProblemsAlwaysRun() {
        val random = Random(20261206)
        repeat(500) {
            val blocks = randomBlocks(random, depth = 0)
            val text = ScriptBlocks.toText(blocks)
            val problems = ScriptBlocks.problems(blocks)
            val parsed = runCatching { BleMeshScript.parse(text) }
            assertEquals(text, problems.isEmpty(), parsed.isSuccess)
            assertEquals(text, blocks, ScriptBlocks.fromText(text))
        }
    }

    private fun randomBlocks(random: Random, depth: Int): List<Block> = List(random.nextInt(0, 4)) {
        when (random.nextInt(if (depth < 3) 9 else 7)) {
            0 -> Block.On
            1 -> Block.Off
            2 -> Block.Colour(random.nextInt(0, 0x1000000), random.nextInt(1, 101))
            3 -> Block.White(random.nextInt(1, 101))
            4 -> Block.Wait(random.nextLong(1, 200_000))
            5 -> Block.Rainbow(random.nextLong(1, 2000))
            6 -> Block.Comment(if (random.nextBoolean()) "note" else "")
            7 -> Block.Repeat(random.nextInt(1, 10), randomBlocks(random, depth + 1))
            else -> Block.Forever(randomBlocks(random, depth + 1))
        }
    }
}

class ScriptBlocksEditTests {
    private val blocks = listOf(
        Block.On,
        Block.Repeat(2, listOf(red, second)),
        Block.Off,
    )

    @Test
    fun findsBlocksByPath() {
        assertEquals(Block.On, ScriptBlocks.get(blocks, listOf(0)))
        assertEquals(second, ScriptBlocks.get(blocks, listOf(1, 1)))
        assertEquals(listOf(red, second), ScriptBlocks.body(blocks, listOf(1)))
        assertEquals(blocks, ScriptBlocks.body(blocks, emptyList()))
    }

    @Test
    fun insertsRemovesReplacesAndDuplicates() {
        val inserted = ScriptBlocks.insert(blocks, Slot(listOf(1), 1), Block.White(50))
        assertEquals(listOf(1, 1), inserted.path)
        assertEquals(Block.Repeat(2, listOf(red, Block.White(50), second)), inserted.blocks[1])

        assertEquals(listOf(Block.On, Block.Repeat(2, listOf(second)), Block.Off), ScriptBlocks.remove(blocks, listOf(1, 0)))
        assertEquals(
            listOf(Block.On, Block.Repeat(5, listOf(red, second)), Block.Off),
            ScriptBlocks.replace(blocks, listOf(1), Block.Repeat(5, listOf(red, second))),
        )
        val copy = ScriptBlocks.duplicate(blocks, listOf(1))
        assertEquals(listOf(2), copy.path)
        assertEquals(listOf(Block.On, blocks[1], blocks[1], Block.Off), copy.blocks)
        assertThrows(IllegalArgumentException::class.java) { ScriptBlocks.insert(blocks, Slot(emptyList(), 4), Block.On) }
    }

    @Test
    fun movesCountPlacesBeforeTheBlockIsTakenOut() {
        // Down past the repeat: the place after Off is 3 before On is taken out.
        val down = ScriptBlocks.move(blocks, listOf(0), Slot(emptyList(), 3))!!
        assertEquals(listOf(blocks[1], Block.Off, Block.On), down.blocks)
        assertEquals(listOf(2), down.path)

        // Into a container that comes after the block.
        val inside = ScriptBlocks.move(blocks, listOf(0), Slot(listOf(1), 2))!!
        assertEquals(listOf(Block.Repeat(2, listOf(red, second, Block.On)), Block.Off), inside.blocks)
        assertEquals(listOf(0, 2), inside.path)

        // Out of a container, to the top.
        val out = ScriptBlocks.move(blocks, listOf(1, 1), Slot(emptyList(), 0))!!
        assertEquals(listOf(second, Block.On, Block.Repeat(2, listOf(red)), Block.Off), out.blocks)
        assertEquals(listOf(0), out.path)

        // Next to itself, nothing changes.
        assertEquals(blocks, ScriptBlocks.move(blocks, listOf(1), Slot(emptyList(), 2))!!.blocks)
        assertEquals(blocks, ScriptBlocks.move(blocks, listOf(1), Slot(emptyList(), 1))!!.blocks)
    }

    @Test
    fun aContainerCannotGoInsideItself() {
        val nested = listOf(Block.Repeat(2, listOf(Block.Forever(listOf(second)))))
        assertFalse(ScriptBlocks.canMove(listOf(0), Slot(listOf(0), 0)))
        assertFalse(ScriptBlocks.canMove(listOf(0), Slot(listOf(0, 0), 1)))
        assertNull(ScriptBlocks.move(nested, listOf(0), Slot(listOf(0, 0), 0)))
        assertTrue(ScriptBlocks.canMove(listOf(0, 0), Slot(listOf(0), 0)))
        assertTrue(ScriptBlocks.canMove(listOf(0), Slot(emptyList(), 1)))
    }

    @Test
    fun movingUpAndDownGoesOneLineAtATime() {
        // On walks down through the whole script, entering and leaving the repeat.
        var edit = BlockEdit(blocks, listOf(0))
        val seen = mutableListOf<List<Int>>()
        while (true) {
            edit = ScriptBlocks.moveDown(edit.blocks, edit.path) ?: break
            seen += edit.path
        }
        // On leaves the top level, so the repeat it enters moves up to 0.
        assertEquals(listOf(listOf(0, 0), listOf(0, 1), listOf(0, 2), listOf(1), listOf(2)), seen)
        assertEquals(listOf(Block.Repeat(2, listOf(red, second)), Block.Off, Block.On), edit.blocks)

        // And back up the same way.
        seen.clear()
        while (true) {
            edit = ScriptBlocks.moveUp(edit.blocks, edit.path) ?: break
            seen += edit.path
        }
        assertEquals(listOf(listOf(1), listOf(0, 2), listOf(0, 1), listOf(0, 0), listOf(0)), seen)
        assertEquals(blocks, edit.blocks)
    }

    @Test
    fun aContainerMovesWithEverythingInside() {
        val up = ScriptBlocks.moveUp(blocks, listOf(1))!!
        assertEquals(listOf(blocks[1], Block.On, Block.Off), up.blocks)
        assertEquals(listOf(0), up.path)
        assertNull(ScriptBlocks.moveUp(up.blocks, up.path))
    }
}

class ScriptBlocksLayoutTests {
    private val blocks = listOf(
        Block.On,
        Block.Repeat(2, listOf(red, Block.Forever())),
    )

    @Test
    fun rowsAreInReadingOrderWithDepth() {
        assertEquals(
            listOf(
                BlockRow.Line(listOf(0), Block.On, 0),
                BlockRow.Line(listOf(1), blocks[1], 0),
                BlockRow.Line(listOf(1, 0), red, 1),
                BlockRow.Line(listOf(1, 1), Block.Forever(), 1),
                BlockRow.Empty(listOf(1, 1), 2),
                BlockRow.End(listOf(1, 1), Block.Forever(), 1),
                BlockRow.End(listOf(1), blocks[1] as Block.Container, 0),
            ),
            ScriptBlocks.rows(blocks),
        )
    }

    @Test
    fun theHalfOfARowDecidesWhereADropGoes() {
        val rows = ScriptBlocks.rows(blocks)
        fun slots(lowerHalf: Boolean) = rows.map { ScriptBlocks.dropSlot(it, lowerHalf) }

        assertEquals(
            listOf(
                Slot(emptyList(), 0),
                Slot(emptyList(), 1),
                Slot(listOf(1), 0),
                Slot(listOf(1), 1),
                Slot(listOf(1, 1), 0),
                Slot(listOf(1, 1), 0),
                Slot(listOf(1), 2),
            ),
            slots(lowerHalf = false),
        )
        assertEquals(
            listOf(
                Slot(emptyList(), 1),
                // The lower half of a container's first line is the start of its inside.
                Slot(listOf(1), 0),
                Slot(listOf(1), 1),
                Slot(listOf(1, 1), 0),
                Slot(listOf(1, 1), 0),
                Slot(listOf(1), 2),
                Slot(emptyList(), 2),
            ),
            slots(lowerHalf = true),
        )
    }
}
