package io.github.topiautio.blemeshctl.ui

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.timer.ResourceTextSource
import io.github.topiautio.blemeshctl.timer.TextSource
import io.github.topiautio.blemeshctl.timer.TimerDuration

/**
 * Single-choice chips in [container], usually a [FlowLayout]. Unlike a RadioGroup the row wraps,
 * so long Finnish labels fit on a narrow screen. [onSelected] learns whether the user chose.
 */
class ChoiceChips(
    private val container: ViewGroup,
    private val onSelected: (index: Int, fromUser: Boolean) -> Unit = { _, _ -> },
) {
    private val chips = mutableListOf<RadioButton>()

    /** The checked chip, or -1 before the first [select]. */
    var selected: Int = -1
        private set

    fun add(label: CharSequence): RadioButton {
        val index = chips.size
        val chip = RadioButton(container.context, null, 0, R.style.Widget_BleMeshCtl_ChoiceChip).apply {
            text = label
            // A RadioButton only ever checks itself on a tap, so the others are cleared in select.
            setOnClickListener { select(index, fromUser = true) }
        }
        chips += chip
        container.addView(chip)
        return chip
    }

    fun select(index: Int, fromUser: Boolean = false) {
        if (index !in chips.indices) return
        val changed = index != selected
        selected = index
        chips.forEachIndexed { position, chip -> chip.isChecked = position == index }
        if (changed) onSelected(index, fromUser)
    }

    /** Check none, for when the choice was made some other way. */
    fun clear() {
        selected = -1
        chips.forEach { it.isChecked = false }
    }
}

/**
 * Preset durations as chips plus Muu…, which shows [input] for a typed duration such as `1h30m`.
 * [text] is what ScheduleBuilder parses either way.
 */
class DurationChoice(
    container: ViewGroup,
    private val input: EditText,
    private val presets: List<Long>,
    defaultIndex: Int,
) {
    private val chips = ChoiceChips(container) { index, fromUser -> onSelected(index, fromUser) }

    init {
        val texts = ResourceTextSource(container.context)
        presets.forEach { chips.add(TimerPresets.label(it, texts)) }
        chips.add(container.context.getString(R.string.duration_custom))
        chips.select(defaultIndex)
    }

    /** The chosen chip; the last one is Muu…. Saved by the screen, since the chips have no ids. */
    var selected: Int
        get() = chips.selected
        set(value) = chips.select(value)

    private val custom: Boolean
        get() = chips.selected == presets.size

    fun text(): String = if (custom) input.text.toString() else TimerPresets.value(presets[chips.selected])

    /** Choose the preset for [seconds], or Muu… with [seconds] typed in. */
    fun show(seconds: Long) {
        val preset = presets.indexOf(seconds)
        if (preset >= 0) {
            chips.select(preset)
        } else {
            input.setText(TimerPresets.value(seconds))
            chips.select(presets.size)
        }
    }

    /** Put [message] on the typed duration. False when a preset is chosen, so the caller shows it elsewhere. */
    fun showError(message: String): Boolean {
        if (!custom) return false
        input.error = message
        input.requestFocus()
        return true
    }

    fun clearError() {
        input.error = null
    }

    private fun onSelected(index: Int, fromUser: Boolean) {
        val typed = index == presets.size
        input.visibility = if (typed) View.VISIBLE else View.GONE
        input.error = null
        if (typed && fromUser) input.requestFocus()
    }
}

/** Preset durations of the timer form in seconds; each is a chip beside Muu…. */
object TimerPresets {
    val DELAY = listOf(15 * 60L, 30 * 60L, 60 * 60L, 2 * 60 * 60L)
    val FADE = listOf(5 * 60L, 15 * 60L, 30 * 60L, 60 * 60L)
    val SUNRISE = listOf(15 * 60L, 30 * 60L, 45 * 60L, 60 * 60L)

    /** 30 min. */
    const val DEFAULT_DELAY = 1

    /** 15 min. */
    const val DEFAULT_FADE = 1

    /** 30 min, the sunrise program's own default. */
    const val DEFAULT_SUNRISE = 1

    /** The text ScheduleBuilder parses, such as `30m` or `1h`. */
    fun value(seconds: Long): String = TimerDuration.format(seconds)

    /** A chip label such as `15 min` or `1 h`. */
    fun label(seconds: Long, text: TextSource): String =
        if (seconds % 3600 == 0L) {
            text.get(R.string.duration_hours, (seconds / 3600).toInt())
        } else {
            text.get(R.string.duration_minutes, (seconds / 60).toInt())
        }
}
