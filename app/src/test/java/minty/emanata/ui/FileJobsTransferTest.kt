package minty.emanata.ui

import android.app.Application
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.Transfer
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

/** What the library keeps for books follows the copies the app makes, on the device and on a share. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class FileJobsTransferTest : ShareJobsCase() {

    private fun bytes(n: Int) = ByteArray(5_000 + n) { (it * 7 + n).toByte() }

    /** Folder [name] on the device or, with [remote], the share; its path. */
    private fun folder(name: String, remote: Boolean): String =
        if (remote) File(share, name).mkdirs().let { "/net/s1/$name" } else File(tmp.root, "device/$name").apply { mkdirs() }.path

    /** The file at [path] on the device or the share. */
    private fun at(path: String) = if (Remotes.isRemote(path)) File(share, path.removePrefix("/net/s1/")) else File(path)

    private fun write(dir: String, name: String, n: Int): String =
        Transfer.child(dir, name).also { at(it).apply { parentFile!!.mkdirs() }.writeBytes(bytes(n)) }

    private fun paste(path: String, dir: String, move: Boolean, replace: Boolean = false): FileWork.Outcome.Done {
        val item = FileClipboard.Item(path, at(path).isDirectory)
        val over = if (replace) FileSpaces.of(dir).stat(Transfer.child(dir, item.name)) else null
        return jobs.transfer(FileClipboard.Clip(listOf(item), move), dir, listOf(FileJobs.Plan(item, item.name, replace, over)), Heard()) as FileWork.Outcome.Done
    }

    private fun delete(path: String) {
        val item = FileClipboard.Item(path, at(path).isDirectory)
        assertTrue(jobs.delete(listOf(item), jobs.look(listOf(path)), Heard()) is FileWork.Outcome.Done)
    }

    private fun assertForgotten(id: BookId) {
        assertFalse(library.isFavorite(id))
        assertNull(library.historyFor(id))
        assertTrue(library.bookmarksFor(id).isEmpty())
    }

    /** Each pair of a source and a target, on the device or the share. */
    private fun places(block: (from: Boolean, to: Boolean) -> Unit) {
        for (from in listOf(false, true)) for (to in listOf(false, true)) {
            fresh()
            BookIds.clear()
            File(tmp.root, "device").deleteRecursively()
            block(from, to)
        }
    }

    @Test
    fun booksInTheFolderReplacingTheirsKeepTheirData() = places { from, to ->
        for (move in listOf(true, false)) {
            val old = Transfer.child(folder("Old $move", to), "Series")
            val book = write(old, "01.cbz", 1)
            val id = keep(book)
            val gone = keep(write(old, "00.cbz", 9))
            // A fuller copy, never listed.
            val new = Transfer.child(folder("New $move", from), "Series")
            write(new, "01.cbz", 1)
            write(new, "02.cbz", 2)
            paste(new, Transfer.parentOf(old), move, replace = true)
            assertKeptFor(id, book)
            assertForgotten(gone)
        }
    }

    @Test
    fun aBookMovedOverItsCopyKeepsItsData() = places { from, to ->
        val here = write(folder("Here", to), "Book.cbz", 1)
        val id = keep(here)
        val there = write(folder("There", from), "Book.cbz", 1)
        assertEquals(id, idOf(there))
        paste(there, Transfer.parentOf(here), move = true, replace = true)
        assertKeptFor(id, here)
        assertFalse(at(there).exists())
    }

    @Test
    fun aCopiedFoldersBooksKeepTheirDataOnceTheOriginalIsDeleted() = places { from, to ->
        val series = Transfer.child(folder("Library", from), "Series")
        val id = keep(write(Transfer.child(series, "Extras"), "01.cbz", 1))
        val card = folder("Card", to)
        paste(series, card, move = false)
        // Clear cache keeps what tells of it.
        BookIds.clear(keep = library.seenAt().keys)
        delete(series)
        assertKeptFor(id, Transfer.child(Transfer.child(Transfer.child(card, "Series"), "Extras"), "01.cbz"))
        // The last copy gone, its lists go.
        delete(Transfer.child(card, "Series"))
        assertForgotten(id)
    }

    @Test
    fun aBookReplacedOnTheDeviceDuringItsMoveIsNotTakenForItsCopy() {
        val series = Transfer.child(folder("Library", false), "Series")
        val first = write(series, "01.cbz", 1)
        write(series, "02.cbz", 2)
        val shelf = folder("Other", true)
        fake.step = { what, done -> if (done && what.startsWith("create") && what.endsWith("02.cbz")) at(first).writeBytes(bytes(900)) }
        assertTrue(paste(series, shelf, move = true).sourceLeft)
        fake.step = { _, _ -> }
        assertArrayEquals(bytes(900), at(first).readBytes())
        val copy = "$shelf/Series/01.cbz"
        assertArrayEquals(bytes(1), at(copy).readBytes())
        assertEquals(BookIds.peek(at(copy)), idOf(copy))
    }

    @Test
    fun aShareIsReadOnlyForBooksThatMayBeThereAgain() {
        val series = Transfer.child(folder("Library", true), "Series")
        for (n in 1..3) write(series, "0$n.cbz", n)
        val shelf = folder("Other", true)
        val id = keep(write(shelf, "Series/01.cbz", 1))
        val opened = ArrayList<String>()
        fake.step = { what, _ -> if (what.startsWith("open")) opened += what }
        paste(series, shelf, move = true, replace = true)
        assertEquals(listOf("open Other/Series/01.cbz"), opened.distinct())
        assertKeptFor(id, "$shelf/Series/01.cbz")
    }
}
