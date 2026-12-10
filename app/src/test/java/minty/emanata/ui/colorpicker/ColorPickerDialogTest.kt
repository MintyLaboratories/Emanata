package minty.emanata.ui.colorpicker

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** The color picker dialog: what it opens on, picking, the hex field, OK and Cancel, rotation, and the optional rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ColorPickerDialogTest {
    /** Records every picker result it hears, in every instance. */
    class HostActivity : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Emanata)
            super.onCreate(savedInstanceState)
            supportFragmentManager.setFragmentResultListener(KEY, this) { _, result ->
                results += if (ColorPickerDialog.picked(result) == null) "canceled" else PickerColors.hex(ColorPickerDialog.picked(result)!!)
            }
        }

        companion object {
            const val KEY = "accent"
            val results = ArrayList<String>()
        }
    }

    private lateinit var controller: ActivityController<HostActivity>
    private val activity get() = controller.get()
    private val indigo = PickerColors.pack(0x4F, 0x46, 0xE5)

    @Before
    fun setUp() {
        HostActivity.results.clear()
        ShadowDialog.reset()
        controller = Robolectric.buildActivity(HostActivity::class.java).setup()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(initial: Int = indigo, offered: IntArray = IntArray(0), contrastWith: Int? = null) {
        ColorPickerDialog.show(activity.supportFragmentManager, HostActivity.KEY, initial, "Accent", offered, contrastWith)
        idle()
    }

    private fun shown(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }
    private fun dialog() = shown()!!
    private fun swatches() = dialog().findViewById<HexSwatchView>(R.id.color_picker_swatches)!!
    private fun hex() = dialog().findViewById<TextView>(R.id.color_picker_hex)!!
    private fun hexLayout() = dialog().findViewById<TextInputLayout>(R.id.color_picker_hex_layout)!!
    private fun ok() {
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    @Test
    fun opensOnTheInitialColorWithItsTitle() {
        open(PickerColors.pack(0x4F, 0x46, 0xE5) and 0x00FFFFFF)
        assertEquals("#4F46E5", hex().text.toString())
        assertEquals(indigo, swatches().color)
        assertEquals(-1, swatches().selectedIndex)
        assertEquals("Accent", dialog().findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
    }

    @Test
    fun aSwatchPickedFillsTheFieldAndOkSendsIt() {
        open()
        val s = swatches()
        val i = s.layout.cells.indexOfFirst { it.kind == HexLayout.Kind.GRAY && it.color == PickerColors.pack(0, 0, 0) }
        s.pick(i)
        assertEquals("#000000", hex().text.toString())
        ok()
        assertEquals(listOf("#000000"), HostActivity.results)
        assertNull(shown())
    }

    @Test
    fun sixTypedDigitsApplyAtOnceAndMarkTheirSwatch() {
        open()
        hex().text = "ffffff"
        assertEquals(PickerColors.pack(255, 255, 255), swatches().color)
        assertEquals(swatches().layout.indexOf(PickerColors.pack(255, 255, 255)), swatches().selectedIndex)
        assertNull(hexLayout().error)
        ok()
        assertEquals(listOf("#FFFFFF"), HostActivity.results)
    }

    @Test
    fun aBadCharacterIsFlaggedAndOkKeepsTheDialogOpen() {
        open()
        hex().text = "#12G"
        assertEquals("Use 6 hex digits (0–9, A–F), like #4F46E5", hexLayout().error)
        assertEquals(indigo, swatches().color)
        ok()
        assertNotNull(shown())
        assertTrue(HostActivity.results.isEmpty())
    }

    @Test
    fun anUnfinishedCodeIsNotFlaggedWhileTypingButOkRefusesIt() {
        open()
        hex().text = "#12"
        assertNull(hexLayout().error)
        ok()
        assertNotNull(hexLayout().error)
        assertNotNull(shown())
        hex().text = "#123456"
        assertNull(hexLayout().error)
        ok()
        assertEquals(listOf("#123456"), HostActivity.results)
    }

    @Test
    fun theShortFormAppliesOnOkExpanded() {
        open()
        hex().text = "#F0A"
        // Not applied while it may still grow to six digits.
        assertEquals(indigo, swatches().color)
        ok()
        assertEquals(listOf("#FF00AA"), HostActivity.results)
    }

    @Test
    fun cancelAndBackSendACancel() {
        open()
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(listOf("canceled"), HostActivity.results)
        assertNull(shown())

        open()
        dialog().cancel()
        idle()
        assertEquals(listOf("canceled", "canceled"), HostActivity.results)
    }

    @Test
    fun aRotationKeepsThePickAndWhatWasTyped() {
        open()
        val s = swatches()
        val i = s.layout.cells.indexOfFirst { it.kind == HexLayout.Kind.SWATCH && it.color != PickerColors.pack(255, 255, 255) }
        s.pick(i)
        val picked = s.layout.cells[i].color
        controller.recreate()
        idle()
        assertEquals(picked, swatches().color)
        assertEquals(i, swatches().selectedIndex)
        assertEquals(PickerColors.hex(picked), hex().text.toString())

        // An unfinished code survives too, and the picked color behind it.
        hex().text = "#AB"
        controller.recreate()
        idle()
        assertEquals("#AB", hex().text.toString())
        assertEquals(picked, swatches().color)
        hex().text = "#ABCDEF"
        ok()
        assertEquals(listOf("#ABCDEF"), HostActivity.results)
    }

    @Test
    fun offeredColorsGetARowOfTheirOwn() {
        open()
        assertEquals(View.GONE, dialog().findViewById<View>(R.id.color_picker_offered_scroll)!!.visibility)
        dialog().dismiss()
        idle()

        val theme = PickerColors.pack(0x12, 0x34, 0x56)
        open(offered = intArrayOf(theme, PickerColors.pack(200, 100, 0)))
        assertEquals(View.VISIBLE, dialog().findViewById<View>(R.id.color_picker_offered_scroll)!!.visibility)
        val row = dialog().findViewById<HexSwatchView>(R.id.color_picker_offered)!!
        row.pick(0)
        assertEquals("#123456", hex().text.toString())
        assertEquals(theme, swatches().color)
        assertEquals(0, row.selectedIndex)
    }

    @Test
    fun theContrastBadgeShowsTheRatioAndSaysLowBelowAa() {
        open()
        assertEquals(View.GONE, dialog().findViewById<View>(R.id.color_picker_contrast)!!.visibility)
        dialog().dismiss()
        idle()

        open(initial = PickerColors.pack(0, 0, 0), contrastWith = PickerColors.pack(255, 255, 255))
        val badge = dialog().findViewById<TextView>(R.id.color_picker_contrast)!!
        assertEquals(View.VISIBLE, badge.visibility)
        assertEquals("Contrast 21.0:1", badge.text.toString())
        // #777777 on white is 4.48:1: shown rounded down, and low.
        hex().text = "#777777"
        assertEquals("Contrast 4.4:1, low", badge.text.toString())
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPhoneStacksThePanesSwatchesFirst() {
        open()
        val panes = dialog().findViewById<LinearLayout>(R.id.color_picker_panes)!!
        assertEquals(LinearLayout.VERTICAL, panes.orientation)
        assertEquals(R.id.color_picker_coarse, panes.getChildAt(0).id)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aWideScreenPutsThePanesSideBySideFineFirst() {
        open()
        val panes = dialog().findViewById<LinearLayout>(R.id.color_picker_panes)!!
        assertEquals(LinearLayout.HORIZONTAL, panes.orientation)
        assertEquals(R.id.color_picker_fine, panes.getChildAt(0).id)
    }
}
