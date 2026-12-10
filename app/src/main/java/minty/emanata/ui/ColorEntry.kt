package minty.emanata.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.theme.ThemeJson

/**
 * Asks for one color: the swap point for the color picker (F1026). Today a plain hex field with a swatch.
 * The picker is a DialogFragment answering through a fragment result, so wiring it replaces [ask] with a
 * request-key call; the caller listens for the result and keeps the key it is editing in saved state.
 */
object ColorEntry {
    /** Shows a dialog titled [title] starting at [initial]; [onPick] gets the opaque color chosen, not called on Cancel. */
    fun ask(context: Context, title: CharSequence, initial: Int, onPick: (Int) -> Unit): AlertDialog {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_color_entry, null)
        val layout = view.findViewById<TextInputLayout>(R.id.color_entry_layout)
        val input = view.findViewById<TextInputEditText>(R.id.color_entry_input)
        val swatch = view.findViewById<View>(R.id.color_entry_swatch)
        val outline = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOutline, 0)
        fun paint(color: Int?) {
            swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color ?: 0)
                setStroke((context.resources.displayMetrics.density).toInt().coerceAtLeast(1), outline)
            }
        }
        input.setText(ThemeJson.hex(initial).removePrefix("#"))
        paint(initial)
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        input.doAfterTextChanged { text ->
            val color = text?.toString()?.takeIf { it.length == 6 }?.let(ThemeJson::parseHex)
            paint(color)
            ok.isEnabled = color != null
            layout.error = if (color == null && (text?.length ?: 0) >= 6) context.getString(R.string.color_entry_invalid) else null
        }
        ok.setOnClickListener {
            val color = input.text?.toString()?.takeIf { it.length == 6 }?.let(ThemeJson::parseHex)
            if (color == null) {
                layout.error = context.getString(R.string.color_entry_invalid)
                return@setOnClickListener
            }
            dialog.dismiss()
            onPick(color)
        }
        return dialog
    }
}
