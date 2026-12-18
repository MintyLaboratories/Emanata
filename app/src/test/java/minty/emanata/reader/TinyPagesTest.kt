package minty.emanata.reader

import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.compact.PageProbe
import minty.emanata.meta.PagesHash
import minty.emanata.reader.Fixtures.entry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A valid page of a few hundred bytes (a blank or full-black page, 1000 x 1500, as PNG and
 * as lossless WebP: 102 to 725 bytes) is a page wherever pages are listed: the reader, the
 * pages hash, rebuilds. No size floor: real blank pages this small exist in the wild.
 */
class TinyPagesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val names = listOf("black.png", "white.png", "black.webp", "white.webp")

    private fun fixture(name: String): ByteArray = javaClass.getResourceAsStream("/tiny/$name")!!.use { it.readBytes() }

    @Test
    fun theFixturesAreTinyValidPages() {
        for (name in names) {
            val bytes = fixture(name)
            assertTrue("$name: ${bytes.size} bytes", bytes.size in 64..800)
            assertArrayEquals(name, intArrayOf(1000, 1500), PageProbe.sizeOf(bytes))
        }
    }

    @Test
    fun theReaderListsEveryTinyPage() {
        // Even pages are tiny, odd ones ordinary.
        val entries = names.mapIndexed { i, name -> entry("p${i * 2 + 2}.${name.substringAfter('.')}", fixture(name)) } +
            (0..4).map { entry("p${it * 2 + 1}.png", TestImages.png(200, 300)) }
        val book = Fixtures.zip(File(tmp.root, "book.cbz"), *entries.toTypedArray())
        ArchiveSource(ArchiveReader.open(book, "UTF-8")!!).use { src ->
            assertEquals(9, src.pageCount)
            assertEquals((1..9).map { n -> entries.first { it.first.startsWith("p$n.") }.first }, src.pagePaths)
            for ((i, name) in names.withIndex()) assertArrayEquals(fixture(name), src.readPage(i * 2 + 1) { it.readBytes() })
        }
    }

    @Test
    fun everyPageListCountsThem() {
        for (name in names) {
            val size = fixture(name).size.toLong()
            assertFalse(name, ArchiveJunk.isJunk(name, size))
            assertFalse(name, FlatNames.isJunk(name))
            assertTrue(name, PagesHash.isPage(name, size))
            for (version in PagesHash.KNOWN) assertTrue(name, PagesHash.isPage(name, size, version))
        }
        val files = names.map { it to fixture(it).size.toLong() }
        assertEquals(names.size, Compactor.pagesOf(files).size)
    }
}
