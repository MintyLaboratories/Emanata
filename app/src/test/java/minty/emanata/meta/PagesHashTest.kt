package minty.emanata.meta

import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.Fixtures
import minty.emanata.reader.ZipReader
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PagesHashTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var index = 0
    private fun entry(path: String, size: Long = 10, crc: Long = 7) = ArchiveEntry(path, size, index++, crc)

    private fun hash(vararg entries: ArchiveEntry) = PagesHash.of(entries.toList(), Xxh3Port)

    @Test
    fun hashesEachPageAsNameSizeAndCrcInNaturalOrder() {
        // Stored out of order, with a file that is no page; "p10" sorts after "p9".
        val entries = listOf(entry("p10.jpg", 300, 4_000_000_000), entry("ComicInfo.xml", 50, 1), entry("p9.png", 20, 5))
        val bytes = "p9.png\u000020\u00005\u0000p10.jpg\u0000300\u00004000000000\u0000".toByteArray(Charsets.UTF_8)
        assertEquals(Xxh3Port.hash(bytes, bytes.size), PagesHash.of(entries, Xxh3Port))
    }

    @Test
    fun namesAreHashedAsUtf8() {
        val bytes = "ページ.jpg\u000010\u00007\u0000".toByteArray(Charsets.UTF_8)
        assertEquals(Xxh3Port.hash(bytes, bytes.size), hash(entry("ページ.jpg")))
    }

    @Test
    fun onlyPagesCountSoOtherToolsMayEditTheRest() {
        val pages = arrayOf(entry("001.jpg"), entry("002.jxl"))
        val base = hash(*pages)
        assertEquals(base, hash(*pages, entry("ComicInfo.xml", 999, 123), entry("notes.txt", 5, 9)))
        assertEquals(base, hash(*pages, entry("__MACOSX/._001.jpg"), entry(".hidden.jpg"), entry("Thumbs.db"), entry("empty.png", 0)))
        assertEquals(base, hash(*pages, entry("folder/.git/x.png"), entry("DESKTOP.INI")))
    }

    @Test
    fun anyChangeToAPageChangesIt() {
        val base = hash(entry("001.jpg"), entry("002.jpg"))
        assertNotEquals(base, hash(entry("001.jpg"), entry("002.jpg", size = 11)))
        assertNotEquals(base, hash(entry("001.jpg"), entry("002.jpg", crc = 8)))
        assertNotEquals(base, hash(entry("001.jpg"), entry("003.jpg")))
        assertNotEquals(base, hash(entry("001.jpg")))
        assertNotEquals(base, hash(entry("001.jpg"), entry("002.jpg"), entry("003.jpg")))
    }

    @Test
    fun versionOnesPagesAreFixedImagesAndInnerArchives() {
        for (ext in listOf("jpg", "JPEG", "png", "gif", "bmp", "webp", "avif", "heic", "heif", "jxl", "tif", "tiff", "zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "cbt")) {
            assertTrue(ext, PagesHash.isPage("a/b.$ext", 1))
        }
        for (path in listOf("a.pdf", "a.xml", "a.txt", "noext", "a.jpg.bak", ".a.jpg", "x/.y/a.jpg", "__macosx/a.jpg", "a/thumbs.db", "a/")) {
            assertFalse(path, PagesHash.isPage(path, 1))
        }
        assertFalse(PagesHash.isPage("a.jpg", 0))
        // An ellipsis is not a dot-file.
        assertTrue(PagesHash.isPage("...Extras/a.jpg", 1))
    }

    @Test
    fun noHashWithoutEveryPagesCrcOrSize() {
        assertNull(hash(entry("001.jpg"), entry("002.jpg", crc = -1)))
        assertNull(hash(entry("001.jpg"), entry("002.jpg", size = -1)))
        // A file that is no page may lack them.
        assertEquals(hash(entry("001.jpg")), hash(entry("001.jpg"), entry("ComicInfo.xml", -1, -1)))
    }

    @Test
    fun aZipsOwnEntriesGiveIt() {
        val pages = arrayOf(Fixtures.entry("001.jpg", ByteArray(100) { it.toByte() }), Fixtures.entry("002.jpg", ByteArray(50) { 3 }))
        val a = Fixtures.zip(File(tmp.root, "a.cbz"), *pages)
        val b = Fixtures.zip(File(tmp.root, "b.cbz"), *pages, Fixtures.entry("ComicInfo.xml", "<ComicInfo/>".toByteArray()))
        val ha = ZipReader(a, "UTF-8").use { PagesHash.of(it.entries, Xxh3Port) }
        val hb = ZipReader(b, "UTF-8").use { PagesHash.of(it.entries, Xxh3Port) }
        assertEquals(ha, hb)
        assertEquals(hash(entry("001.jpg", 100, crcOf(pages[0].second)), entry("002.jpg", 50, crcOf(pages[1].second))), ha)
    }

    @Test
    fun hexRoundTrips() {
        for (v in listOf(0L, 1L, -1L, Long.MIN_VALUE, 0x0123456789abcdefL)) assertEquals(v, PagesHash.parse(PagesHash.hex(v)))
        assertEquals("0000000000000001", PagesHash.hex(1))
        assertEquals(-1L, PagesHash.parse("FFFFFFFFFFFFFFFF"))
        for (bad in listOf(null, "", "123", "0x00000000000001", "g000000000000000", "00000000000000001")) assertNull(bad, PagesHash.parse(bad))
    }

    private fun crcOf(bytes: ByteArray) = java.util.zip.CRC32().apply { update(bytes) }.value
}
