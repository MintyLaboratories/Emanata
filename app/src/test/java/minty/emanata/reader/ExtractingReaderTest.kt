package minty.emanata.reader

import minty.emanata.net.RemoteException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** A solid archive read once, front to back, its entries kept as files. */
class ExtractingReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Entries named by index, each holding its name; [reads] logs what is unpacked, in order; those [damaged] fail, and all do while [down] is set. [reading] hears of each read of an entry's contents. */
    private class Solid(count: Int, val damaged: Set<Int> = emptySet()) : ArchiveReader {
        var down: IOException? = null
        val reads = ArrayList<Int>()
        var closed = 0
        var reading: (Int) -> Unit = {}
        override val entries = List(count) { ArchiveEntry("p$it.jpg", 4, it) }
        override val randomAccess = false

        override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T {
            reads += entry.index
            down?.let { throw it }
            if (entry.index in damaged) throw IOException("Damaged")
            return block(object : FilterInputStream(ByteArrayInputStream(entry.path.toByteArray())) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { reading(entry.index) }
            })
        }

        override fun close() {
            closed++
        }
    }

    private fun ArchiveReader.text(i: Int) = read(entries[i]) { String(it.readBytes()) }

    @Test
    fun anEntryUnpacksThoseBeforeItOnceAndAllAreKept() {
        val solid = Solid(6)
        val reader = ExtractingReader(solid, tmp.newFolder("pages"))
        assertEquals("p3.jpg", reader.text(3))
        assertEquals(listOf(0, 1, 2, 3), solid.reads)
        // Behind the pass, or the page itself again: from the kept files.
        assertEquals("p1.jpg", reader.text(1))
        assertEquals("p3.jpg", reader.text(3))
        // Further on, the pass goes on from where it stopped.
        assertEquals("p5.jpg", reader.text(5))
        assertEquals(listOf(0, 1, 2, 3, 4, 5), solid.reads)
        assertEquals(6, reader.unpacked)
    }

    @Test
    fun anEntryBehindThePassThatIsNoLongerKeptIsUnpackedAnew() {
        val solid = Solid(4)
        val dir = tmp.newFolder("pages")
        val reader = ExtractingReader(solid, dir)
        reader.text(3)
        assertTrue(File(dir, "1").delete())
        assertEquals("p1.jpg", reader.text(1))
        assertEquals(listOf(0, 1, 2, 3, 1), solid.reads)
        // Kept again.
        assertEquals("p1.jpg", reader.text(1))
        assertEquals(listOf(0, 1, 2, 3, 1), solid.reads)
        // Where its file cannot be written, straight from the archive.
        assertTrue(File(dir, "1").delete())
        assertTrue(File(dir, "1/taken").mkdirs())
        assertEquals("p1.jpg", reader.text(1))
    }

    @Test
    fun pagesKeptByAnEarlierReaderAreReadFromTheirFiles() {
        val dir = tmp.newFolder("pages")
        ExtractingReader(Solid(4), dir).text(2)
        val again = Solid(4)
        val reader = ExtractingReader(again, dir)
        assertEquals("p2.jpg", reader.text(2))
        assertEquals(emptyList<Int>(), again.reads)
        // Past them, the pass unpacks from the start without writing them again.
        assertEquals("p3.jpg", reader.text(3))
        assertEquals(listOf(0, 1, 2, 3), again.reads)
        assertEquals(1, reader.unpacked)
    }

    @Test
    fun aDamagedEntryOnTheWayIsPassedBy() {
        val solid = Solid(6, damaged = setOf(1))
        val reader = ExtractingReader(solid, tmp.newFolder("pages"))
        assertEquals("p3.jpg", reader.text(3))
        assertThrows(IOException::class.java) { reader.text(1) }
        assertEquals("p5.jpg", reader.text(5))
        assertEquals(listOf(0, 1, 2, 3, 1, 4, 5), solid.reads)
        // Asked for itself first, then passed by.
        ExtractingReader(Solid(4, damaged = setOf(1)), tmp.newFolder("again")).let {
            assertThrows(IOException::class.java) { it.text(1) }
            assertEquals("p3.jpg", it.text(3))
        }
    }

    @Test
    fun aPagePastSeveralDamagedOnesReadsAtOnce() {
        val solid = Solid(8, damaged = setOf(1, 2, 3))
        val reader = ExtractingReader(solid, tmp.newFolder("pages"))
        assertEquals("p5.jpg", reader.text(5))
        assertEquals(listOf(0, 1, 2, 5), solid.reads)
        // Gone by untried: kept once asked for.
        repeat(2) { assertEquals("p4.jpg", reader.text(4)) }
        assertEquals("p6.jpg", reader.text(6))
        assertEquals(listOf(0, 1, 2, 5, 4, 6), solid.reads)
    }

    @Test
    fun anArchiveThatFailsThroughoutStopsThePass() {
        val solid = Solid(6, damaged = (0..5).toSet())
        assertThrows(IOException::class.java) { ExtractingReader(solid, tmp.newFolder("pages")).text(5) }
        assertEquals(listOf(0, 1, 5), solid.reads)
    }

    @Test
    fun afterAnOutageThePassGoesOnFromWhereItStopped() {
        for (outage in listOf(IOException("Read failed"), RemoteException(RemoteException.Reason.UNREACHABLE))) {
            // Read ahead, page by page, then a jump, tried again.
            for (asked in listOf(listOf(1, 2, 3, 4), listOf(5, 5, 5))) {
                val solid = Solid(8)
                val dir = tmp.newFolder()
                val reader = ExtractingReader(solid, dir)
                reader.text(0)
                solid.down = outage
                for (i in asked) assertThrows(IOException::class.java) { reader.text(i) }
                solid.down = null
                solid.reads.clear()
                for (i in listOf(6, 2, 7)) assertEquals("p$i.jpg", reader.text(i))
                assertEquals("$outage $asked", (1..7).toList(), solid.reads)
                assertEquals((0..7).map { "$it" }, dir.list()!!.sorted())
            }
        }
    }

    @Test
    fun aShareOutOfReachIsAskedOnceARead() {
        val solid = Solid(6).apply { down = RemoteException(RemoteException.Reason.UNREACHABLE) }
        assertThrows(RemoteException::class.java) { ExtractingReader(solid, tmp.newFolder("pages")).text(5) }
        assertEquals(listOf(0), solid.reads)
    }

    @Test
    fun aFileThatCannotBeWrittenStopsThePassBeforeItsEntry() {
        val solid = Solid(4)
        val dir = tmp.newFolder("pages")
        val reader = ExtractingReader(solid, dir)
        val taken = File(dir, "1").apply { File(this, "x").mkdirs() }
        assertThrows(IOException::class.java) { reader.text(3) }
        assertEquals(listOf(0, 1), solid.reads)
        assertTrue(taken.deleteRecursively())
        assertEquals("p3.jpg", reader.text(3))
        assertEquals(listOf("0", "1", "2", "3"), dir.list()!!.sorted())
    }

    /** Two readers of one book, as the reader and a thumbnail, unpack the same entry in turns. */
    @Test
    fun readersUnpackingOneEntryAtOnceBothKeepIt() {
        val dir = tmp.newFolder("pages")
        val other = ExtractingReader(Solid(2), dir)
        val solid = Solid(2)
        // Thrown in the first one's read, a failure would count as an entry that cannot be read.
        var beside: Result<String>? = null
        solid.reading = { if (beside == null) beside = runCatching { other.text(1) } }
        assertEquals("p1.jpg", ExtractingReader(solid, dir).text(1))
        assertEquals("p1.jpg", beside!!.getOrThrow())
        assertEquals("p0.jpg", other.text(0))
        assertEquals(listOf("0", "1"), dir.list()!!.sorted())
    }

    @Test
    fun closingClosesTheArchiveAndTellsOnce() {
        val solid = Solid(2)
        var told = 0
        val reader = ExtractingReader(solid, tmp.newFolder("pages")) { told++ }
        reader.close()
        reader.close()
        assertEquals(1, solid.closed)
        assertEquals(1, told)
    }
}
