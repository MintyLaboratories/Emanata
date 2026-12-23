package minty.emanata.compact

import minty.emanata.data.BookCaches
import minty.emanata.data.BookId
import minty.emanata.data.ReadingDirection
import org.junit.Assert.assertArrayEquals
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

/** Books' data on its way to their rebuilt files, kept across a stop of the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandoversTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun entriesComeBackWithTheirIdenticalPages() {
        val dir = File(tmp.root, "handovers")
        val same = BookCaches.SamePages(intArrayOf(0, 2), listOf("a/1.jpg", "a/2.jpg", "a/3.jpg"), listOf("1.jpg", "3.jpg"))
        val kept = Handovers(dir).add(Handovers.Entry(BookId(1), BookId(2), "/b/Book.cbr", "/b/Book.cbz", true, intArrayOf(0, -1, 1), 2, same, embedded = Handovers.Embedded(ReadingDirection.RTL)))
        Handovers(dir).add(Handovers.Entry(BookId(3), BookId(4), "/b/Other.cbz", "/b/Other.cbz", false, intArrayOf(0), 1, noAi = true))
        Handovers(dir).add(Handovers.Entry(BookId(5), BookId(6), "/b/None.cbz", "/b/None.cbz", false, intArrayOf(0), 1, embedded = Handovers.Embedded(null as ReadingDirection?), noAi = true))
        val read = Handovers(dir).entries()
        assertEquals(listOf(false, true, true), read.map { it.noAi })
        assertEquals(3, read.size)
        val first = read[0]
        assertEquals(BookId(1), first.old)
        assertEquals(BookId(2), first.new)
        assertEquals("/b/Book.cbz", first.target)
        assertTrue(first.removed)
        assertArrayEquals(intArrayOf(0, -1, 1), first.moves)
        assertEquals(2, first.pageCount)
        assertArrayEquals(intArrayOf(0, 2), first.same!!.pages)
        assertEquals(same.oldNames, first.same!!.oldNames)
        assertEquals(same.newNames, first.same!!.newNames)
        assertNull(read[1].same)
        assertEquals(ReadingDirection.RTL, first.embedded!!.direction)
        assertNull(read[1].embedded)
        assertNull(read[2].embedded!!.direction)
        Handovers(dir).remove(kept)
        assertEquals(listOf(BookId(3), BookId(5)), Handovers(dir).entries().map { it.old })
    }

    @Test
    fun anEntryIsBusyUntilItsWorkEnds() {
        val kept = Handovers(File(tmp.root, "handovers"))
        assertFalse(kept.any())
        val entry = kept.add(Handovers.Entry(BookId(1), BookId(2), "/b/Book.cbr", "/b/Book.cbz", true, intArrayOf(0), 1))
        assertTrue(kept.any())
        assertTrue(kept.busy(kept.entries().single()))
        kept.release(entry)
        assertFalse(kept.busy(kept.entries().single()))
        kept.remove(entry)
        assertFalse(kept.any())
    }

    /** A share's folder listed while a conversion keeps its own entry, an older one still waiting. */
    @Test
    fun anEntryBeingWrittenIsLeftAloneByAListing() {
        val dir = File(tmp.root, "handovers")
        val kept = Handovers(dir)
        kept.release(kept.add(Handovers.Entry(BookId(1), BookId(2), "/b/A.cbz", "/b/A.cbz", false, intArrayOf(0), 1)))
        val stale = File(dir, "7.json.tmp").apply { writeText("{") }
        Handovers.beforeKept = { assertEquals(listOf(BookId(1)), Handovers(dir).entries().map { it.old }) }
        try {
            kept.add(Handovers.Entry(BookId(3), BookId(4), "/b/B.cbz", "/b/B.cbz", false, intArrayOf(0), 1))
        } finally {
            Handovers.beforeKept = {}
        }
        assertFalse(stale.exists())
        assertEquals(listOf(BookId(1), BookId(3)), kept.entries().map { it.old })
    }

    @Test
    fun anUnreadableEntryIsDropped() {
        val dir = File(tmp.root, "handovers").apply { mkdirs() }
        val bad = File(dir, "1.json").apply { writeText("""{"old":"0000000000000001","same":{"pages":[0]}}""") }
        assertTrue(Handovers(dir).entries().isEmpty())
        assertFalse(bad.exists())
    }
}
