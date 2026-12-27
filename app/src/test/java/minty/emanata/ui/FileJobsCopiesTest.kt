package minty.emanata.ui

import android.app.Application
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.files.Transfer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Books on a share whose Book IDs were found at other times than it gives their files: what is kept for them stays with their copies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class FileJobsCopiesTest : ShareJobsCase() {

    private lateinit var otherShare: File
    private lateinit var other: FakeRemoteFs
    private var worlds = 0

    /** Two empty shares and an empty folder on the device. */
    private fun world() {
        fresh()
        BookIds.clear()
        otherShare = tmp.newFolder()
        File(otherShare, "Shelf").mkdirs()
        other = FakeRemoteFs(otherShare)
        Remotes.serve(listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2", "Share B"))) { if (it.id == "s2") other else fake }
        Remotes.clock = { clock }
        worlds++
    }

    private fun near(name: String) = File(tmp.root, "device$worlds/$name").apply { mkdirs() }.path

    private fun at(path: String) = when (Remotes.idOf(path)) {
        "s1" -> File(share, path.removePrefix("/net/s1/"))
        "s2" -> File(otherShare, path.removePrefix("/net/s2/"))
        else -> File(path)
    }

    private fun bookBytes(n: Int) = zipBytes((n..n + 2).map { "$it.jpg" to jpeg(it) })

    private fun paste(path: String, dir: String, move: Boolean = false, p: FileWork.Progress = Heard()): String {
        val item = FileClipboard.Item(path, at(path).isDirectory)
        val outcome = jobs.transfer(FileClipboard.Clip(listOf(item), move), dir, listOf(FileJobs.Plan(item, item.name)), p)
        assertEquals("$outcome", 1, (outcome as FileWork.Outcome.Done).count)
        return outcome.path!!
    }

    private fun delete(path: String) {
        val item = FileClipboard.Item(path, at(path).isDirectory)
        assertTrue(jobs.delete(listOf(item), jobs.look(listOf(path)), Heard()) is FileWork.Outcome.Done)
    }

    /** Moves two books to folder Series of the first share, which then tells other times of them: the ID of the first, which something is kept for, and the folder. */
    private fun movedSeries(): Pair<BookId, String> {
        val series = "$SHELF/Series"
        at(series).mkdirs()
        val ids = (1..2).map { n ->
            val book = File(near("Here"), "0$n.cbz").apply { writeBytes(bookBytes(n)) }
            assertTrue(book.setLastModified(BOOK_TIME))
            val id = if (n == 1) keep(book.path) else idOf(book.path)
            val moved = paste(book.path, series, move = true)
            assertTrue(at(moved).setLastModified(BOOK_TIME + 30_000))
            Remotes.forgetStat(moved)
            assertUnknown(moved, id)
            id
        }
        assertKeptFor(ids[0], "$series/01.cbz")
        return ids[0] to series
    }

    /** The book at [path] is known as [id] by an earlier time alone. */
    private fun assertUnknown(path: String, id: BookId) {
        assertNull(BookIds.known(Remotes.file(path)))
        assertEquals(id, BookIds.last(path))
    }

    private fun assertForgotten(id: BookId) {
        assertFalse(library.isFavorite(id))
        assertNull(library.historyFor(id))
        assertTrue(library.bookmarksFor(id).isEmpty())
    }

    /** A book on the device that something is kept for, and its ID. */
    private fun keptHere(): Pair<BookId, String> {
        val book = File(near("Here"), "01.cbz").apply { writeBytes(bookBytes(1)) }
        assertTrue(book.setLastModified(BOOK_TIME))
        return keep(book.path) to book.path
    }

    private fun lost() = RemoteException(RemoteException.Reason.UNREACHABLE, "lost")

    /** Has [block] run once the item copied is in place on the second share. */
    private fun oncePlaced(block: () -> Unit) {
        other.step = { what, done ->
            if (done && what.startsWith("rename")) {
                other.step = { _, _ -> }
                block()
            }
        }
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on) }
        Metered.forget()
    }

    private fun bothBack() {
        for (f in listOf(fake, other)) {
            f.step = { _, _ -> }
            f.offline = false
        }
        listOf("s1", "s2").forEach(Remotes::retry)
    }

    @Test
    fun aBookMovedToAShareKeepsItsDataWithItsCopy() {
        for (folder in listOf(false, true)) for (to in listOf("device", "/net/s1/Other", "/net/s2/Shelf")) for (cancel in listOf(false, true)) {
            world()
            val (id, series) = movedSeries()
            val dir = if (to == "device") near("Near") else to.also { at(it).mkdirs() }
            val item = if (folder) series else "$series/01.cbz"
            val target = Transfer.child(dir, Transfer.nameOf(item))
            // Canceled once all of it is in place.
            val heard = object : Heard() {
                override val alive get() = !cancel || !at(target).exists()
            }
            assertEquals(target, paste(item, dir, p = heard))
            delete(item)
            val copy = if (folder) Transfer.child(target, "01.cbz") else target
            assertKeptFor(id, copy)
            assertEquals(id, idOf(copy))
            delete(target)
            assertForgotten(id)
        }
    }

    /** Also on shares that send files only whole, which no Book ID is read from. */
    @Test
    fun aBookMovedToAShareIsKnownThereUnread() {
        for (whole in listOf(false, true)) for (sized in listOf(true, false)) for (between in listOf(false, true)) for (to in listOf("/net/s1/Other", "/net/s2/Other")) {
            world()
            for (f in listOf(fake, other)) {
                f.seekable = !whole
                f.tellsSizes = sized
            }
            at(to).mkdirs()
            val (id, here) = keptHere()
            val book = (if (between) paste(here, "/net/s2/Shelf", move = true) else here).let { paste(it, SHELF, move = true) }
            assertEquals(id, BookIds.known(book, at(book).length(), at(book).lastModified()))
            assertKeptFor(id, book)
            val copy = paste(book, to)
            assertEquals("whole: $whole, sized: $sized, between: $between, to $to", id, BookIds.last(copy))
            delete(book)
            assertKeptFor(id, copy)
        }
    }

    @Test
    fun aBookPutInThePlaceOfOneJustMovedIsNotTakenForIt() {
        world()
        val (_, here) = keptHere()
        val new = bookBytes(1).also { it[60] = 9 }
        oncePlaced {
            File(otherShare, "Shelf/01.cbz").apply { writeBytes(new) }.setLastModified(BOOK_TIME + 60_000)
        }
        val moved = paste(here, "/net/s2/Shelf", move = true)
        assertNull(BookIds.known(Remotes.file(moved)))
        assertEquals(BookIds.peek(at(moved)), idOf(moved))
    }

    /** Large folders are copied from slow shares. */
    @Test
    fun onlyBooksSomethingIsKeptForAreReadAgain() {
        world()
        val (_, series) = movedSeries()
        val opened = ArrayList<String>()
        fun hear() {
            for (f in listOf(fake, other)) f.step = { what, done -> if (!done && what.startsWith("open")) opened += what }
        }
        oncePlaced(::hear)
        paste(series, "/net/s2/Shelf")
        assertEquals(listOf("open Shelf/Series/01.cbz"), opened)
        bothBack()
        opened.clear()
        // Known by now.
        oncePlaced(::hear)
        paste("$series/01.cbz", "/net/s2/Shelf")
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun theDataStaysWhicheverShareCanNotBeReadAgain() {
        val cases = mapOf<String, () -> Unit>(
            "the copy's" to { other.offline = true },
            "the book's" to { fake.offline = true },
            "the book's for one call" to { fake.step = { what, _ -> if (what.startsWith("open")) throw lost().also { fake.step = { _, _ -> } } } },
            "the copy's sends files only whole" to { other.seekable = false },
            "the book's sends files only whole" to { fake.seekable = false },
            "both metered" to { metered(true) }
        )
        for ((case, goes) in cases) for (folder in listOf(false, true)) {
            world()
            val (id, series) = movedSeries()
            val item = if (folder) series else "$series/01.cbz"
            oncePlaced(goes)
            val copy = paste(item, "/net/s2/Shelf") + if (folder) "/01.cbz" else ""
            bothBack()
            metered(false)
            assertEquals(case, mapOf(id to copy), BookIds.elsewhere(setOf(id), item))
            delete(item)
            assertKeptFor(id, copy)
            assertEquals(case, id, idOf(copy))
        }
    }

    /** Nothing tells what the copy is by then. */
    @Test
    fun aCopyIsMadeThoughBothSharesGoAsItIsInPlace() {
        world()
        val (id, series) = movedSeries()
        oncePlaced {
            fake.offline = true
            other.offline = true
        }
        val copy = paste(series, "/net/s2/Shelf") + "/01.cbz"
        bothBack()
        assertEquals(emptyMap<BookId, String>(), BookIds.elsewhere(setOf(id), series))
        assertKeptFor(id, "$series/01.cbz")
        assertArrayEquals(bookBytes(1), at(copy).readBytes())
    }

    /** At the same size, before it is copied or just after. */
    @Test
    fun aBookPutInThePlaceOfOneMovedGetsNoneOfItsData() {
        for (after in listOf(false, true)) {
            world()
            val (id, series) = movedSeries()
            val book = "$series/01.cbz"
            val new = bookBytes(1).also { it[it.size / 2] = 9; it[60] = 9 }
            fun replace() {
                at(book).writeBytes(new)
                at(book).setLastModified(BOOK_TIME + 60_000)
            }
            if (after) oncePlaced(::replace) else replace()
            val copy = paste(book, "/net/s2/Shelf")
            assertEquals(BookIds.peek(at(copy)), BookIds.known(Remotes.file(copy)))
            assertEquals(after, idOf(copy) == id)
            delete(book)
            if (after) assertKeptFor(id, copy) else assertForgotten(id)
        }
    }

    /** As its share did not tell of it once written back. */
    @Test
    fun aCompactedBookKeepsItsDataWithItsCopy() {
        world()
        val (_, series) = movedSeries()
        val book = "$series/01.cbz"
        fake.step = { what, done ->
            if (!done && what == "stat Shelf/Series/01 (compacted).cbz" && library.history().any { it.path.endsWith("(compacted).cbz") }) {
                fake.step = { _, _ -> }
                throw lost()
            }
        }
        val made = (jobs.rebuild(listOf(book), FileJobs.Rebuild.COMPACT, false, false, jobs.look(listOf(book)), Heard(), writeBack = setOf("s1")) as FileWork.Outcome.Done).path!!
        bothBack()
        val id = BookIds.peek(at(made))
        assertUnknown(made, id)
        val copy = paste(made, "/net/s2/Shelf")
        delete(made)
        assertKeptFor(id, copy)
    }

    private companion object {
        const val BOOK_TIME = 1_600_000_000_000L
    }
}
