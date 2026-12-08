package minty.emanata.ui

import android.app.Application
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Search site icons decoded with their size read first: sampled down when large, refused when huge or not images. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SiteIconViewsTest {

    @Test
    fun samplesBringAnIconTo256PixelsAndHugeOnesAreRefused() {
        assertEquals(1, SiteIconViews.sampleFor(16, 16))
        assertEquals(1, SiteIconViews.sampleFor(256, 100))
        assertEquals(2, SiteIconViews.sampleFor(257, 1))
        assertEquals(2, SiteIconViews.sampleFor(1, 512))
        assertEquals(16, SiteIconViews.sampleFor(4096, 4096))
        assertNull(SiteIconViews.sampleFor(4097, 1))
        assertNull(SiteIconViews.sampleFor(1, 4097))
        assertNull(SiteIconViews.sampleFor(0, 16))
        assertNull(SiteIconViews.sampleFor(-1, -1))
    }

    @Test
    fun decodingReadsTheSizeFirst() {
        val small = SiteIconViews.decode(TestImages.png(16, 12))!!
        assertEquals(16 to 12, small.width to small.height)
        val large = SiteIconViews.decode(TestImages.png(1024, 512))!!
        assertEquals(256 to 128, large.width to large.height)
        // Wider than any icon: not decoded.
        assertNull(SiteIconViews.decode(TestImages.png(30_000, 1)))
        assertNull(SiteIconViews.decode("<html>no icon</html>".toByteArray()))
    }
}
