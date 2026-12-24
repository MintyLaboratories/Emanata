package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.compact.Pixels
import minty.emanata.compact.Png
import minty.emanata.data.Prefs
import minty.emanata.data.ScreenBrightness
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The crop screen keeps its work through a resized window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw400dp-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CropActivityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun theCropScreenIsAsBrightAsTheReader() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val dim = ScreenBrightness(auto = false, percent = 20)
        Prefs(context).screenBrightness = dim
        val page = tmp.newFile("page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val controller = Robolectric.buildActivity(CropActivity::class.java, Intent(context, CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)).create()
        assertEquals(dim.level!!, controller.get().window.attributes.screenBrightness, 0f)
        controller.destroy()
    }

    @Test
    fun theBarAndButtonsReadOnBlackInLightAndDark() {
        val page = tmp.newFile("page.png").apply { writeBytes(TestImages.png(26, 40)) }
        for (mode in listOf("notnight", "night")) {
            RuntimeEnvironment.setQualifiers("+$mode")
            val intent = Intent(ApplicationProvider.getApplicationContext<Application>(), CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
            val controller = Robolectric.buildActivity(CropActivity::class.java, intent).setup()
            val crop = controller.get()
            idleUntil("the page loaded") { crop.findViewById<View>(R.id.crop_progress).visibility != View.VISIBLE }
            val screen = crop.window.decorView.let { view -> Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) } }
            val black = screen.getPixel(screen.width - 2, 2)
            assertEquals(mode, Color.BLACK, black)
            val bar = crop.findViewById<MaterialToolbar>(R.id.crop_toolbar)
            val arrow = bar.navigationIcon!!.let { icon ->
                val at = Bitmap.createBitmap(icon.intrinsicWidth, icon.intrinsicHeight, Bitmap.Config.ARGB_8888)
                icon.setBounds(0, 0, at.width, at.height)
                icon.draw(Canvas(at))
                // Across its shaft.
                at.getPixel(at.width / 2, at.height / 2)
            }
            val colors = mapOf(
                "title" to bar.children.filterIsInstance<TextView>().single { it.text.toString() == bar.title.toString() }.currentTextColor,
                "arrow" to arrow,
                "rotate" to crop.findViewById<Button>(R.id.crop_rotate).currentTextColor
            )
            val dim = colors.mapValues { ColorUtils.calculateContrast(it.value, black) }.filterValues { it < 4.5 }
            assertTrue("$mode: $dim", dim.isEmpty())
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aWindowResizedPastASmallestWidthKeepsTheRotatedPage() {
        val page = tmp.newFile("page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val intent = Intent(ApplicationProvider.getApplicationContext<Application>(), CropActivity::class.java)
            .putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val controller = Robolectric.buildActivity(CropActivity::class.java, intent).setup()
        val crop = controller.get()
        val progress = crop.findViewById<View>(R.id.crop_progress)
        idleUntil("the page loaded") { progress.visibility != View.VISIBLE }
        crop.findViewById<View>(R.id.crop_rotate).performClick()
        val view = crop.findViewById<CropView>(R.id.crop_view)
        idleUntil("the page rotated") { view.bitmapCropRect().let { it.width() > it.height() } }
        val before = view.bitmapCropRect()
        RuntimeEnvironment.setQualifiers("+sw700dp-w700dp-h800dp")
        controller.configurationChange()
        assertSame(crop, controller.get())
        val after = view.bitmapCropRect()
        assertTrue("$before, then $after", after.width() > after.height())
        assertEquals(before.width().toFloat(), after.width().toFloat(), 1f)
    }

    @Test
    fun aVeryLargePageIsSampledDownAsItDecodes() {
        // Columns white and black by turns: gray once filtered, one of the two where every second is skipped.
        val w = 8000
        val h = 6400
        assertTrue(w.toLong() * h > Target.DEFAULT_CAP_PIXELS)
        val page = tmp.newFile("page.png").apply { writeBytes(Png.encode(Pixels(w, h, 1, 8, ByteArray(w * h) { if (it % 2 == 0) -1 else 0 }))) }
        val intent = Intent(ApplicationProvider.getApplicationContext<Application>(), CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val crop = Robolectric.buildActivity(CropActivity::class.java, intent).setup().get()
        val view = crop.findViewById<CropView>(R.id.crop_view)
        idleUntil("the page shown") { view.previewSize != null && !view.bitmapCropRect().isEmpty }
        val shown = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        val middle = shown.getPixel(view.width / 2, view.height / 2) and 0xFF
        assertTrue("$middle", middle < 16 || middle > 239)
    }
}
