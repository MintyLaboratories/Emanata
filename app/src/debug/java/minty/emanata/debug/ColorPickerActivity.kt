package minty.emanata.debug

import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import minty.emanata.R
import minty.emanata.ui.colorpicker.ColorPickerDialog
import minty.emanata.ui.colorpicker.PickerColors

/**
 * Debug and bench builds only: opens the color picker ([ColorPickerDialog]) for checks by
 * eye and shows what it sent. Only the shell may start it:
 *
 * `adb shell am start -n <package>/minty.emanata.debug.ColorPickerActivity [--es color '#4F46E5']
 *  [--es title Accent] [--es offered '#112233,#C86400'] [--es contrast '#FFFFFF']`
 *
 * `offered` fills the recent and theme colors row; `contrast` shows the contrast badge
 * against that color. The picker opens at once; "Open again" reopens it on the last color.
 */
class ColorPickerActivity : AppCompatActivity() {
    private lateinit var text: TextView
    private var color = PickerColors.pack(0x4F, 0x46, 0xE5)
    private var last = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Emanata)
        super.onCreate(savedInstanceState)
        color = savedInstanceState?.getInt(STATE_COLOR) ?: intent.getStringExtra("color")?.let(PickerColors::parseHex) ?: color
        val pad = (16 * resources.displayMetrics.density).toInt()
        text = TextView(this).apply { setTextIsSelectable(true) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 3, pad, pad)
            addView(Button(this@ColorPickerActivity).apply {
                text = "Open again"
                setOnClickListener { open() }
            })
            addView(text)
        })
        supportFragmentManager.setFragmentResultListener(KEY, this) { _, result ->
            val picked = ColorPickerDialog.picked(result)
            if (picked != null) color = picked
            show(if (picked == null) "canceled" else "picked ${PickerColors.hex(picked)}")
        }
        show(savedInstanceState?.getString(STATE_TEXT) ?: "")
        if (savedInstanceState == null) open()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_COLOR, color)
        outState.putString(STATE_TEXT, last)
    }

    private fun open() {
        val offered = intent.getStringExtra("offered")?.split(',')?.mapNotNull(PickerColors::parseHex)?.toIntArray() ?: IntArray(0)
        val contrast = intent.getStringExtra("contrast")?.let(PickerColors::parseHex)
        ColorPickerDialog.show(supportFragmentManager, KEY, color, intent.getStringExtra("title") ?: "Color", offered, contrast)
    }

    private fun show(result: String) {
        last = result
        text.text = "Color: ${PickerColors.hex(color)}\n$result"
    }

    private companion object {
        const val KEY = "debug_color"
        const val STATE_COLOR = "color"
        const val STATE_TEXT = "text"
    }
}
