package minty.emanata.debug

import android.app.Application
import android.graphics.ColorSpace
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
        assertNull(PngRuns.page(TestImages.bmp(4, 4, 0)))
        assertNull(PngRuns.page(TestImages.png(4, 4).copyOf(20)))
    }

    private val files = mapOf("b.png" to TestImages.png(2, 1), "a.PNG" to TestImages.png(1, 1), "c.jpg" to ByteArray(9), "d.png" to TestImages.png(3, 1))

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
        for (source in listOf(folder, book)) {
            assertEquals(listOf(1, 2, 3), PngRuns.pages(source, 9, 1 shl 20).map { it.width })
            assertEquals(listOf(1, 2), PngRuns.pages(source, 2, 1 shl 20).map { it.width })
            // The first is taken whatever its size.
            assertEquals(listOf(1), PngRuns.pages(source, 9, 10).map { it.width })
        }
        assertEquals(emptyList<PngRuns.Page>(), PngRuns.pages(File(temp.root, "none"), 9, 9))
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
