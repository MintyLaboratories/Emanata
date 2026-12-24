package minty.emanata.compact

import android.app.Application
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveReader
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.InputStream
import java.util.concurrent.CancellationException

/** The pages of a book to upscale as their headers tell them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpscalePageTest {
    /** An archive of [files], in the order given; what was read of it, by path. */
    private class Archive(private val files: List<Pair<String, ByteArray>>) : ArchiveReader {
        override val entries = files.mapIndexed { i, (name, data) -> ArchiveEntry(name, data.size.toLong(), i) }
        val read = ArrayList<String>()

        override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T {
            read += entry.path
            return block(files[entry.index].second.inputStream())
        }

        override fun close() = Unit
    }

    private val frame = byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 1, 0)
    private val gif = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0, 0, 0)

    @Test
    fun pagesAreReadInTheArchivesOrderAndGivenInTheBooks() {
        val archive = Archive(
            listOf(
                "10.png" to FakeUpscaler.png(1, 30, 40), "2.png" to FakeUpscaler.png(2, 10, 20), "ComicInfo.xml" to "<a/>".toByteArray(),
                "3.gif" to gif + frame + frame + 0x3B, "4.png" to ByteArray(200) { 7 },
                "@eaDir/2.png/SYNOFILE_THUMB_M.png" to FakeUpscaler.png(3), "@eaDir/Part 2.cbz" to ByteArray(9)
            )
        )
        val pages = UpscalePage.readAll(archive, FakeJxl(), whole = false)!!
        assertEquals(listOf("2.png", "3.gif", "4.png", "10.png"), pages.map { it.path })
        assertEquals(listOf(10, 20), pages[0].let { listOf(it.width, it.height) })
        assertEquals(listOf(30, 40), pages[3].let { listOf(it.width, it.height) })
        assertEquals(listOf(false, true, false, false), pages.map { it.animated })
        assertEquals("unreadable: no size", 0, pages[2].width)
        assertEquals(200L, pages[2].bytes)
        assertTrue(pages.all { it.content == null })
        assertEquals("a solid archive unpacks each once, in its order", listOf("10.png", "2.png", "3.gif", "4.png"), archive.read.distinct())
    }

    @Test
    fun readWholeTheyTellTheirFinishedPages() {
        val png = FakeUpscaler.png(1)
        val page = UpscalePage.readAll(Archive(listOf("1.png" to png)), null, whole = true)!!.single()
        assertEquals(UpscaledPages.contentOf(png), page.content)
        assertEquals(12, page.width)
    }

    @Test
    fun aBookOfArchivesTellsNoneAndOneStoppedThrows() {
        assertNull(UpscalePage.readAll(Archive(listOf("1.png" to FakeUpscaler.png(1), "Part 2.cbz" to ByteArray(9))), null, whole = false))
        assertThrows(CancellationException::class.java) { UpscalePage.readAll(Archive(listOf("1.png" to FakeUpscaler.png(1))), null, whole = false) { false } }
    }
}
