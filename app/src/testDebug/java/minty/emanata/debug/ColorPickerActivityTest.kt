package minty.emanata.debug

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ui.colorpicker.HexSwatchView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** The debug screen that opens the color picker from the shell. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ColorPickerActivityTest {
    @Test
    fun opensThePickerFromItsExtrasAndShowsWhatItSent() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ColorPickerActivity::class.java)
            .putExtra("color", "#123456").putExtra("offered", "#112233,nonsense,#C86400").putExtra("contrast", "#FFFFFF")
        val activity = Robolectric.buildActivity(ColorPickerActivity::class.java, intent).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("#123456", dialog.findViewById<TextView>(R.id.color_picker_hex)!!.text.toString())
        assertEquals(2, dialog.findViewById<HexSwatchView>(R.id.color_picker_offered)!!.layout.cells.size)
        assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.color_picker_contrast)!!.visibility)

        dialog.findViewById<HexSwatchView>(R.id.color_picker_offered)!!.pick(1)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.findViewById<View>(android.R.id.content).let { root ->
            val found = ArrayList<View>()
            root.findViewsWithText(found, "picked #C86400", View.FIND_VIEWS_WITH_TEXT)
            found.isNotEmpty()
        })
    }
}
