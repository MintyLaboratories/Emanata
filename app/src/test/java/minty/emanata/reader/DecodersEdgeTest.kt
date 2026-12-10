package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Page edges for seams: a thin strip decoded where the format allows, a whole decode
 * otherwise. Robolectric's native graphics decode regions as a device does; a PNG with an
 * eXIf chunk is refused a region decode, so it takes the whole decode.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DecodersEdgeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val width = 600

    private fun encode(pixels: IntArray, w: Int, format: Bitmap.CompressFormat, quality: Int = 100): ByteArray {
        val bitmap = Bitmap.createBitmap(pixels, w, pixels.size / w, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(format, quality, it) }.toByteArray()
    }

    /** Slices of one generated strip, as PNG and JPEG pages, and their edges from the pixels themselves. */
    private val slices = SyntheticStrips.cut(SyntheticStrips.strip(width, 3000, seed = 21), width, listOf(1300, 1700))

    private fun exact(slice: IntArray, bottom: Boolean) = Seams.profile(slice, width, slice.size / width, bottom)!!

    @Test
    fun aStripEdgeMatchesThePixelsThere() {
        for (format in listOf("PNG", "PNG decoded whole", "JPEG")) {
            for ((i, slice) in slices.withIndex()) {
                val bytes = when (format) {
                    "JPEG" -> encode(slice, width, Bitmap.CompressFormat.JPEG, quality = 95)
                    "PNG" -> encode(slice, width, Bitmap.CompressFormat.PNG)
                    else -> TestImages.withEmptyExif(encode(slice, width, Bitmap.CompressFormat.PNG))
                }
                for (bottom in listOf(true, false)) {
                    val edge = Decoders.edge(bytes, bottom)
                    assertNotNull("$format $i $bottom", edge)
                    val m = Seams.compare(edge!!, exact(slice, bottom))
                    assertTrue("$format $i $bottom: $m", m.distance < 4 && m.correlation > 0.95)
                }
            }
        }
    }

    @Test
    fun encodedSlicesRunOnAcrossTheirSeam() {
        val (upper, lower) = slices.map { encode(it, width, Bitmap.CompressFormat.JPEG, quality = 85) }
        assertEquals(true, Seams.runsOn(Decoders.edge(upper, bottom = true)!!, Decoders.edge(lower, bottom = false)!!))
        // Not the other way round: the top of the first slice is far from the bottom of the second.
        assertEquals(false, Seams.runsOn(Decoders.edge(lower, bottom = true)!!, Decoders.edge(upper, bottom = false)!!))
    }

    @Test
    fun otherFormatsDecodeWhole() {
        // BMP has no region decoder; a flat page has a flat edge.
        val bytes = TestImages.bmp(width, 1000, 0x336699)
        assertEquals(ImageKind.BMP, ImageKind.sniff(bytes))
        val edge = Decoders.edge(bytes, bottom = true)
        assertNotNull(edge)
        assertFalse(Seams.informative(edge!!))
    }

    @Test
    fun anArchivePageGivesItsEdge() {
        val pages = slices.mapIndexed { i, s -> Fixtures.entry("p%02d.png".format(i), encode(s, width, Bitmap.CompressFormat.PNG)) }
        val book = Fixtures.zip(File(tmp.root, "strip.cbz"), *pages.toTypedArray())
        PageSources.open(book, "UTF-8", tmp.newFolder("cache")).use { src ->
            assertEquals(true, Seams.runsOn(src.edge(0, bottom = true)!!, src.edge(1, bottom = false)!!))
            assertNull(src.edge(5, bottom = true))
        }
    }

    /** The halves of one generated picture [w] x [h], as pages [w] / 2 wide. */
    private fun spread(w: Int, h: Int) = SyntheticArt.art(w, h, seed = 4).let { art ->
        SyntheticArt.columns(art, w, 0, w / 2) to SyntheticArt.columns(art, w, w / 2, w)
    }

    /**
     * Pages 1800 px tall, their side strips decoded alone, sampled by 8. Strips of the
     * 900 px tall pages, sampled by 4, are too coarse for this art to tell a seam.
     */
    private val pageWidth = 1200
    private val pages by lazy { spread(pageWidth, 1800) }

    @Test
    fun theSidesOfASpreadInTwoFilesMatch() {
        for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.JPEG)) {
            val (left, right) = pages.toList().map { Decoders.sides(encode(it, pageWidth / 2, format, quality = 85))!! }
            assertTrue("$format", SpreadSeams.verdict(left, right, rtl = false).match)
            assertFalse("$format", SpreadSeams.verdict(right, left, rtl = false).match)
            assertTrue("$format", SpreadSeams.verdict(right, left, rtl = true).match)
        }
    }

    @Test
    fun stripsHereComeFromARegionDecoder() {
        val png = encode(slices[0], width, Bitmap.CompressFormat.PNG)
        assertNotNull(BitmapRegionDecoder.newInstance(png, 0, png.size))
    }

    @Test
    fun theSidesOfASmallSpreadDecodedWholeMatch() {
        val (left, right) = spread(width, 900).toList().map {
            Decoders.sides(TestImages.withEmptyExif(encode(it, width / 2, Bitmap.CompressFormat.PNG)))!!
        }
        assertTrue(SpreadSeams.verdict(left, right, rtl = false).match)
        assertFalse(SpreadSeams.verdict(right, left, rtl = false).match)
        assertTrue(SpreadSeams.verdict(right, left, rtl = true).match)
    }

    @Test
    fun anArchivePageGivesItsSides() {
        val entries = pages.toList().mapIndexed { i, s -> Fixtures.entry("p%02d.jpg".format(i), encode(s, pageWidth / 2, Bitmap.CompressFormat.JPEG, 90)) }
        val book = Fixtures.zip(File(tmp.root, "spread.cbz"), *entries.toTypedArray())
        PageSources.open(book, "UTF-8", tmp.newFolder("cache")).use { src ->
            assertTrue(SpreadSeams.verdict(src.sides(0)!!, src.sides(1)!!, rtl = false).match)
            assertNull(src.sides(5))
        }
    }

    @Test
    fun brokenBytesHaveNoSides() {
        assertNull(Decoders.sides(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun brokenBytesHaveNoEdge() {
        assertNull(Decoders.edge(byteArrayOf(1, 2, 3), bottom = true))
    }

    @Test
    fun stripsAreSampledTowardTheProfileLength() {
        assertEquals(1, Decoders.edgeSample(100))
        assertEquals(1, Decoders.edgeSample(Seams.LENGTH * 2 - 1))
        assertEquals(2, Decoders.edgeSample(Seams.LENGTH * 2))
        assertEquals(4, Decoders.edgeSample(800))
    }
}
