package io.github.topiautio.blemeshctl.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.color.HexColour
import io.github.topiautio.blemeshctl.script.Block
import io.github.topiautio.blemeshctl.script.BlockEdit
import io.github.topiautio.blemeshctl.script.BlockProblem
import io.github.topiautio.blemeshctl.script.BlockRow
import io.github.topiautio.blemeshctl.script.ScriptBlocks
import io.github.topiautio.blemeshctl.script.Slot
import kotlin.math.roundToInt

/**
 * The block editor: the script as coloured blocks in [list], one row per block, with a repeat
 * drawn around what it holds. A value changes when it is tapped, a block moves by dragging its
 * handle or from its menu, and every change can be undone. Nothing here sends anything to a light.
 *
 * [list] must sit directly in the only child of [scroll]; [banner] shows what the whole script lacks.
 */
class BlockEditor(
    private val activity: Activity,
    private val scroll: ScrollView,
    private val list: LinearLayout,
    private val banner: TextView,
    /** The colour a new colour block starts with, as 0xRRGGBB. */
    private val newColour: () -> Int,
    private val status: (String) -> Unit,
    private val onChange: () -> Unit,
) {
    /** The block being dragged; it is also the drag's local state, so other drags are ignored. */
    private class Drag(val path: List<Int>, val view: View)

    /** Where a drop would go, and the y in [list] where the indicator line is drawn. */
    private class Target(val slot: Slot, val lineY: Int)

    /** A drag shadow held where the finger touched the handle, not by its middle. */
    private class Shadow(view: View, private val touch: Point) : View.DragShadowBuilder(view) {
        override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
            super.onProvideShadowMetrics(outShadowSize, outShadowTouchPoint)
            outShadowTouchPoint.set(touch.x.coerceIn(0, outShadowSize.x), touch.y.coerceIn(0, outShadowSize.y))
        }
    }

    private val dialogs = BlockDialogs(activity)
    private val history = ArrayDeque<List<Block>>()
    private var rows: List<Pair<BlockRow, View>> = emptyList()
    private var drag: Drag? = null
    private var dragY = 0f
    private var scrollStep = 0
    private val indicator = GradientDrawable().apply {
        setColor(activity.getColor(R.color.accent))
        cornerRadius = dp(2).toFloat()
    }
    private val autoScroll = object : Runnable {
        override fun run() {
            if (scrollStep == 0 || drag == null) return
            scroll.scrollBy(0, scrollStep)
            showTarget()
            scroll.postOnAnimation(this)
        }
    }

    var blocks: List<Block> = emptyList()
        private set

    val canUndo: Boolean
        get() = history.isNotEmpty()

    init {
        scroll.setOnDragListener { _, event -> onDrag(event) }
    }

    /**
     * Show [blocks] in place of the current ones, which cannot be undone. The same blocks, as after
     * a look at the text, keep the earlier changes undoable.
     */
    fun load(blocks: List<Block>) {
        if (blocks != this.blocks) history.clear()
        this.blocks = blocks
        render()
        onChange()
    }

    fun undo() {
        blocks = history.removeLastOrNull() ?: return
        render()
        onChange()
    }

    /** Ask which block to add at the end of the script. */
    fun addAtEnd() = add(Slot(emptyList(), blocks.size))

    /** Scroll to the block [problem] is about, or to the top for the whole script. */
    fun reveal(problem: BlockProblem) {
        val path = problem.path
        val view = if (path == null) banner else lineView(path) ?: return
        scrollTo(view)
    }

    fun problemText(problem: BlockProblem): String = activity.getString(BlockStyle.problem(problem.kind))

    private fun edit(next: List<Block>, focus: List<Int>? = null) {
        if (next == blocks) return
        history.addLast(blocks)
        while (history.size > MAX_UNDO) history.removeFirst()
        blocks = next
        render()
        onChange()
        focus?.let(::lineView)?.let(::scrollTo)
    }

    private fun applyEdit(edit: BlockEdit) = edit(edit.blocks, edit.path)

    private fun replace(path: List<Int>, block: Block) = edit(ScriptBlocks.replace(blocks, path, block))

    private fun add(slot: Slot) {
        dialogs.chooseBlock(newColour()) { block -> applyEdit(ScriptBlocks.insert(blocks, slot, block)) }
    }

    // Drawing.

    private fun render() {
        list.removeAllViews()
        val problems = ScriptBlocks.problems(blocks)
        val whole = problems.firstOrNull { it.path == null }
        banner.visibility = if (whole == null) View.GONE else View.VISIBLE
        if (whole != null) {
            val empty = whole.kind == BlockProblem.Kind.EMPTY_SCRIPT
            banner.text = if (empty) activity.getString(R.string.block_empty_script) else problemText(whole)
            banner.setTextColor(activity.getColor(if (empty) R.color.text_secondary else R.color.warning_text))
        }
        val byBlock = problems.filter { it.path != null }.groupBy { it.path }
        rows = ScriptBlocks.rows(blocks).map { row -> row to rowView(row, byBlock) }
        rows.forEach { (_, view) -> list.addView(view) }
    }

    private fun lineView(path: List<Int>): View? =
        rows.firstOrNull { (row, _) -> row is BlockRow.Line && row.path == path }?.second

    private fun scrollTo(view: View) {
        // A new row has no size until it is laid out.
        view.post { view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), false) }
    }

    /** A row: one guide line per container it is inside, then its card. */
    private fun rowView(row: BlockRow, problems: Map<List<Int>?, List<BlockProblem>>): View {
        val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        repeat(row.depth) {
            line.addView(
                View(activity).apply { setBackgroundColor(activity.getColor(R.color.block_repeat_edge)) },
                LinearLayout.LayoutParams(dp(GUIDE), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginStart = dp(GUIDE_START)
                    marginEnd = dp(INDENT - GUIDE - GUIDE_START)
                },
            )
        }
        val card = when (row) {
            is BlockRow.Line -> blockCard(row, problems[row.path].orEmpty())
            is BlockRow.Empty -> emptyCard(row)
            is BlockRow.End -> endCard(row)
        }
        line.addView(
            card,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(GAP)
                bottomMargin = dp(GAP)
            },
        )
        return line
    }

    private fun blockCard(row: BlockRow.Line, problems: List<BlockProblem>): View {
        val block = row.block
        val kind = BlockStyle.kind(block)
        val title = activity.getString(BlockStyle.title(block))
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(kind)
            setPadding(0, dp(2), 0, dp(2))
        }
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
        }
        val handle = ImageView(activity).apply {
            setImageResource(R.drawable.ic_drag_handle)
            imageTintList = ColorStateList.valueOf(activity.getColor(R.color.text_secondary))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = activity.getString(R.string.block_drag, title)
            // A screen reader cannot drag, so a tap opens the menu with Siirrä ylös and Siirrä alas.
            setOnClickListener { showMenu(it, row.path) }
        }
        dragFromHandle(handle, row.path, card)
        val icon = ImageView(activity).apply {
            setImageResource(BlockStyle.icon(block))
            imageTintList = ColorStateList.valueOf(activity.getColor(kind.edge))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val sentence = FlowLayout(activity)
        fillSentence(sentence, row.path, block)
        val more = ImageButton(activity, null, 0, R.style.Widget_BleMeshCtl_IconButton).apply {
            setImageResource(R.drawable.ic_more_vert)
            contentDescription = activity.getString(R.string.block_actions, title)
            setOnClickListener { showMenu(it, row.path) }
        }
        top.addView(handle, LinearLayout.LayoutParams(dp(40), dp(48)))
        top.addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
        top.addView(sentence, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(more, LinearLayout.LayoutParams(dp(48), dp(48)))
        card.addView(top)

        val notes = problems.map { problemText(it) to R.color.warning_text }.toMutableList()
        if (block is Block.Rainbow) {
            val round = ScriptDurationLabels.format(block.millis * ScriptDurationLabels.RAINBOW_COLOURS)
            notes += activity.getString(R.string.block_rainbow_round, round) to R.color.text_secondary
        }
        for ((note, colour) in notes) {
            card.addView(
                TextView(activity).apply {
                    text = note
                    setTextAppearance(R.style.TextAppearance_BleMeshCtl_Caption)
                    setTextColor(activity.getColor(colour))
                    setPadding(dp(NOTE_START), 0, dp(12), dp(6))
                },
            )
        }
        card.setOnLongClickListener { startDrag(row.path, card, null) }
        return card
    }

    /** The block's words, with its values as buttons that open their editors. */
    private fun fillSentence(sentence: ViewGroup, path: List<Int>, block: Block) {
        fun words(text: String, title: Boolean = false) {
            sentence.addView(
                TextView(activity).apply {
                    this.text = text
                    setTextAppearance(if (title) R.style.TextAppearance_BleMeshCtl_CardTitle else R.style.TextAppearance_BleMeshCtl)
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = dp(48)
                },
            )
        }
        fun value(text: String, swatch: Int? = null, onClick: () -> Unit) {
            sentence.addView(
                Button(activity, null, 0, R.style.Widget_BleMeshCtl_Chip).apply {
                    this.text = text
                    setPadding(dp(14), 0, dp(14), 0)
                    if (swatch != null) {
                        val drawable = swatchDrawable(activity, swatch, 9).apply { setSize(dp(18), dp(18)) }
                        setCompoundDrawablesRelativeWithIntrinsicBounds(drawable, null, null, null)
                        // The chip style tints icons; a swatch must keep its own colour.
                        compoundDrawableTintList = null
                    }
                    setOnClickListener { onClick() }
                },
            )
        }
        fun brightness(current: Int, change: (Int) -> Block) {
            words(activity.getString(R.string.block_brightness))
            value(activity.getString(R.string.block_brightness_value, current)) {
                dialogs.editBrightness(current) { replace(path, change(it)) }
            }
        }

        val title = activity.getString(BlockStyle.title(block))
        when (block) {
            Block.On, Block.Off, is Block.Forever -> words(title, title = true)
            is Block.Colour -> {
                words(title, title = true)
                value(activity.getString(R.string.block_colour_value, HexColour.format(block.rgb)), swatch = block.rgb) {
                    dialogs.editColour(block.rgb) { replace(path, block.copy(rgb = it)) }
                }
                brightness(block.brightness) { block.copy(brightness = it) }
            }
            is Block.White -> {
                words(title, title = true)
                brightness(block.brightness) { Block.White(it) }
            }
            is Block.Wait -> {
                words(title, title = true)
                value(ScriptDurationLabels.format(block.millis)) {
                    dialogs.editDuration(R.string.block_wait_title, block.millis, ScriptDurationLabels.WAIT) { replace(path, Block.Wait(it)) }
                }
            }
            is Block.WaitUntil -> {
                words(title, title = true)
                value(String.format(java.util.Locale.ROOT, "%02d:%02d", block.hour, block.minute)) {
                    dialogs.editTimeOfDay(block.hour, block.minute) { h, m -> replace(path, Block.WaitUntil(h, m)) }
                }
            }
            is Block.Rainbow -> {
                words(title, title = true)
                value(ScriptDurationLabels.format(block.millis)) {
                    dialogs.editDuration(R.string.block_rainbow_title, block.millis, ScriptDurationLabels.RAINBOW) {
                        replace(path, Block.Rainbow(it))
                    }
                }
                words(activity.getString(R.string.block_per_colour))
            }
            is Block.Fade -> {
                words(title, title = true)
                value(block.spec) {
                    dialogs.editFade(block.spec) { replace(path, it) }
                }
            }
            is Block.SetVar -> {
                words(title, title = true)
                value("${block.name} = ${block.expr}") {
                    dialogs.editSetVar(block.name, block.expr) { replace(path, it) }
                }
            }
            is Block.DynamicLine -> {
                value(block.line) {
                    dialogs.editDynamicLine(block.line) { replace(path, it) }
                }
            }
            is Block.Repeat -> {
                words(title, title = true)
                if (block.countVar != null) {
                    words("$${block.countVar}")
                } else {
                    value(block.count.toString()) { dialogs.editCount(block.count) { replace(path, block.copy(count = it)) } }
                    words(activity.resources.getQuantityString(R.plurals.block_times, block.count))
                }
            }
            is Block.Comment -> value(block.text.ifEmpty { activity.getString(R.string.block_comment_placeholder) }) {
                dialogs.editComment(block.text) { replace(path, Block.Comment(it)) }
            }
        }
    }

    /** The inside of an empty repeat: tap to add the first block, or drop one here. */
    private fun emptyCard(row: BlockRow.Empty): View = TextView(activity).apply {
        setText(R.string.block_empty_inside)
        setTextAppearance(R.style.TextAppearance_BleMeshCtl_Caption)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(52)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(CORNER).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), activity.getColor(R.color.block_repeat_edge), dp(6).toFloat(), dp(4).toFloat())
        }
        foreground = activity.getDrawable(selectableBackground())
        setOnClickListener { add(Slot(row.container, 0)) }
    }

    /** The bottom of a repeat, with a button that adds to its end. */
    private fun endCard(row: BlockRow.End): View {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground(BlockKind.REPEAT)
            minimumHeight = dp(16)
        }
        // An empty repeat has its own button inside.
        if (row.block.body.isNotEmpty()) {
            bar.addView(
                Button(activity, null, 0, R.style.Widget_BleMeshCtl_TextButton).apply {
                    setText(R.string.block_add_inside)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_add, 0, 0, 0)
                    compoundDrawablePadding = dp(4)
                    compoundDrawableTintList = activity.getColorStateList(R.color.text_accent)
                    setOnClickListener { add(Slot(row.container, row.block.body.size)) }
                },
            )
        }
        return bar
    }

    private fun cardBackground(kind: BlockKind) = GradientDrawable().apply {
        cornerRadius = dp(CORNER).toFloat()
        setColor(activity.getColor(kind.background))
        setStroke(dp(1), activity.getColor(kind.edge))
    }

    private fun selectableBackground(): Int {
        val value = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    // Menu.

    private fun showMenu(anchor: View, path: List<Int>) {
        val block = ScriptBlocks.get(blocks, path)
        val up = ScriptBlocks.moveUp(blocks, path)
        val down = ScriptBlocks.moveDown(blocks, path)
        PopupMenu(activity, anchor).apply {
            menu.add(R.string.block_add_below).setOnMenuItemClickListener {
                add(Slot(path.dropLast(1), path.last() + 1))
                true
            }
            menu.add(R.string.block_move_up).setEnabled(up != null).setOnMenuItemClickListener {
                up?.let(::applyEdit)
                true
            }
            menu.add(R.string.block_move_down).setEnabled(down != null).setOnMenuItemClickListener {
                down?.let(::applyEdit)
                true
            }
            menu.add(R.string.block_duplicate).setOnMenuItemClickListener {
                applyEdit(ScriptBlocks.duplicate(blocks, path))
                true
            }
            menu.add(R.string.delete).setOnMenuItemClickListener {
                edit(ScriptBlocks.remove(blocks, path))
                status(activity.getString(R.string.block_deleted, activity.getString(BlockStyle.title(block))))
                true
            }
        }.show()
    }

    // Dragging.

    // Touching the handle lifts the block at once; its click listener is the accessible path.
    @SuppressLint("ClickableViewAccessibility")
    private fun dragFromHandle(handle: View, path: List<Int>, card: View) {
        handle.setOnTouchListener { _, event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN) return@setOnTouchListener false
            val parent = handle.parent as View
            val touch = Point((parent.left + handle.left + event.x).roundToInt(), (parent.top + handle.top + event.y).roundToInt())
            startDrag(path, card, touch)
        }
    }

    private fun startDrag(path: List<Int>, card: View, touch: Point?): Boolean {
        if (drag != null) return false
        val started = Drag(path, card)
        // Set first: the drag's first event may arrive before startDragAndDrop returns.
        drag = started
        val shadow = if (touch == null) View.DragShadowBuilder(card) else Shadow(card, touch)
        if (!card.startDragAndDrop(null, shadow, started, View.DRAG_FLAG_OPAQUE)) {
            drag = null
            return false
        }
        card.alpha = DRAGGED_ALPHA
        card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        indicator.setBounds(0, 0, 0, 0)
        list.overlay.add(indicator)
        return true
    }

    private fun onDrag(event: DragEvent): Boolean {
        // Text dragged from another app is not a block.
        val current = event.localState as? Drag ?: return false
        when (event.action) {
            DragEvent.ACTION_DRAG_LOCATION -> {
                dragY = event.y
                showTarget()
                scrollNearEdges()
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                scrollStep = 0
                indicator.setBounds(0, 0, 0, 0)
                list.invalidate()
            }
            DragEvent.ACTION_DROP -> {
                scrollStep = 0
                target(event.y, current)?.let { target -> ScriptBlocks.move(blocks, current.path, target.slot) }?.let(::applyEdit)
            }
            DragEvent.ACTION_DRAG_ENDED -> finishDrag()
        }
        return true
    }

    /** Where a block dropped at [y] in [scroll] would go; null inside the dragged block itself. */
    private fun target(y: Float, current: Drag): Target? {
        val listY = (y + scroll.scrollY - (list.parent as View).top - list.top).roundToInt()
        val hit = rows.firstOrNull { (_, view) -> listY < view.bottom }
        val target = if (hit == null) {
            // Below every block: the end of the script.
            Target(Slot(emptyList(), blocks.size), rows.lastOrNull()?.second?.bottom ?: 0)
        } else {
            val (row, view) = hit
            val lowerHalf = listY >= (view.top + view.bottom) / 2
            Target(ScriptBlocks.dropSlot(row, lowerHalf), if (lowerHalf) view.bottom else view.top)
        }
        return target.takeIf { ScriptBlocks.canMove(current.path, it.slot) }
    }

    private fun showTarget() {
        val current = drag ?: return
        val target = target(dragY, current)
        if (target == null) {
            indicator.setBounds(0, 0, 0, 0)
        } else {
            val left = target.slot.parent.size * dp(INDENT)
            indicator.setBounds(left, target.lineY - dp(2), list.width, target.lineY + dp(2))
        }
        list.invalidate()
    }

    private fun scrollNearEdges() {
        val edge = dp(EDGE)
        val step = when {
            dragY < edge -> -dp(SCROLL_STEP)
            dragY > scroll.height - edge -> dp(SCROLL_STEP)
            else -> 0
        }
        val starting = scrollStep == 0 && step != 0
        scrollStep = step
        if (starting) scroll.postOnAnimation(autoScroll)
    }

    private fun finishDrag() {
        scrollStep = 0
        scroll.removeCallbacks(autoScroll)
        list.overlay.remove(indicator)
        drag?.view?.alpha = 1f
        drag = null
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MAX_UNDO = 50
        const val INDENT = 24
        const val GUIDE = 3
        const val GUIDE_START = 10
        const val GAP = 3
        const val CORNER = 12
        const val NOTE_START = 74
        const val EDGE = 56
        const val SCROLL_STEP = 10
        const val DRAGGED_ALPHA = 0.4f
    }
}
