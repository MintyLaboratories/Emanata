package minty.emanata.compact

import android.app.Application
import minty.emanata.testing.FakeJxl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.random.Random

/** Compact on pages the platform's decoder takes for whole ones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidImagesCutTest {
    private val random = Random(4)
    private val png = Png.encode(Pixels(200, 300, 3, 8, random.nextBytes(200 * 300 * 3)))

    @Test
    fun aPngCutShortIsKept() {
        val cut = png.copyOf(png.size * 4 / 10)
        // The decoder gives a page of the full size.
        assertEquals(300, AndroidImages.decode(cut)!!.height)
        val jxl = FakeJxl()
        assertNull(PageWork(jxl, AndroidImages).compact(cut))
        assertEquals(0, jxl.encodes)
        PageWork(jxl, AndroidImages).compact(png)
        assertEquals("a whole one is encoded", 1, jxl.encodes)
        assertNotNull(AndroidImages.decode(png))
    }
}
