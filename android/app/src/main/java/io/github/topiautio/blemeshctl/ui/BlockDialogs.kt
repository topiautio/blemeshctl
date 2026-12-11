package io.github.topiautio.blemeshctl.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateFormat
import android.text.method.DigitsKeyListener
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.script.BleMeshScript
import io.github.topiautio.blemeshctl.script.Block
import io.github.topiautio.blemeshctl.script.DynamicColorStep
import io.github.topiautio.blemeshctl.script.DynamicRainbowStep
import io.github.topiautio.blemeshctl.script.DynamicWaitStep
import io.github.topiautio.blemeshctl.script.DynamicWhiteStep
import io.github.topiautio.blemeshctl.script.LightCommand
import io.github.topiautio.blemeshctl.script.RainbowStep
import io.github.topiautio.blemeshctl.script.ScriptBlocks
import io.github.topiautio.blemeshctl.script.ScriptLine
import io.github.topiautio.blemeshctl.script.WaitStep
import kotlin.math.roundToInt

/** The block editor's dialogs: the palette of new blocks and one editor per kind of value. Nothing here sends anything. */
class BlockDialogs(private val activity: Activity) {
    private class Choice(val block: Block, val help: Int)

    /** Every kind of block, grouped, with what it does. A new colour block gets [colour]. */
    fun chooseBlock(colour: Int, onChosen: (Block) -> Unit) {
        val groups = listOf(
            R.string.block_group_light to listOf(
                Choice(Block.On, R.string.block_on_help),
                Choice(Block.Off, R.string.block_off_help),
                Choice(Block.Colour(colour), R.string.block_colour_help),
                Choice(Block.White(), R.string.block_white_help),
            ),
            R.string.block_group_time to listOf(
                Choice(Block.Wait(DEFAULT_WAIT), R.string.block_wait_help),
                Choice(Block.WaitUntil(7, 0), R.string.block_wait_until_help),
            ),
            R.string.block_group_repeat to listOf(
                Choice(Block.Repeat(DEFAULT_COUNT), R.string.block_repeat_help),
                Choice(Block.Forever(), R.string.block_forever_help),
            ),
            R.string.block_group_effect to listOf(
                Choice(Block.Rainbow(DEFAULT_RAINBOW), R.string.block_rainbow_help),
                Choice(Block.Fade("ff0000 100 to 0000ff 100 over 5s"), R.string.block_fade_help),
                Choice(Block.DynamicLine("color random", isLightCommand = true, isDelay = false), R.string.block_dynamic_line_help),
            ),
            R.string.block_group_other to listOf(
                Choice(Block.SetVar("x", "1"), R.string.block_set_var_help),
                Choice(Block.Comment(""), R.string.block_comment_help),
            ),
        )
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.block_palette_title)
            .setView(ScrollView(activity).apply { addView(column) })
            .setNegativeButton(R.string.cancel, null)
            .create()
        for ((group, choices) in groups) {
            column.addView(
                TextView(activity).apply {
                    setText(group)
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl_Section)
                    setPadding(dp(24), dp(16), dp(24), dp(4))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
                },
            )
            for (choice in choices) {
                column.addView(
                    choiceRow(choice) {
                        dialog.dismiss()
                        onChosen(choice.block)
                    },
                )
            }
        }
        dialog.show()
    }

    fun editColour(rgb: Int, onChosen: (Int) -> Unit) {
        ColourPickerDialog(activity).show(activity.getString(R.string.block_colour_title), rgb, onChosen)
    }

    fun editBrightness(current: Int, onChosen: (Int) -> Unit) {
        val value = TextView(activity).apply {
            setTextAppearance(R.style.TextAppearance_BleMeshCtl_Title)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        val slider = SeekBar(activity).apply {
            min = 1
            max = 100
            progress = current
            minimumHeight = dp(48)
            contentDescription = activity.getString(R.string.block_brightness_title)
        }
        fun show(brightness: Int) {
            value.text = activity.getString(R.string.block_brightness_value, brightness)
        }
        show(current)
        slider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = show(progress)

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            },
        )
        AlertDialog.Builder(activity)
            .setTitle(R.string.block_brightness_title)
            .setView(column(value, slider))
            .setPositiveButton(R.string.choose) { _, _ -> onChosen(slider.progress.coerceIn(1, 100)) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Preset durations as chips, or a typed amount in ms, s or min. */
    fun editDuration(title: Int, current: Long, presets: List<Long>, onChosen: (Long) -> Unit) {
        val amount = EditText(activity).apply {
            setHint(R.string.block_duration_hint)
            // A decimal inputType alone drops a typed comma, so 1,5 would become 15; a comma is read as a point.
            keyListener = DigitsKeyListener.getInstance("0123456789.,")
            setRawInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
            // A new amount replaces the old one instead of being typed in front of it.
            setSelectAllOnFocus(true)
            filters = arrayOf(InputFilter.LengthFilter(12))
            isSingleLine = true
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            contentDescription = activity.getString(R.string.block_duration_amount)
        }
        val units = listOf(1L to R.string.unit_milliseconds, 1000L to R.string.unit_seconds, 60_000L to R.string.unit_minutes)
        val unitGroup = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
            setBackgroundResource(R.drawable.bg_segment_group)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val unitButtons = units.map { (_, label) ->
            RadioButton(activity, null, 0, R.style.Widget_BleMeshCtl_Segment).apply {
                id = View.generateViewId()
                setText(label)
                unitGroup.addView(this, RadioGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        val custom = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
            addView(amount, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(unitGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        }
        val chipRow = FlowLayout(activity)
        val chips = ChoiceChips(chipRow) { index, fromUser ->
            val typing = index == presets.size
            custom.visibility = if (typing) View.VISIBLE else View.GONE
            if (typing && fromUser) amount.requestFocus()
        }
        presets.forEach { chips.add(ScriptDurationLabels.format(it)) }
        chips.add(activity.getString(R.string.duration_custom))

        // The current duration in the biggest unit it fills exactly.
        val unit = when {
            current % 60_000 == 0L -> 2
            current >= 1000 -> 1
            else -> 0
        }
        unitGroup.check(unitButtons[unit].id)
        amount.setText(ScriptDurationLabels.amount(current, units[unit].first))
        chips.select(presets.indexOf(current).takeIf { it >= 0 } ?: presets.size)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(column(chipRow, custom))
            .setPositiveButton(R.string.choose, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = if (chips.selected < presets.size) {
                    presets[chips.selected]
                } else {
                    val suffix = when (unitButtons.indexOfFirst { it.id == unitGroup.checkedRadioButtonId }) {
                        0 -> "ms"
                        2 -> "m"
                        else -> "s"
                    }
                    val number = amount.text.toString().trim().replace(',', '.')
                    number.takeIf { it.isNotEmpty() }?.let { BleMeshScript.durationMillis(it + suffix) }
                }
                if (chosen == null) {
                    amount.error = activity.getString(R.string.block_duration_error)
                    amount.requestFocus()
                    return@setOnClickListener
                }
                onChosen(chosen)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun editCount(current: Int, onChosen: (Int) -> Unit) {
        val picker = NumberPicker(activity).apply {
            minValue = 1
            maxValue = maxOf(MAX_PICKED_COUNT, current)
            value = current
            wrapSelectorWheel = false
            contentDescription = activity.getString(R.string.block_count_title)
        }
        val frame = FrameLayout(activity).apply {
            addView(picker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.block_count_title)
            .setView(frame)
            .setPositiveButton(R.string.choose) { _, _ ->
                // A typed count is kept only once the picker loses focus.
                picker.clearFocus()
                onChosen(picker.value)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun editComment(current: String, onChosen: (String) -> Unit) {
        val input = EditText(activity).apply {
            setText(current)
            setHint(R.string.block_comment_placeholder)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(MAX_COMMENT))
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.block_comment_title)
            .setView(column(input))
            .setPositiveButton(R.string.save) { _, _ -> onChosen(ScriptBlocks.commentText(input.text.toString())) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun editTimeOfDay(hour: Int, minute: Int, onChosen: (Int, Int) -> Unit) {
        TimePickerDialog(
            activity,
            { _, pickedHour, pickedMinute -> onChosen(pickedHour, pickedMinute) },
            hour,
            minute,
            DateFormat.is24HourFormat(activity),
        ).show()
    }

    fun editFade(currentSpec: String, onChosen: (Block.Fade) -> Unit) {
        val input = EditText(activity).apply {
            setText(currentSpec)
            setHint(R.string.block_fade_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.block_fade_title)
            .setView(column(input))
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = runCatching { Block.Fade(input.text.toString().trim()) }.getOrNull()
                if (parsed == null) {
                    input.error = activity.getString(R.string.block_fade_error)
                    input.requestFocus()
                    return@setOnClickListener
                }
                onChosen(parsed)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun editSetVar(currentName: String, currentExpr: String, onChosen: (Block.SetVar) -> Unit) {
        val nameInput = EditText(activity).apply {
            setText(currentName)
            setHint(R.string.block_var_name_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val exprInput = EditText(activity).apply {
            setText(currentExpr)
            setHint(R.string.block_var_expr_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.block_set_var_title)
            .setView(column(nameInput, exprInput))
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = runCatching {
                    Block.SetVar(nameInput.text.toString().trim(), exprInput.text.toString().trim())
                }.getOrNull()
                if (parsed == null) {
                    exprInput.error = activity.getString(R.string.block_set_var_error)
                    exprInput.requestFocus()
                    return@setOnClickListener
                }
                onChosen(parsed)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun editDynamicLine(currentLine: String, onChosen: (Block) -> Unit) {
        val input = EditText(activity).apply {
            setText(currentLine)
            setHint(R.string.block_dynamic_line_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.block_dynamic_line_title)
            .setView(column(input))
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cleaned = input.text.toString().trim()
                val block = runCatching {
                    val parsed = BleMeshScript.parseLine(cleaned, "<block>", 1)
                    if (parsed !is ScriptLine.Instruction) null else when (parsed.step) {
                        is DynamicColorStep, is DynamicWhiteStep -> Block.DynamicLine(cleaned, true, false)
                        is DynamicWaitStep -> Block.DynamicLine(cleaned, false, true)
                        is DynamicRainbowStep -> Block.DynamicLine(cleaned, true, true)
                        is LightCommand, is WaitStep, is RainbowStep -> ScriptBlocks.fromText(cleaned).singleOrNull()
                        else -> null
                    }
                }.getOrNull()
                if (block == null) {
                    input.error = activity.getString(R.string.block_dynamic_line_error)
                    input.requestFocus()
                    return@setOnClickListener
                }
                onChosen(block)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun choiceRow(choice: Choice, onClick: () -> Unit): View {
        val kind = BlockStyle.kind(choice.block)
        val icon = ImageView(activity).apply {
            setImageResource(BlockStyle.icon(choice.block))
            imageTintList = ColorStateList.valueOf(activity.getColor(kind.edge))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(activity.getColor(kind.background))
            }
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(activity).apply {
                    setText(BlockStyle.title(choice.block))
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl_CardTitle)
                },
            )
            addView(
                TextView(activity).apply {
                    setText(choice.help)
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl_Caption)
                },
            )
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            setBackgroundResource(selectableBackground())
            isClickable = true
            setOnClickListener { onClick() }
            addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(16) })
        }
    }

    private fun selectableBackground(): Int {
        val value = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    private fun column(vararg views: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), 0)
        views.forEach { addView(it) }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()

    companion object {
        const val DEFAULT_WAIT = 1000L
        const val DEFAULT_RAINBOW = 100L
        const val DEFAULT_COUNT = 3
        private const val MAX_PICKED_COUNT = 999
        private const val MAX_COMMENT = 200
    }
}
