package minty.emanata.ui.colorpicker

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Colors in words for accessibility services. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ColorNamesTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun name(hex: String) = ColorNames.name(context, PickerColors.parseHex(hex)!!)

    @Test
    fun graysByLightness() {
        assertEquals("white", name("#FFFFFF"))
        assertEquals("black", name("#000000"))
        assertEquals("light gray", name("#D0D0D0"))
        assertEquals("gray", name("#808080"))
        assertEquals("dark gray", name("#404040"))
    }

    @Test
    fun huesWithLightnessAndMutedness() {
        assertEquals("red", name("#E02020"))
        assertEquals("orange", name("#F08020"))
        assertEquals("yellow", name("#F0D020"))
        assertEquals("green", name("#20A040"))
        assertEquals("blue", name("#3060E0"))
        assertEquals("dark blue", name("#1A237E"))
        assertEquals("light pink", name("#FFB6C8"))
        assertEquals("violet", name("#7C3AED"))
        assertTrue(name("#8A7F70").startsWith("grayish"))
    }

    @Test
    fun theDescriptionAddsTheHexCode() {
        assertEquals("dark blue, #1A237E", ColorNames.describe(context, PickerColors.parseHex("#1A237E")!!))
    }

    @Test
    fun everyCoarseSwatchHasAName() {
        for (c in HexLayout.coarse().cells.filter { it.pickable }) assertTrue(ColorNames.name(context, c.color).isNotBlank())
    }
}
