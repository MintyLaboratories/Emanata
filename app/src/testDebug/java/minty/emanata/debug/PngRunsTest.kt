package minty.emanata.debug

import android.app.Application
import android.graphics.ColorSpace
import minty.emanata.reader.PngPages
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PngRunsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun aPageTellsItsSizeAndKind() {
        val page = PngRuns.page(TestImages.png(40, 30, bitDepth = 16))!!
        assertEquals(listOf(40, 30, "RGBA 16"), listOf(page.width, page.height, page.kind))
        val interlaced = TestImages.png(8, 9).also { it[28] = 1 }
        assertEquals("RGBA 8 interlaced", PngRuns.page(interlaced)!!.kind)
        assertFalse(page.profiled)
        assertTrue(PngRuns.page(TestImages.png(8, 9, extra = listOf(TestImages.iccp(ByteArray(9)))))!!.profiled)
        assertNull(PngRuns.page(TestImages.bmp(4, 4, 0)))
        assertNull(PngRuns.page(TestImages.png(4, 4).copyOf(20)))
    }

    @Test
    fun theCandidateGetsTheAppsKindsUnlessAllAreAskedFor() {
        assertEquals(PngPages.Use.FASTER, PngRuns.kinds(null))
        assertEquals(PngPages.Use.FASTER, PngRuns.kinds("app"))
        assertEquals(PngPages.Use.ALL, PngRuns.kinds("all"))
        assertNull(PngRuns.kinds("gray"))
    }

    private val files = mapOf("b.png" to TestImages.png(2, 1), "a.PNG" to TestImages.png(1, 1), "c.jpg" to ByteArray(9), "d.png" to TestImages.png(3, 1), "e.png" to ByteArray(40))

    @Test
    fun pagesOfAFolderOrAnArchiveComeByName() {
        val folder = temp.newFolder()
        files.forEach { (name, bytes) -> File(folder, name).writeBytes(bytes) }
        val book = File(temp.root, "book.cbz")
        ZipOutputStream(book.outputStream()).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry("pages/$name"))
                zip.write(bytes)
            }
        }
        fun widths(source: File, most: Int) = PngRuns.pages(source, most) { count, read -> List(count) { read(it)?.width } }
        for (source in listOf(folder, book)) {
            // One that is no PNG inside keeps its place.
            assertEquals(listOf(1, 2, 3, null), widths(source, 9))
            assertEquals(listOf(1, 2), widths(source, 2))
        }
        assertEquals(emptyList<Int?>(), widths(File(temp.root, "none"), 9))
    }

    @Test
    fun aPageIsGrayWhenEachPixelIs() {
        fun gray(vararg channels: Int) = PngRuns.gray(ByteBuffer.wrap(ByteArray(channels.size) { channels[it].toByte() }))
        assertTrue(gray(0, 0, 0, 255, 200, 200, 200, 9))
        assertTrue(gray(200, 201, 200, 255))
        assertFalse(gray(0, 0, 0, 255, 200, 202, 201, 255))
        assertFalse(gray(255, 255, 253, 255))
    }

    @Test
    fun colorSpacesARoundingApartAreAlike() {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB) as ColorSpace.Rgb
        val rounded = ColorSpace.Rgb("copy", srgb.transform.also { it[0] += 1e-7f }, srgb.transferParameters!!)
        assertFalse(srgb == rounded)
        assertTrue(PngRuns.alike(srgb, rounded))
        assertTrue(PngRuns.alike(null, null))
        assertFalse(PngRuns.alike(srgb, null))
        assertFalse(PngRuns.alike(srgb, ColorSpace.get(ColorSpace.Named.DISPLAY_P3)))
        assertFalse(PngRuns.alike(srgb, ColorSpace.get(ColorSpace.Named.LINEAR_SRGB)))
    }

    @Test
    fun theMedianOfAnEvenNumberIsTheMean() {
        assertEquals(0.0, PngRuns.median(emptyList()), 0.0)
        assertEquals(2.0, PngRuns.median(listOf(9.0, 1.0, 2.0)), 0.0)
        assertEquals(1.5, PngRuns.median(listOf(2.0, 1.0)), 0.0)
    }
}
