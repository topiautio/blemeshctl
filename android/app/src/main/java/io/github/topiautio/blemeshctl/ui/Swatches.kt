package io.github.topiautio.blemeshctl.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import io.github.topiautio.blemeshctl.R
import kotlin.math.roundToInt

private const val OPAQUE = 0xFF000000.toInt()

/** A small rounded colour sample with an outline, so white stays visible on a white card. */
fun swatchDrawable(context: Context, rgb: Int, radiusDp: Int): GradientDrawable {
    val density = context.resources.displayMetrics.density
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * density
        setColor(OPAQUE or rgb)
        setStroke(density.roundToInt().coerceAtLeast(1), context.getColor(R.color.text_secondary))
    }
}
