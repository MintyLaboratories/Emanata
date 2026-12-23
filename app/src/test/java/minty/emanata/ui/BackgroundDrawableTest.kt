package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import minty.emanata.testing.idleUntil
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.ThemeBackground
import minty.emanata.util.AppDispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** Which image a background shows while images are made, given up and fail to be made. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundDrawableTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val images = BackgroundImages(context)
    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.main)
    private val drawable = BackgroundDrawable(Color.WHITE, false, BackgroundRenderer(images, 1.0), scope).apply { setBounds(0, 0, 40, 30) }

    @Before
    fun setUp() {
        File(context.filesDir, BackgroundImages.DIR).deleteRecursively()
    }

    @After
    fun tearDown() = scope.cancel()

    private fun picture(color: Int): ThemeBackground {
        val b = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return ThemeBackground(BackgroundImage.File(images.keep(png)!!), 100)
    }

    private fun settle() {
        idleUntil("the image") { drawable.job?.isCompleted != false }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** "red", "blue" or "white", as the middle shows; a kept copy is not exactly the color it was made of. */
    private fun shown(): String {
        val out = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).also { drawable.draw(Canvas(it)) }
        val c = out.getPixel(20, 15)
        return if (Color.green(c) > 200) "white" else if (Color.red(c) > Color.blue(c)) "red" else "blue"
    }

    @Test
    fun anImageNoLongerWantedDoesNotReplaceTheOneShown() {
        val red = picture(Color.RED)
        drawable.background = red
        settle()
        assertEquals("red", shown())
        drawable.background = picture(Color.BLUE)
        drawable.background = red
        settle()
        assertEquals("red", shown())
        drawable.background = picture(Color.BLUE)
        settle()
        assertEquals("blue", shown())
    }

    @Test
    fun anImageThatCouldNotBeMadeIsTriedAgainWhenSetAgain() {
        val red = picture(Color.RED)
        val file = images.file((red.image as BackgroundImage.File).name)!!
        val bytes = file.readBytes()
        file.delete()
        drawable.background = red
        settle()
        assertEquals("white", shown())
        file.writeBytes(bytes)
        drawable.background = red
        settle()
        assertEquals("red", shown())
    }

    @Test
    fun colorsOfAnAreaAreThoseThatShowThere() {
        val area = Rect(0, 25, 40, 30)
        var told = 0
        drawable.onShown = { told++ }
        // Black but for its lower edge.
        val b = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        Canvas(b).apply { clipRect(area) }.drawColor(Color.BLUE)
        val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val picture = ThemeBackground(BackgroundImage.File(images.keep(png)!!), 100)
        drawable.background = picture
        assertEquals("not there yet", listOf(Color.WHITE), drawable.colorsIn(area))
        settle()
        assertEquals(1, told)
        assertTrue(drawable.colorsIn(Rect(0, 26, 40, 30)).all { Color.blue(it) > 200 && Color.red(it) < 60 })
        assertTrue(drawable.colorsIn(Rect(0, 0, 5, 20)).all { Color.blue(it) < 60 })
        // As strong as it is drawn.
        drawable.background = picture.copy(opacity = 50)
        val out = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).also { drawable.draw(Canvas(it)) }
        assertEquals(Color.red(out.getPixel(2, 2)).toDouble(), Color.red(drawable.colorsIn(Rect(0, 0, 5, 5)).first()).toDouble(), 2.0)
        drawable.setBounds(0, 0, 60, 30)
        assertEquals("made for other bounds", listOf(Color.WHITE), drawable.colorsIn(area))
    }

    @Test
    fun anOpacityChangeGoesOnWithTheImageBeingMade() {
        val red = picture(Color.RED)
        drawable.background = red
        val job = drawable.job
        drawable.background = red.copy(opacity = 90)
        assertSame(job, drawable.job)
        settle()
        assertEquals("red", shown())
    }
}
