package minty.emanata.ui.colorpicker

import android.app.Dialog
import android.content.DialogInterface
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.theme.Oklab
import minty.emanata.util.Locales
import kotlin.math.roundToInt

/**
 * The color picker. Coarse pane: hexagon swatches (a honeycomb, grays, the current color).
 * Fine pane: a lightness by chroma square for the current hue, a hue strip, a hex field for
 * an exact color, optional recent and theme colors, and an optional contrast badge.
 * Opaque colors only. Opened with [show]; OK sends the picked color, Cancel, Back or a tap
 * outside sends a cancel, both as a fragment result under the caller's request key; read
 * either with [picked]. What was picked and typed survives a rotation.
 *
 * ```
 * fm.setFragmentResultListener("accent", owner) { _, result -> ColorPickerDialog.picked(result)?.let(::use) }
 * ColorPickerDialog.show(fm, "accent", current, getString(R.string.accent))
 * ```
 */
class ColorPickerDialog : DialogFragment() {
    private lateinit var swatches: HexSwatchView
    private var offered: HexSwatchView? = null
    private lateinit var hexLayout: TextInputLayout
    private lateinit var hex: TextInputEditText
    private lateinit var contrastText: TextView
    private lateinit var tone: ToneSquareView
    private lateinit var hueStrip: HueStripView

    /** Where a color came from: each source is left as the user set it. */
    private enum class Source { SWATCH, FIELD, FINE }

    /** The color the dialog would send now. */
    var color: Int = 0
        private set

    /** True while code, not the user, writes the hex field. */
    private var writing = false
    private var sent = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val context = requireContext()
        color = PickerColors.opaque(savedInstanceState?.getInt(STATE_COLOR) ?: args.getInt(ARG_INITIAL))
        val form = LayoutInflater.from(context).inflate(R.layout.color_picker_dialog, null)
        swatches = form.findViewById(R.id.color_picker_swatches)
        hexLayout = form.findViewById(R.id.color_picker_hex_layout)
        hex = form.findViewById(R.id.color_picker_hex)
        contrastText = form.findViewById(R.id.color_picker_contrast)
        tone = form.findViewById(R.id.color_picker_tone)
        form.findViewById<View>(R.id.color_picker_tone_keys).isVisible = resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY
        hueStrip = form.findViewById(R.id.color_picker_hue)
        arrange(form)

        swatches.color = color
        swatches.onPicked = { picked(it, Source.SWATCH) }
        // A gray has no hue of its own: the square keeps the one it had.
        savedInstanceState?.getFloat(STATE_HUE)?.let { tone.hue = it }
        tone.show(color)
        hueStrip.hue = tone.hue
        tone.onMoved = { picked(it, Source.FINE) }
        hueStrip.onHue = { h ->
            tone.hue = h
            picked(tone.color, Source.FINE)
        }
        HexLayout.strip(args.getIntArray(ARG_OFFERED) ?: IntArray(0))?.let { strip ->
            offered = form.findViewById<HexSwatchView>(R.id.color_picker_offered).apply {
                layout = strip
                color = this@ColorPickerDialog.color
                onPicked = { picked(it, Source.SWATCH) }
            }
            form.findViewById<View>(R.id.color_picker_offered_label).visibility = View.VISIBLE
            form.findViewById<View>(R.id.color_picker_offered_scroll).visibility = View.VISIBLE
        }
        if (savedInstanceState == null) write(PickerColors.hex(color))
        hex.doAfterTextChanged { typed() }
        hex.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                confirmField()
                true
            } else {
                false
            }
        }
        showContrast()

        val dialog = AlertDialog.Builder(context)
            .setTitle(args.getCharSequence(ARG_TITLE))
            .setView(form)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel) { _, _ -> send(null) }
            .create()
        // OK checks the field first: a color it cannot read keeps the dialog open.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (confirmField()) {
                    send(color)
                    dismiss()
                }
            }
        }
        return dialog
    }

    /** Side by side when both panes fit at full size, else stacked with the swatches first. */
    private fun arrange(form: View) {
        val panes = form.findViewById<LinearLayout>(R.id.color_picker_panes)
        val fine = form.findViewById<View>(R.id.color_picker_fine)
        val coarse = form.findViewById<HorizontalScrollView>(R.id.color_picker_coarse)
        panes.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.space_6)
        if (wide()) {
            panes.orientation = LinearLayout.HORIZONTAL
            panes.addView(fine, LinearLayout.LayoutParams(dpPx(FINE_PANE_DP), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
            panes.addView(coarse, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            panes.orientation = LinearLayout.VERTICAL
            panes.addView(coarse, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panes.addView(fine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = gap / 2 })
        }
    }

    private fun dpPx(dp: Float): Int = (dp * resources.displayMetrics.density).roundToInt()

    /** Width the coarse pane needs at its smallest pitch, in dp. */
    private fun coarseDp(): Float = HexLayout.COARSE.width * HexSwatchView.MIN_PITCH_DP / HexLayout.PITCH + COARSE_MARGIN_DP

    /** Width both panes need side by side, in dp. */
    private fun wideDp(): Float = FINE_PANE_DP + coarseDp() + PANES_EXTRA_DP

    /** The most the dialog may take, in dp. */
    private fun roomDp(): Float = resources.configuration.screenWidthDp * SCREEN_SHARE

    private fun wide(): Boolean = roomDp() >= wideDp()

    override fun onStart() {
        super.onStart()
        // AlertDialog caps its width below what the swatches want on tablets; take what they need, up to the screen.
        val want = if (wide()) wideDp() else coarseDp() + STACKED_EXTRA_DP
        dialog?.window?.setLayout(dpPx(minOf(want, roomDp())), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_COLOR, color)
        outState.putFloat(STATE_HUE, tone.hue)
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        send(null)
    }

    /** A color picked in one place, shown in all the others. */
    private fun picked(c: Int, source: Source) {
        color = PickerColors.opaque(c)
        swatches.color = color
        offered?.color = color
        if (source != Source.FIELD) write(PickerColors.hex(color))
        if (source != Source.FINE) {
            tone.show(color)
            hueStrip.hue = tone.hue
        }
        hexLayout.error = null
        showContrast()
    }

    private fun write(text: String) {
        writing = true
        hex.setText(text)
        hex.setSelection(text.length)
        writing = false
    }

    /** Six digits apply as typed; a character that can never make a color is flagged at once. */
    private fun typed() {
        if (writing) return
        val text = hex.text ?: ""
        when (PickerColors.hexEntry(text)) {
            PickerColors.HexEntry.FULL -> PickerColors.parseHex(text)?.let { picked(it, Source.FIELD) }
            PickerColors.HexEntry.INVALID -> hexLayout.error = getString(R.string.color_picker_hex_error)
            else -> hexLayout.error = null
        }
    }

    /** Takes the field's color (short form expanded); false, flagging it, when it holds none. */
    private fun confirmField(): Boolean {
        val c = PickerColors.parseHex(hex.text ?: "")
        if (c == null) {
            hexLayout.error = getString(R.string.color_picker_hex_error)
            return false
        }
        if (c != color) picked(c, Source.FIELD)
        // Short or lower case is spelled out in full.
        if (hex.text.toString() != PickerColors.hex(c)) write(PickerColors.hex(c))
        hexLayout.error = null
        return true
    }

    private fun showContrast() {
        val args = requireArguments()
        if (!args.containsKey(ARG_CONTRAST)) return
        val ratio = PickerColors.contrast(color, args.getInt(ARG_CONTRAST))
        // Rounded down, so 4.49 never shows as a passing 4.5.
        val shown = Locales.decimal(resources, Math.floor(ratio * 10) / 10, 1, fixed = true)
        val low = ratio < PickerColors.AA_TEXT
        contrastText.text = getString(if (low) R.string.color_picker_contrast_low else R.string.color_picker_contrast, shown)
        contrastText.setTextColor(
            // Amber as deep or pale as text needs to read on the dialog.
            if (low) Oklab.apart(MaterialColors.getColor(contrastText, R.attr.colorAiLoadModerate), swatches.backdrop, PickerColors.AA_TEXT)
            else MaterialColors.getColor(contrastText, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        contrastText.visibility = View.VISIBLE
    }

    /** Sends [c] (null: canceled) once. */
    private fun send(c: Int?) {
        if (sent) return
        sent = true
        val key = requireArguments().getString(ARG_KEY) ?: return
        parentFragmentManager.setFragmentResult(key, if (c == null) bundleOf(RESULT_CANCELED to true) else bundleOf(RESULT_COLOR to c))
    }

    companion object {
        private const val ARG_KEY = "key"
        private const val ARG_INITIAL = "initial"
        private const val ARG_TITLE = "title"
        private const val ARG_OFFERED = "offered"
        private const val ARG_CONTRAST = "contrast"
        private const val STATE_COLOR = "color"
        private const val STATE_HUE = "hue"
        private const val RESULT_COLOR = "color"
        private const val RESULT_CANCELED = "canceled"

        /** Fragment tag of the open picker. */
        const val TAG = "color_picker"

        /** Width of the fine pane beside the swatches. */
        private const val FINE_PANE_DP = 320f

        /** The swatch view's focus margins. */
        private const val COARSE_MARGIN_DP = 8f

        /** Dialog padding and the gap between the panes. */
        private const val PANES_EXTRA_DP = 72f
        private const val STACKED_EXTRA_DP = 48f

        /** The most of the screen's width the dialog takes. */
        private const val SCREEN_SHARE = 0.95f

        /**
         * Opens the picker on [initial] (alpha ignored) titled [title]. The result goes to
         * [fragmentManager]'s listener for [requestKey]: read it with [picked]. [offered] are
         * recent and theme colors shown in a row of their own (none: no row); [contrastWith],
         * when given, is the color the picked one goes with, and a badge shows their contrast,
         * amber and marked "low" below 4.5:1. An open picker is replaced, sending a cancel first.
         * False, with nothing opened, once [fragmentManager] has saved its state.
         */
        @JvmStatic
        @JvmOverloads
        fun show(
            fragmentManager: FragmentManager,
            requestKey: String,
            initial: Int,
            title: CharSequence,
            offered: IntArray = IntArray(0),
            contrastWith: Int? = null
        ): Boolean {
            if (fragmentManager.isStateSaved) return false
            (fragmentManager.findFragmentByTag(TAG) as? ColorPickerDialog)?.run {
                send(null)
                dismiss()
            }
            ColorPickerDialog().apply {
                arguments = bundleOf(
                    ARG_KEY to requestKey,
                    ARG_INITIAL to PickerColors.opaque(initial),
                    ARG_TITLE to title,
                    ARG_OFFERED to offered
                ).also { b -> contrastWith?.let { b.putInt(ARG_CONTRAST, PickerColors.opaque(it)) } }
            }.show(fragmentManager, TAG)
            return true
        }

        /** The opaque color a picker's [result] carries, or null when it was canceled. */
        @JvmStatic
        fun picked(result: Bundle): Int? = if (result.containsKey(RESULT_COLOR)) result.getInt(RESULT_COLOR) else null
    }
}
