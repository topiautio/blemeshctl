package io.github.topiautio.blemeshctl.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.EditText
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.color.ColorWheelView
import io.github.topiautio.blemeshctl.color.HexColour

/**
 * A colour wheel with an editable colour code in a dialog. Nothing is sent: [show]'s callback gets
 * the chosen colour as 0xRRGGBB, exactly as typed or as picked on the wheel.
 */
class ColourPickerDialog(private val activity: Activity) {
    // A dialog's content has no parent to inflate into.
    @SuppressLint("InflateParams")
    fun show(title: CharSequence, initial: Int, onChosen: (Int) -> Unit) {
        val content = activity.layoutInflater.inflate(R.layout.dialog_colour, null)
        val wheel = content.findViewById<ColorWheelView>(R.id.dialogWheel)
        val swatch = content.findViewById<View>(R.id.dialogSwatch)
        fun paint(rgb: Int) {
            swatch.background = swatchDrawable(activity, rgb, 8)
        }

        val field = HexColourField(
            content.findViewById<EditText>(R.id.dialogHex),
            onPreview = { rgb ->
                HexColour.wheelRgb(rgb).let { wheel.setRgb(it.red, it.green, it.blue) }
                paint(rgb)
            },
        )
        HexColour.wheelRgb(initial).let { wheel.setRgb(it.red, it.green, it.blue) }
        field.show(initial)
        paint(initial)
        wheel.setOnColorChangedListener { picked ->
            val rgb = HexColour.rgb(picked)
            field.show(rgb)
            paint(rgb)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(R.string.choose, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // A half-typed code is neither the old colour nor a new one, so say so instead.
                if (field.showErrorIfIncomplete()) return@setOnClickListener
                onChosen(HexColour.rgb(wheel.selectedRgb))
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { field.release() }
        dialog.show()
    }
}
