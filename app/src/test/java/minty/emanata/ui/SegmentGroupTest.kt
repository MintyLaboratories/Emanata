package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Segmented buttons share the width, wrap to two lines, then stack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SegmentGroupTest {
    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Emanata)

    private fun group(vararg texts: String, on: Context = context) = SegmentGroup(on).apply {
        isSingleSelection = true
        for (text in texts) {
            val button = MaterialButton(on, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            button.id = View.generateViewId()
            button.text = text
            // As Widget.Emanata.SheetSegment.
            button.setPaddingRelative(4, button.paddingTop, 4, button.paddingBottom)
            button.textSize = 14f
            addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    private fun SegmentGroup.at(width: Int): SegmentGroup = apply {
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        layout(0, 0, width, measuredHeight)
    }

    private val SegmentGroup.buttons get() = children.filterIsInstance<MaterialButton>().toList()

    private fun assertWhole(group: SegmentGroup) = group.buttons.filter { it.visibility == View.VISIBLE }.forEach { b ->
        val layout = b.layout
        assertEquals(b.text.toString(), b.text.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue("${b.text}", (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
        assertTrue("${b.text}", layout.height <= b.height - b.compoundPaddingTop - b.compoundPaddingBottom)
    }

    @Test
    fun shortTextsShareOneLine() {
        val group = group("Off", "On", "Auto").at(312)
        assertEquals(LinearLayout.HORIZONTAL, group.orientation)
        assertEquals(listOf(1, 1, 1), group.buttons.map { it.lineCount })
        assertTrue(group.buttons.maxOf { it.width } - group.buttons.minOf { it.width } <= 2)
        assertWhole(group)
    }

    @Test
    fun longerOnesTakeTwoLinesAtOneHeight() {
        val group = group("Left to right", "Right to left", "Top to bottom", "Auto").at(312)
        assertEquals(LinearLayout.HORIZONTAL, group.orientation)
        assertEquals(listOf(2, 2, 2, 1), group.buttons.map { it.lineCount })
        assertEquals(1, group.buttons.map { it.height }.distinct().size)
        assertWhole(group)
    }

    @Test
    fun aWordTooLongForItsShareStacksThem() {
        val group = group("System", "Orientation unchangeable", "Landscape").at(200)
        assertEquals(LinearLayout.VERTICAL, group.orientation)
        assertEquals(listOf(200, 200, 200), group.buttons.map { it.width })
        assertWhole(group)
        // Room again: side by side, as styled.
        group.at(900)
        assertEquals(LinearLayout.HORIZONTAL, group.orientation)
        assertEquals(listOf(1, 1, 1), group.buttons.map { it.lineCount })
        assertTrue(group.buttons.all { it.insetTop > 0 && it.width < 310 })
        assertWhole(group)
    }

    /** Three buttons with icons and one without, as the reading direction is laid out. */
    private fun directions(last: String = "Auto", on: Context = context) = SegmentGroup(on).apply {
        val named = group("Left to right", "Right to left", "Top to bottom", last, on = on)
        for ((i, button) in named.buttons.withIndex()) {
            named.removeView(button)
            if (i < 3) button.icon = ContextCompat.getDrawable(on, listOf(R.drawable.ic_arrow_right, R.drawable.ic_arrow_left, R.drawable.ic_arrow_down)[i])
            addView(button)
        }
        SegmentGroup::class.java.getDeclaredMethod("onFinishInflate").apply { isAccessible = true }.invoke(this)
    }

    @Test
    fun namesShowWhileAllFitOnOneLine() {
        val group = directions().at(600)
        assertEquals(listOf("Left to right", "Right to left", "Top to bottom", "Auto"), group.buttons.map { "${it.text}" })
        assertTrue(group.buttons.all { it.icon == null && it.contentDescription == null && it.tooltipText == null && it.lineCount == 1 })
        assertWhole(group)
    }

    @Test
    fun iconsStandForNamesThatDoNotFit() {
        val group = directions().at(312)
        assertEquals(LinearLayout.HORIZONTAL, group.orientation)
        assertEquals(listOf("", "", "", "Auto"), group.buttons.map { "${it.text}" })
        val names = listOf("Left to right", "Right to left", "Top to bottom", null)
        assertEquals(names, group.buttons.map { it.contentDescription })
        assertEquals(names, group.buttons.map { it.tooltipText })
        assertEquals(1, group.buttons.map { it.height }.distinct().size)
        for (button in group.buttons.take(3)) {
            val icon = button.compoundDrawablesRelative[0].bounds
            assertEquals(button.width / 2f, button.paddingStart + icon.exactCenterX(), 1f)
        }
        // Room again, then none again.
        group.at(600)
        assertEquals("Left to right", "${group.buttons[0].text}")
        assertEquals(null, group.buttons[0].contentDescription)
        assertWhole(group)
        assertEquals("", "${group.at(312).buttons[0].text}")
    }

    @Test
    fun theIconsAreDrawnInTheMiddleOfTheirButtons() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.get().apply { setTheme(R.style.Theme_Emanata) }
        val group = directions(on = activity)
        activity.setContentView(group, ViewGroup.LayoutParams(312, ViewGroup.LayoutParams.WRAP_CONTENT))
        controller.setup()
        shadowOf(Looper.getMainLooper()).idle()
        for (button in group.buttons.take(3)) {
            val picture = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888).also { button.draw(Canvas(it)) }
            val inked = (button.width / 4 until button.width * 3 / 4).flatMap { x -> (button.height / 4 until button.height * 3 / 4).map { x to it } }
                .filter { (x, y) -> Color.alpha(picture.getPixel(x, y)) > 100 }
            assertTrue("${button.contentDescription} is drawn", inked.size > 20)
            assertEquals(button.width / 2f, inked.map { it.first }.let { it.min() + it.max() + 1 } / 2f, 2f)
            assertEquals(button.height / 2f, inked.map { it.second }.let { it.min() + it.max() + 1 } / 2f, 2f)
        }
    }

    @Test
    fun anotherTextTooLongEvenSoStacksAllByName() {
        val group = directions(last = "Automatically").at(200)
        assertEquals(LinearLayout.VERTICAL, group.orientation)
        assertEquals("Left to right", "${group.buttons[0].text}")
        assertTrue(group.buttons.all { it.icon == null })
        assertWhole(group)
    }

    @Test
    fun aHiddenButtonTakesNoShare() {
        val group = group("Left to right", "Right to left", "Top to bottom")
        group.buttons[2].visibility = View.GONE
        group.at(240)
        assertEquals(listOf(1, 1), group.buttons.take(2).map { it.lineCount })
        assertWhole(group)
    }
}
