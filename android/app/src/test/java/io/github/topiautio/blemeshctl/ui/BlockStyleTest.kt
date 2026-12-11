package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.script.Block
import io.github.topiautio.blemeshctl.script.BlockProblem
import io.github.topiautio.blemeshctl.script.BleMeshScript
import org.junit.Assert.assertEquals
import org.junit.Test

class ScriptDurationLabelsTests {
    @Test
    fun readsLikeAClock() {
        val expected = mapOf(
            1L to "1 ms",
            250L to "250 ms",
            1000L to "1 s",
            1500L to "1,5 s",
            1001L to "1,001 s",
            59_999L to "59,999 s",
            60_000L to "1 min",
            90_000L to "1 min 30 s",
            61_500L to "1 min 1,5 s",
            60_250L to "1 min 250 ms",
            3_600_000L to "1 h",
            3_660_000L to "1 h 1 min",
            90_061_000L to "25 h 1 min 1 s",
        )
        for ((millis, text) in expected) assertEquals(text, ScriptDurationLabels.format(millis))
    }

    @Test
    fun typedAmountsUseADecimalComma() {
        assertEquals("1,5", ScriptDurationLabels.amount(1500, 1000))
        assertEquals("10", ScriptDurationLabels.amount(10_000, 1000))
        assertEquals("2", ScriptDurationLabels.amount(120_000, 60_000))
        assertEquals("250", ScriptDurationLabels.amount(250, 1))
        // A typed amount reads back as the same duration.
        assertEquals(1500L, BleMeshScript.durationMillis(ScriptDurationLabels.amount(1500, 1000).replace(',', '.') + "s"))
    }

    @Test
    fun theRainbowRoundMatchesTheScriptLanguage() {
        // The editor shows how long one round takes: every colour, each for the chosen time.
        assertEquals(ScriptDurationLabels.RAINBOW_COLOURS, BleMeshScript.rainbowColors.size)
        assertEquals("2 min 33 s", ScriptDurationLabels.format(100L * ScriptDurationLabels.RAINBOW_COLOURS))
    }
}

class BlockStyleTests {
    @Test
    fun everyKindOfBlockHasItsLook() {
        val blocks = listOf(
            Block.On, Block.Off, Block.Colour(0xFF0000), Block.White(), Block.Wait(1), Block.WaitUntil(7, 0),
            Block.Rainbow(1), Block.Fade("ff0000 to 0000ff over 1s"), Block.SetVar("x", "1"),
            Block.DynamicLine("color random", isLightCommand = true, isDelay = false),
            Block.Repeat(2), Block.Forever(), Block.Comment(""),
        )
        assertEquals(
            listOf(
                BlockKind.LIGHT, BlockKind.LIGHT, BlockKind.LIGHT, BlockKind.LIGHT, BlockKind.TIME, BlockKind.TIME,
                BlockKind.EFFECT, BlockKind.EFFECT, BlockKind.NOTE, BlockKind.LIGHT,
                BlockKind.REPEAT, BlockKind.REPEAT, BlockKind.NOTE,
            ),
            blocks.map(BlockStyle::kind),
        )
        assertEquals(blocks.size, blocks.map(BlockStyle::title).toSet().size)
        assertEquals(R.string.block_problem_endless, BlockStyle.problem(BlockProblem.Kind.ENDLESS_WITHOUT_WAIT))
        assertEquals(R.string.block_problem_fade_state, BlockStyle.problem(BlockProblem.Kind.FADE_WITHOUT_STATE))
    }
}
