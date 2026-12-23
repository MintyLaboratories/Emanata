package minty.emanata.reader

import minty.emanata.net.RemotePages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** A book whose server sends its pages one by one, read as an archive of them. */
class PagesReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val asked = CopyOnWriteArrayList<Int>()

    private fun jpeg(i: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte())

    private fun pages(count: Int, read: (Int) -> ByteArray = ::jpeg) = RemotePages.Each(count, "jpg") { i ->
        asked += i
        read(i)
    }

    @Test
    fun pagesAreAskedByTheirPlaceFromZero() {
        ArchiveSource(PagesReader(pages(120), tmp.root)).use { source ->
            assertEquals(120, source.pageCount)
            for (i in listOf(0, 9, 10, 99, 100, 119)) assertEquals(i.toByte(), source.pageBytes(i)[3])
        }
        assertEquals(listOf(0, 9, 10, 99, 100, 119), asked)
    }

    @Test
    fun anAnswerThatIsNoImageFailsAndIsNotKept() {
        val dir = File(tmp.root, "pages")
        val reader = PagesReader(pages(1) { "<html>Sign in</html>".toByteArray() }, dir)
        repeat(2) { assertThrows(IOException::class.java) { reader.read(reader.entries[0]) { } } }
        assertEquals(2, asked.size)
        assertTrue(dir.list().isNullOrEmpty())
    }

    @Test
    fun aPageWantedTwiceAtOnceIsAskedForOnce() {
        val gate = CountDownLatch(1)
        val reader = PagesReader(pages(1) { i ->
            gate.await()
            jpeg(i)
        }, tmp.root)
        val threads = List(3) { thread { reader.read(reader.entries[0]) { it.readBytes() } } }
        gate.countDown()
        threads.forEach { it.join() }
        assertEquals(listOf(0), asked)
    }

    @Test
    fun pagesOfAnotherVersionAreAskedForAnew() {
        File(tmp.root, "1").writeText("unpacked from the archive")
        fun read(version: String) = PagesReader(pages(3), tmp.root, version).let { r -> r.read(r.entries[1]) { it.readBytes() }; r.entries[1].path }
        val names = listOf("a1", "a1", "b2", "", "").map(::read)
        assertEquals(listOf("00002-a1.jpg", "00002-a1.jpg", "00002-b2.jpg", "00002.jpg", "00002.jpg"), names)
        assertEquals("once for each version", 3, asked.size)
        assertEquals("only what it keeps itself goes", 2, tmp.root.list()!!.size)
        assertTrue(File(tmp.root, "1").isFile)
    }

    @Test
    fun aPageCountOutOfReasonIsBounded() {
        assertEquals(PagesReader.MAX_PAGES, PagesReader(pages(Int.MAX_VALUE), tmp.root).entries.size)
        assertEquals(0, PagesReader(pages(-1), tmp.root).entries.size)
    }
}
