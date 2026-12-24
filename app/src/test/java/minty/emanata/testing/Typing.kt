package minty.emanata.testing

import android.app.Dialog
import android.view.WindowManager.LayoutParams
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Checks that [this], a dialog just opened, asks for the keyboard and that typing goes into [input], in place of [selected]. */
fun Dialog.assertTyping(input: TextView, selected: String) {
    assertTrue("the field has the focus", input.isFocused)
    assertEquals("the keyboard", LayoutParams.SOFT_INPUT_STATE_VISIBLE, window!!.attributes.softInputMode and LayoutParams.SOFT_INPUT_MASK_STATE)
    assertEquals("selected", selected, input.text.substring(input.selectionStart, input.selectionEnd))
}
