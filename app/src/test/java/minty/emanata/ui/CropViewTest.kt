package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CropViewTest {

    private fun view(w: Int, h: Int, bitmapW: Int, bitmapH: Int): CropView =
        CropView(ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)).apply {
            setBitmap(Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888))
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
        }

    @Test
    fun pageIsShownAtItsOnScreenSize() {
        assertArrayEquals(intArrayOf(1000, 1333), view(1000, 1600, 2400, 3200).previewSize)
        // A bitmap that already fits is shown as it is.
        assertArrayEquals(intArrayOf(800, 600), view(800, 1600, 800, 600).previewSize)
    }

    @Test
    fun cropMapsBackToSourcePixels() {
        // The initial crop is inset by a tenth of the shown page on every side.
        val crop = view(1000, 1600, 2400, 3200).bitmapCropRect()
        assertEquals(240f, crop.left.toFloat(), 2f)
        assertEquals(320f, crop.top.toFloat(), 2f)
        assertEquals(2160f, crop.right.toFloat(), 2f)
        assertEquals(2880f, crop.bottom.toFloat(), 2f)
    }

    @Test
    fun aNewSizeKeepsTheCropOnTheSamePartOfTheImage() {
        val view = view(1000, 1500, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        fun touch(action: Int, x: Float, y: Float) = view.onTouchEvent(MotionEvent.obtain(0, 0, action, x, y, 0))
        touch(MotionEvent.ACTION_DOWN, 100f, 150f)
        touch(MotionEvent.ACTION_MOVE, 400f, 700f)
        touch(MotionEvent.ACTION_UP, 400f, 700f)
        assertEquals(Rect(400, 700, 900, 1350), view.bitmapCropRect())
        view.measure(View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1500, 1000)
        val crop = view.bitmapCropRect()
        for ((was, now) in listOf(400 to crop.left, 700 to crop.top, 900 to crop.right, 1350 to crop.bottom)) assertEquals(was.toFloat(), now.toFloat(), 2f)
    }
}
