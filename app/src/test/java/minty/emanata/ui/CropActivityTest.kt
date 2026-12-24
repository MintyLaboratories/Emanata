package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ScreenBrightness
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
}
