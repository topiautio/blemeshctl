package io.github.topiautio.blemeshctl.ui

import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.script.Block
import io.github.topiautio.blemeshctl.script.BlockProblem
import java.math.BigDecimal
import java.math.RoundingMode

/** The colour family of a block in the editor and the palette. */
enum class BlockKind(val background: Int, val edge: Int) {
    LIGHT(R.color.block_light, R.color.block_light_edge),
    TIME(R.color.block_time, R.color.block_time_edge),
    REPEAT(R.color.block_repeat, R.color.block_repeat_edge),
    EFFECT(R.color.block_effect, R.color.block_effect_edge),
    NOTE(R.color.block_note, R.color.block_note_edge),
}

/** Colours, icon and name of each kind of block. */
object BlockStyle {
    fun kind(block: Block): BlockKind = when (block) {
        Block.On, Block.Off, is Block.Colour, is Block.White -> BlockKind.LIGHT
        is Block.Wait, is Block.WaitUntil -> BlockKind.TIME
        is Block.Container -> BlockKind.REPEAT
        is Block.Rainbow, is Block.Fade -> BlockKind.EFFECT
        is Block.SetVar -> BlockKind.NOTE
        is Block.DynamicLine -> if (block.isLightCommand) BlockKind.LIGHT else BlockKind.TIME
        is Block.Comment -> BlockKind.NOTE
    }

    fun icon(block: Block): Int = when (block) {
        Block.On, Block.Off -> R.drawable.ic_power
        is Block.Colour -> R.drawable.ic_droplet
        is Block.White -> R.drawable.ic_sun
        is Block.Wait, is Block.WaitUntil -> R.drawable.ic_clock
        is Block.Container -> R.drawable.ic_repeat
        is Block.Rainbow, is Block.Fade -> R.drawable.ic_rainbow
        is Block.SetVar, is Block.DynamicLine -> R.drawable.ic_code
        is Block.Comment -> R.drawable.ic_note
    }

    fun title(block: Block): Int = when (block) {
        Block.On -> R.string.block_on
        Block.Off -> R.string.block_off
        is Block.Colour -> R.string.block_colour
        is Block.White -> R.string.block_white
        is Block.Wait -> R.string.block_wait
        is Block.WaitUntil -> R.string.block_wait_until
        is Block.Repeat -> R.string.block_repeat
        is Block.Forever -> R.string.block_forever
        is Block.Rainbow -> R.string.block_rainbow
        is Block.Fade -> R.string.block_fade
        is Block.SetVar -> R.string.block_set_var
        is Block.DynamicLine -> R.string.block_dynamic_line
        is Block.Comment -> R.string.block_comment
    }

    fun problem(kind: BlockProblem.Kind): Int = when (kind) {
        BlockProblem.Kind.EMPTY_SCRIPT -> R.string.block_problem_empty_script
        BlockProblem.Kind.NO_LIGHT_COMMAND -> R.string.block_problem_no_light
        BlockProblem.Kind.EMPTY_BODY -> R.string.block_problem_empty_body
        BlockProblem.Kind.ENDLESS_WITHOUT_WAIT -> R.string.block_problem_endless
        BlockProblem.Kind.UNKNOWN_VARIABLE -> R.string.block_problem_unknown_var
        BlockProblem.Kind.FADE_WITHOUT_STATE -> R.string.block_problem_fade_state
        BlockProblem.Kind.TOO_DEEP -> R.string.block_problem_too_deep
        BlockProblem.Kind.TOO_MANY_VARIABLES -> R.string.block_problem_too_many_vars
    }
}

/** Script durations as the block editor shows them. The units read the same in Finnish; the decimal separator is a comma. */
object ScriptDurationLabels {
    /** Choices for a wait. */
    val WAIT = listOf(100L, 250L, 500L, 1000L, 2000L, 5000L, 10_000L, 30_000L, 60_000L, 300_000L)

    /** Choices for one colour of a rainbow, whose full round has [RAINBOW_COLOURS] colours. */
    val RAINBOW = listOf(10L, 20L, 50L, 100L, 200L, 500L)

    const val RAINBOW_COLOURS = 1530

    /** `250 ms`, `1,5 s`, `2 min`, `1 min 30 s` or `1 h 5 min`. */
    fun format(millis: Long): String {
        if (millis < 60_000) return belowMinute(millis)
        val hours = millis / 3_600_000
        val minutes = millis % 3_600_000 / 60_000
        val rest = millis % 60_000
        return buildList {
            if (hours > 0) add("$hours h")
            if (minutes > 0) add("$minutes min")
            if (rest > 0) add(belowMinute(rest))
        }.joinToString(" ")
    }

    /** The amount for a typed duration in [unitMillis] units, such as `1,5` for 1500 ms in seconds. */
    fun amount(millis: Long, unitMillis: Long): String =
        BigDecimal.valueOf(millis).divide(BigDecimal.valueOf(unitMillis), 3, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString().replace('.', ',')

    private fun belowMinute(millis: Long): String =
        if (millis < 1000) "$millis ms" else "${amount(millis, 1000)} s"
}
