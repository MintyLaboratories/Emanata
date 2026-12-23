package minty.emanata.compact

import android.graphics.Bitmap
import minty.emanata.testing.FakeJxl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Pages kept as lossy JPEG XL: how they are encoded, and only once they decode back at their size. */
@RunWith(RobolectricTestRunner::class)
class LossyJxlTest {
    private val jxl = FakeJxl()
    private val lossy = LossyJxl(jxl)

    private fun page(config: Bitmap.Config = Bitmap.Config.ARGB_8888): Bitmap = Bitmap.createBitmap(40, 30, config).apply {
        setPixels(IntArray(40 * 30) { 0xFF shl 24 or (it * 97 and 0xFFFFFF) }, 0, 40, 0, 0, 40, 30)
    }

    @Test
    fun aPageIsEncodedInColorOrGrayWithTheDefaults() {
        val page = page()
        val color = jxl.info(lossy.encode(page, gray = false)!!)!!
        assertEquals(listOf(40, 30, 3, 0), listOf(color.width, color.height, color.colorChannels, color.alphaBits))
        assertFalse(color.originalProfile)
        assertEquals(1, jxl.info(lossy.encode(page, gray = true)!!)!!.colorChannels)
        assertEquals(listOf(90, 90), jxl.qualities)
        assertEquals(listOf(7, 7), jxl.efforts)
        assertEquals(listOf(LossyJxl.TIER, LossyJxl.TIER), jxl.tiers)
    }

    @Test
    fun qualityAndEffortReachTheEncoder() {
        assertNotNull(lossy.encode(page(), gray = false, quality = 75, effort = 5))
        assertEquals(listOf(75), jxl.qualities)
        assertEquals(listOf(5), jxl.efforts)
    }

    @Test
    fun aFileThatDecodesAtAnotherSizeOrNotAtAllIsNotKept() {
        jxl.shortLossy = true
        assertNull(lossy.encode(page(), gray = false))
        assertEquals(1, jxl.encodes)
        jxl.shortLossy = false
        jxl.failsLossy = true
        assertNull(lossy.encode(page(), gray = false))
    }

    @Test
    fun whatCannotBeEncodedIsNotTried() {
        val page = page()
        for (quality in listOf(-1, 0, 100)) assertNull(lossy.encode(page, gray = false, quality = quality))
        for (effort in listOf(0, 10)) assertNull(lossy.encode(page, gray = false, effort = effort))
        assertNull(lossy.encode(page(Bitmap.Config.RGB_565), gray = false))
        assertNull(lossy.encode(page().apply { recycle() }, gray = false))
        jxl.available_ = false
        assertNull(lossy.encode(page, gray = false))
        assertEquals(0, jxl.encodes)
    }
}
