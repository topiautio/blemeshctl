package io.github.topiautio.blemeshctl.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.roundToInt

/** Lays its children out in rows, wrapping to a new row when one is full: chips and action buttons. */
class FlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {
    private val spacing = (8 * resources.displayMetrics.density).roundToInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val unlimited = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
        val limit = if (unlimited) Int.MAX_VALUE else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var x = 0
        var y = 0
        var rowHeight = 0
        var widest = 0
        for (child in visibleChildren()) {
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            if (x > 0 && x + child.measuredWidth > limit) {
                x = 0
                y += rowHeight + spacing
                rowHeight = 0
            }
            x += child.measuredWidth
            widest = max(widest, x)
            x += spacing
            rowHeight = max(rowHeight, child.measuredHeight)
        }
        setMeasuredDimension(
            resolveSize(widest + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(y + rowHeight + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val width = right - left
        val limit = width - paddingLeft - paddingRight
        val rightToLeft = layoutDirection == View.LAYOUT_DIRECTION_RTL
        var x = 0
        var y = 0
        var rowHeight = 0
        for (child in visibleChildren()) {
            if (x > 0 && x + child.measuredWidth > limit) {
                x = 0
                y += rowHeight + spacing
                rowHeight = 0
            }
            val childLeft = if (rightToLeft) width - paddingRight - x - child.measuredWidth else paddingLeft + x
            val childTop = paddingTop + y
            child.layout(childLeft, childTop, childLeft + child.measuredWidth, childTop + child.measuredHeight)
            x += child.measuredWidth + spacing
            rowHeight = max(rowHeight, child.measuredHeight)
        }
    }

    private fun visibleChildren(): List<View> =
        (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }
}
