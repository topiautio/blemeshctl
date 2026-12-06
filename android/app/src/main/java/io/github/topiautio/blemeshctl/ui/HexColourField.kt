package io.github.topiautio.blemeshctl.ui

import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import io.github.topiautio.blemeshctl.R
import io.github.topiautio.blemeshctl.color.HexColour

/**
 * An editable colour code of six hexadecimal digits beside a colour wheel.
 *
 * Each complete code goes to [onPreview] as it is typed, so the wheel and the swatch follow.
 * [onCommit] gets it when the user presses Done, or, with [settleMillis], once a complete code has
 * stood that long: the field then sends like the wheel does when the finger lifts. A code shown
 * with [show] is never committed again.
 */
class HexColourField(
    private val input: EditText,
    private val onPreview: (Int) -> Unit = {},
    private val settleMillis: Long? = null,
    private val onCommit: (Int) -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private var committed: Int? = null
    private var quiet = false
    private val settled = Runnable { value()?.let(::commit) }

    init {
        input.filters = arrayOf(
            InputFilter { source, start, end, _, _, _ ->
                val typed = source.subSequence(start, end)
                // Returning null keeps the IME's own text and spans when nothing has to go.
                if (typed.all(HexColour::isHexDigit)) null else HexColour.clean(typed)
            },
            InputFilter.LengthFilter(HexColour.DIGITS),
        )
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(text: Editable) {
                if (quiet) return
                input.error = null
                handler.removeCallbacks(settled)
                val rgb = HexColour.parse(text) ?: return
                onPreview(rgb)
                settleMillis?.let { handler.postDelayed(settled, it) }
            }
        })
        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || enter) {
                done()
                true
            } else {
                false
            }
        }
    }

    /** The complete code in the field, or null while it is incomplete. */
    fun value(): Int? = HexColour.parse(input.text)

    /** Show [rgb], as chosen elsewhere; it counts as committed. */
    fun show(rgb: Int) {
        handler.removeCallbacks(settled)
        committed = rgb
        val text = HexColour.format(rgb)
        if (!input.text.toString().equals(text, ignoreCase = true)) {
            quiet = true
            input.setText(text)
            quiet = false
        }
        input.error = null
    }

    /** Explain on the field that the code is incomplete; false when it is complete. */
    fun showErrorIfIncomplete(): Boolean {
        if (value() != null) return false
        input.error = input.context.getString(R.string.colour_hex_error)
        input.requestFocus()
        return true
    }

    fun setEnabled(enabled: Boolean) {
        input.isEnabled = enabled
    }

    /** Stop a pending commit, for when the screen goes away. */
    fun release() {
        handler.removeCallbacks(settled)
    }

    private fun done() {
        handler.removeCallbacks(settled)
        if (showErrorIfIncomplete()) return
        input.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        value()?.let(::commit)
    }

    private fun commit(rgb: Int) {
        if (rgb == committed) return
        committed = rgb
        onCommit(rgb)
    }
}
