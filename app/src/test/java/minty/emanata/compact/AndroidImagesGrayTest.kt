package minty.emanata.compact

import android.app.Application
import android.graphics.Color
import minty.emanata.reader.Decoders
import minty.emanata.reader.Target
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.IccProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.random.Random

/** A gray page in a color profile of its own, compacted and made compatible again, as the reader shows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidImagesGrayTest {
    @Test
    fun aGrayPageLooksTheSameAfterCompactAndMakeCompatible() {
        // Steps of gray in a profile much darker than sRGB, over noise, which PNG's filters do not help.
        val random = Random(9)
        val samples = ByteArray(64 * 48) { if (it < 64) (it * 4).toByte() else random.nextInt().toByte() }
        val page = Png.encode(Pixels(64, 48, 1, 8, samples), IccProfiles.gray(3 * 256))
        val work = PageWork(FakeJxl(), AndroidImages)
        val compacted = work.compact(page)!!
        val back = work.compatible(compacted.bytes)!!
        fun shown(bytes: ByteArray) = Decoders.decode(bytes, Target.NATIVE).let { b -> (0 until 64 step 8).map { Color.red(b.getPixel(it, 0)) } }
        assertNotEquals("the profile counts", (0 until 64 step 8).map { it * 4 }, shown(page))
        assertEquals(shown(page), shown(back.bytes))
    }
}
