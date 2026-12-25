package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.files.DeviceSpace
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpace
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.Transfer
import minty.emanata.net.ChangeRefused
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    private fun paste(path: String, dir: String, move: Boolean, replace: Boolean = false) = pasted(path, dir, move, replace) as FileWork.Outcome.Done

    private fun pasted(path: String, dir: String, move: Boolean, replace: Boolean): FileWork.Outcome {
        val item = FileClipboard.Item(path, at(path).isDirectory)
        val over = if (replace) FileSpaces.of(dir).stat(Transfer.child(dir, item.name)) else null
        return jobs.transfer(FileClipboard.Clip(listOf(item), move), dir, listOf(FileJobs.Plan(item, item.name, replace, over)), Heard())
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

    /** Items its share lists without telling what they are, as a server does of files it can't read. */
    @Test
    fun aFolderIsCopiedWithoutWhatItsShareDoesNotTellOf() {
        val series = Transfer.child(folder("Library", true), "Series")
        for ((i, name) in listOf("01.cbz", "02.cbz", "Extras/03.cbz", "Extras/04.cbz").withIndex()) write(series, name, i)
        val other = write(folder("Library", true), "Other.cbz", 9)
        fake.untold += listOf("02.cbz", "04.cbz")
        val near = folder("Near", false)
        val items = listOf(FileClipboard.Item(series, true), FileClipboard.Item(other, false))
        val asked = FileJobs.WaitingDeletes.ask()
        val outcome = jobs.transfer(FileClipboard.Clip(items, move = false), near, items.map { FileJobs.Plan(it, it.name) }, Heard()) as FileWork.Outcome.Done
        assertEquals(2 to listOf("02.cbz", "04.cbz"), outcome.count to outcome.missing)
        assertEquals(setOf("01.cbz", "Extras/03.cbz"), File(near, "Series").walk().filter { it.isFile }.map { it.relativeTo(File(near, "Series")).invariantSeparatorsPath }.toSet())
        // A delete waiting behind it leaves the original, all there is of those.
        assertEquals(FileProblem.Kind.KEPT, FileJobs.WaitingDeletes.keeps(asked, series))
        assertNull(FileJobs.WaitingDeletes.keeps(asked, other))
        FileJobs.WaitingDeletes.done(asked)
        assertTrue(pasted(series, folder("Moved", false), move = true, replace = false) is FileWork.Outcome.Failed)
        assertTrue(at("$series/01.cbz").isFile)
        FileClipboard.clear()
    }

    @Test
    fun aFolderIsListedOnceForAllTheBooksReplacedInIt() {
        val shelf = folder("Shelf", remote = true)
        val from = folder("From", remote = true)
        val names = (1..30).map { "$it.cbz" }
        val old = names.mapIndexed { i, name -> keep(write(shelf, name, i)) }
        val items = names.mapIndexed { i, name -> FileClipboard.Item(write(from, name, 100 + i), false) }
        val plans = items.map { FileJobs.Plan(it, it.name, true, FileSpaces.of(shelf).stat(Transfer.child(shelf, it.name))) }
        val lists = fake.lists
        assertEquals(30, (jobs.transfer(FileClipboard.Clip(items, false), shelf, plans, Heard()) as FileWork.Outcome.Done).count)
        assertEquals(1, fake.lists - lists)
        old.forEach(::assertForgotten)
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

    /** Its history would open the other book. */
    @Test
    fun aBookReplacedByOneSpelledInOtherCaseIsForgotten() = places { from, to ->
        for (move in listOf(true, false)) {
            val shelf = folder("Shelf $move", to)
            val old = keep(write(shelf, "book.cbz", 1))
            // Told apart here, both would stay.
            assumeTrue(File(at(shelf), "BOOK.cbz").exists())
            val new = write(folder("New $move", from), "Book.cbz", 2)
            val id = keep(new)
            paste(new, shelf, move, replace = true)
            assertForgotten(old)
            assertKeptFor(id, if (move) Transfer.child(shelf, "Book.cbz") else new)
            // The same book again keeps what it has.
            val again = write(folder("Again $move", from), "BOOK.cbz", 2)
            paste(again, shelf, move, replace = true)
            assertTrue(library.isFavorite(id))
        }
    }

    /** The reader would go on saving its place for the book gone. */
    @Test
    fun aBookOpenInTheReaderIsNotReplacedByOneSpelledInOtherCase() = places { from, to ->
        for (move in listOf(true, false)) {
            val shelf = folder("Shelf $move", to)
            val old = write(shelf, "book.cbz", 1)
            assumeTrue(File(at(shelf), "BOOK.cbz").exists())
            val id = keep(old)
            val new = write(folder("New $move", from), "Book.cbz", 2)
            OpenBooks.opened(old)
            try {
                val failed = pasted(new, shelf, move, replace = true) as FileWork.Outcome.Failed
                assertEquals(ChangeRefused.Why.IN_READER, (failed.error as ChangeRefused).why)
            } finally {
                OpenBooks.closed(old)
            }
            assertArrayEquals(bytes(1), at(old).readBytes())
            assertArrayEquals(bytes(2), at(new).readBytes())
            assertKeptFor(id, old)
        }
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

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on) }
        Metered.forget()
    }

    /** Moves the books [names] of the share's folder Far to the device as one queued operation. */
    private fun moveHere(names: List<String>, largeOk: Boolean = false): FileWork.Outcome {
        val items = names.map { FileClipboard.Item("/net/s1/Far/$it", false) }
        return jobs.transfer(FileClipboard.Clip(items, move = true), folder("Near", false), items.map { FileJobs.Plan(it, it.name) }, Heard(), largeOk)
    }

    /** The connection turned metered while they waited, or between two. */
    @Test
    fun aQueuedMoveFollowsTheMeteredChoiceAtEachItem() {
        val names = listOf("1.cbz", "2.cbz", "3.cbz")
        val far = folder("Far", true)
        prefs.meteredWarnMb = 1
        try {
            for (n in names) File(at(far), n).writeBytes(ByteArray(450_000) { n[0].code.toByte() })
            metered(true)
            prefs.meteredStart = MeteredStart.BLOCK
            val blocked = moveHere(names) as FileWork.Outcome.Failed
            assertEquals(RemoteException.Reason.METERED, (blocked.error as RemoteException).reason)
            prefs.meteredStart = MeteredStart.ASK
            // All three weigh more than may go unasked, though none does alone.
            val held = moveHere(names) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.LARGE to "1.cbz", (held.error as FileProblem).let { it.kind to it.name })
            assertEquals(0, held.done)
            assertEquals(names, at(far).list()!!.sorted())
            assertEquals("back as a Paste", names.map { "$far/$it" }, FileClipboard.clips.value.last().items.map { it.path })
            // What is left by then may.
            metered(false)
            fake.step = { what, done -> if (done && what == "remove Far/1.cbz") metered(true) }
            assertEquals(3, (moveHere(names) as FileWork.Outcome.Done).count)
            for (n in names) File(at(far), n).writeBytes(ByteArray(900_000))
            File(tmp.root, "device/Near").deleteRecursively()
            metered(false)
            val part = moveHere(names) as FileWork.Outcome.Failed
            assertEquals(1, part.done)
            assertEquals(listOf("2.cbz", "3.cbz"), at(far).list()!!.sorted())
            // Asked at the tap, and agreed to.
            assertEquals(2, (moveHere(names.drop(1), largeOk = true) as FileWork.Outcome.Done).count)
        } finally {
            metered(false)
            FileClipboard.clear()
        }
    }

    @Test
    fun aBookReplacedOnTheDeviceDuringItsMoveIsNotTakenForItsCopy() {
        val series = Transfer.child(folder("Library", false), "Series")
        val first = write(series, "01.cbz", 1)
        val ids = listOf(first, write(series, "02.cbz", 2)).map(::keep)
        val shelf = folder("Other", true)
        fake.step = { what, done -> if (done && what.startsWith("create") && what.endsWith("02.cbz")) at(first).writeBytes(bytes(900)) }
        val moved = paste(series, shelf, move = true)
        assertEquals(listOf("01.cbz"), moved.changed)
        assertFalse("nothing else is left", moved.sourceLeft)
        assertEquals(emptyList<String>(), moved.gone)
        fake.step = { _, _ -> }
        assertArrayEquals(bytes(900), at(first).readBytes())
        val copy = "$shelf/Series/01.cbz"
        assertArrayEquals(bytes(1), at(copy).readBytes())
        fun assertAllFollowed() = ids.forEachIndexed { i, id -> assertFollowed(id, "$shelf/Series/0${i + 1}.cbz") }
        assertAllFollowed()
        // What is left goes before the copies were ever listed.
        delete(series)
        assertAllFollowed()
        assertEquals(BookIds.peek(at(copy)), idOf(copy))
        assertEquals(ids[0], idOf(copy))
    }

    /** As [assertKeptFor], whichever separator the device this runs on has. */
    private fun assertFollowed(id: BookId, path: String) {
        assertTrue(path, library.isFavorite(id))
        assertEquals(path, library.historyFor(id)?.path?.replace(File.separatorChar, '/'))
        assertEquals(path, listOf(1), library.bookmarksFor(id).map { it.page })
    }

    /** At its size, so only its time tells. */
    @Test
    fun aBookReplacedByOneOfItsSizeDuringItsCopyIsNotTakenForItsCopy() {
        val series = Transfer.child(folder("Library", false), "Series")
        val first = write(series, "01.cbz", 1)
        assertTrue(at(first).setLastModified(1_600_000_000_000L))
        write(series, "02.cbz", 2)
        val id = keep(first)
        val shelf = folder("Other", true)
        val new = ByteArray(bytes(1).size) { 3 }
        fake.step = { what, done -> if (done && what.startsWith("create") && what.endsWith("02.cbz")) at(first).writeBytes(new) }
        paste(series, shelf, move = false)
        fake.step = { _, _ -> }
        assertArrayEquals(new, at(first).readBytes())
        val copy = "$shelf/Series/01.cbz"
        assertEquals(id, idOf(copy))
        // The new one goes; the copy still keeps the old one's.
        delete(series)
        assertFollowed(id, copy)
    }

    @Test
    fun booksWhoseOriginalsWentFollowThoughOthersCouldNotBeDeleted() {
        val series = Transfer.child(folder("Library", true), "Series")
        val ids = (1..2).map { keep(write(series, "0$it.cbz", it)) }
        val near = folder("Near", false)
        fake.step = { what, done -> if (what == "remove Library/Series/01.cbz" && !done) throw ChangeRefused(ChangeRefused.Why.IN_USE) }
        val moved = paste(series, near, move = true)
        fake.step = { _, _ -> }
        assertTrue(moved.sourceLeft)
        assertEquals(emptyList<String>(), moved.changed)
        val copies = Transfer.child(near, "Series").replace(File.separatorChar, '/')
        assertFollowed(ids[0], "$series/01.cbz")
        assertFollowed(ids[1], "$copies/02.cbz")
        delete(series)
        for ((i, id) in ids.withIndex()) assertFollowed(id, "$copies/0${i + 1}.cbz")
    }

    /** Told whatever else the operation came to. */
    @Test
    fun aChangedOriginalIsToldThoughAnotherItemFailsOrTheMoveIsCanceled() {
        val here = folder("Here", false)
        val shelf = folder("Other", true)
        for (cancel in listOf(false, true)) {
            val book = write(here, "$cancel 1.cbz", 1)
            val other = write(here, "$cancel 2.cbz", 2)
            val heard = Heard()
            // Once the copy is in place, only its original is left to go.
            fake.step = { what, done ->
                if (done && what.startsWith("rename") && what.endsWith("$cancel 1.cbz")) {
                    at(book).writeBytes(bytes(900))
                    if (cancel) heard.on = false else at(other).delete()
                }
            }
            val items = listOf(book, other).map { FileClipboard.Item(it, false) }
            val outcome = jobs.transfer(FileClipboard.Clip(items, move = true), shelf, items.map { FileJobs.Plan(it, it.name) }, heard)
            fake.step = { _, _ -> }
            assertEquals(1, if (cancel) (outcome as FileWork.Outcome.Canceled).done else (outcome as FileWork.Outcome.Failed).done)
            assertEquals(listOf("$cancel 1.cbz"), outcome.changed)
            assertFalse(outcome.sourceLeft)
            assertArrayEquals(bytes(900), at(book).readBytes())
        }
        FileClipboard.clear()
    }

    /** Copies folder Series of three books known to the index, the first kept, to another folder of the device, [alive] asked with the copy's path once it is in place; the ID kept, and the copy. */
    private fun copySeries(alive: (String) -> Boolean): Triple<BookId, String, String> {
        val series = Transfer.child(folder("Library", false), "Series")
        val id = keep(write(series, "01.cbz", 1))
        for (n in 2..3) idOf(write(series, "0$n.cbz", n))
        val card = folder("Card", false)
        val copy = Transfer.child(card, "Series")
        val heard = object : Heard() {
            override val alive get() = !File(copy).exists() || alive(copy)
        }
        val item = FileClipboard.Item(series, true)
        val outcome = jobs.transfer(FileClipboard.Clip(listOf(item), move = false), card, listOf(FileJobs.Plan(item, item.name)), heard)
        assertEquals(1, (outcome as FileWork.Outcome.Done).count)
        return Triple(id, series, copy)
    }

    @Test
    fun aCopyCanceledOnceInPlaceIsReadOnlyForBooksSomethingIsKeptFor() {
        val (id, series, copy) = copySeries { false }
        assertEquals(listOf(id, null, null), (1..3).map { BookIds.last(Transfer.child(copy, "0$it.cbz")) })
        delete(series)
        assertFollowed(id, Transfer.child(copy, "01.cbz").replace(File.separatorChar, '/'))
    }

    /** However many books it copied. */
    @Test
    fun aCanceledCopyLooksUpWhatIsKeptOnce() {
        var looks = 0
        val counting = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val stored = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by stored {
                    override fun getString(key: String, default: String?): String? {
                        // Read here only to tell what is kept for every book.
                        if (key == "no_repack") looks++
                        return stored.getString(key, default)
                    }
                }
            }
        }
        library = Library(counting)
        jobs = newJobs()
        copySeries { false }
        assertEquals(1, looks)
    }

    @Test
    fun theBooksOfACopiedFolderAreIndexedInOneWrite() {
        fun stored(copy: String) = SQLiteDatabase.openDatabase(context.getDatabasePath("book_ids.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT path FROM ids", null).use { rows -> List(rows.count) { rows.moveToNext(); rows.getString(0) } }.count { it.startsWith(copy) }
        }
        val meanwhile = ArrayList<Int>()
        val (_, _, copy) = copySeries { meanwhile += stored(it); true }
        assertEquals(listOf(0, 0, 0), meanwhile)
        assertEquals(3, stored(copy))
    }

    @Test
    fun aCopyOnAShareRemovedFromTheAppKeepsNothing() {
        val far = write(folder("Far", true), "Book.cbz", 1)
        // Listed, so known.
        idOf(far)
        val near = folder("Near", false)
        paste(far, near, move = false)
        val copy = Transfer.child(near, "Book.cbz")
        val id = keep(copy)
        assertEquals(mapOf(id to far), BookIds.elsewhere(setOf(id), copy))
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        delete(copy)
        assertForgotten(id)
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

    /** The reader reads on from where the book was, and keeps its place there. */
    @Test
    fun aBookOpenInTheReaderIsNeitherMovedRenamedDeletedNorReplaced() = places { from, to ->
        val series = Transfer.child(folder("Library", from), "Series")
        val book = write(series, "01.cbz", 1)
        val shelf = folder("Shelf", to)
        val there = write(shelf, "01.cbz", 2)
        val inside = File(at(shelf), "Series/01.cbz")
        fun move(path: String, over: Boolean = false): FileWork.Outcome {
            val item = FileClipboard.Item(path, at(path).isDirectory)
            val node = if (over) FileSpaces.of(there).stat(there) else null
            return jobs.transfer(FileClipboard.Clip(listOf(item), move = !over), shelf, listOf(FileJobs.Plan(item, item.name, over, node)), Heard())
        }
        fun refused(outcome: FileWork.Outcome) {
            assertEquals(ChangeRefused.Why.IN_READER, ((outcome as FileWork.Outcome.Failed).error as ChangeRefused).why)
            assertArrayEquals(bytes(1), at(book).readBytes())
            assertArrayEquals(bytes(2), at(there).readBytes())
            assertEquals("nothing half made", listOf("01.cbz"), at(shelf).list()!!.toList())
        }
        fun open(path: String, block: () -> Unit) {
            // The reader's paths have the device's separators.
            val file = Remotes.file(path).absolutePath
            OpenBooks.opened(file)
            try {
                block()
            } finally {
                OpenBooks.closed(file)
            }
        }
        open(book) {
            refused(move(series))
            assertEquals(ChangeRefused.Why.IN_READER, assertThrows(ChangeRefused::class.java) { jobs.rename(series, "Series 1", jobs.look(listOf(series))) }.why)
            refused(jobs.delete(listOf(FileClipboard.Item(series, true)), jobs.look(listOf(series)), Heard()))
        }
        open(there) { refused(move(book, over = true)) }
        assertTrue(move(series) is FileWork.Outcome.Done)
        assertArrayEquals(bytes(1), inside.readBytes())
        FileClipboard.clear()
    }

    /** All of it is copied by then, maybe for hours. */
    @Test
    fun aBookOpenedOnlyWhileItIsCopiedIsWaitedFor() {
        val series = Transfer.child(folder("Library", false), "Series")
        val book = write(series, "01.cbz", 1)
        val shelf = folder("Shelf", true)
        val clip = FileClipboard.Clip(listOf(FileClipboard.Item(series, true)), move = true)
        var copies = 0
        fun move(p: Heard): FileWork.Outcome {
            var opened = false
            fake.step = { what, done ->
                if (done && what.startsWith("create")) {
                    copies++
                    if (!opened) OpenBooks.opened(book)
                    opened = true
                }
            }
            return try {
                jobs.transfer(clip, shelf, clip.items.map { FileJobs.Plan(it, it.name) }, p)
            } finally {
                fake.step = { _, _ -> }
                if (OpenBooks.isOpen(book)) OpenBooks.closed(book)
            }
        }
        val waits = ArrayList<FileWork.Pause?>()
        val given = move(object : Heard() {
            override fun paused(why: FileWork.Pause?) {
                waits += why
                if (why != null) on = false
            }
        })
        assertEquals("$given", 1, (given as FileWork.Outcome.Canceled).givenBack)
        assertArrayEquals(bytes(1), at(book).readBytes())
        assertEquals("nothing half made", emptyList<String>(), at(shelf).list()!!.toList())
        FileClipboard.clear()
        copies = 0
        val done = move(object : Heard() {
            override fun paused(why: FileWork.Pause?) {
                waits += why
                if (why == null) return
                assertFalse("not before it is closed", File(at(shelf), "Series").exists())
                OpenBooks.closed(book)
            }
        })
        assertTrue("$done", done is FileWork.Outcome.Done)
        assertEquals("copied once", 1, copies)
        assertEquals(listOf(FileWork.Pause.BOOK_OPEN, FileWork.Pause.BOOK_OPEN, null), waits)
        assertArrayEquals(bytes(1), File(at(shelf), "Series/01.cbz").readBytes())
        assertFalse(at(series).exists())
    }

    @Test
    fun aBookDeletedThoughTheAnswerIsLostIsForgotten() {
        val id = keep(write(folder("Far", true), "Book.cbz", 1))
        val item = FileClipboard.Item("/net/s1/Far/Book.cbz", false)
        fake.step = { what, done -> if (done && what.startsWith("delete")) throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost") }
        val outcome = jobs.delete(listOf(item), jobs.look(listOf(item.path)), Heard())
        fake.step = { _, _ -> }
        assertEquals(listOf(item.path), outcome.gone)
        assertTrue("$outcome", outcome is FileWork.Outcome.Done)
        assertForgotten(id)
    }

    @Test
    fun aBookDeletedJustBeforeItsShareGoesIsForgotten() {
        val id = keep(write(folder("Far", true), "Book.cbz", 1))
        val item = FileClipboard.Item("/net/s1/Far/Book.cbz", false)
        fake.step = { what, done -> if (done && what.startsWith("delete")) fake.offline = true }
        val outcome = jobs.delete(listOf(item), jobs.look(listOf(item.path)), Heard())
        assertEquals(listOf(item.path), outcome.gone)
        assertTrue("$outcome", outcome is FileWork.Outcome.Done)
        assertForgotten(id)
    }

    /** A folder kept as a favorite, its layout chosen, with a book in it; its path. */
    private fun favorite(remote: Boolean): String {
        File(tmp.root, "device").deleteRecursively()
        val series = Transfer.child(folder("From", remote), "Series")
        write(Transfer.child(series, "Extras"), "01.cbz", 1)
        write(series, "02.cbz", 2)
        library.toggleFavoriteFolder(series)
        library.setFolderLayout(series, FolderLayout.Direction("rtl"))
        return series
    }

    /** What was kept for the folder at [old] is with it, at [new] once all its files are there alone. */
    private fun assertFavoriteFollowed(case: String, old: String, new: String) {
        val left = at(old).walkTopDown().any { it.isFile }
        val now = if (left) old else new
        assertTrue(case, at(now).walkTopDown().count { it.isFile } == 2 || left)
        assertEquals(case, listOf(now), library.favorites())
        assertEquals(case, "rtl", library.folderLayout(now)?.dir)
        assertEquals(case, emptyList<String>(), File(context.filesDir, "moves").list().orEmpty().toList())
    }

    @Test
    fun aFoldersFavoriteFollowsItThoughTheAppStopsAsItMoves() {
        for ((from, to) in listOf(true to true, true to false, false to true)) for (done in listOf(false, true)) {
            var at = 0
            do {
                fresh()
                val old = favorite(from)
                val new = Transfer.child(folder("To", to), "Series")
                val stopped = stoppedAt(at, done) { paste(old, Transfer.parentOf(new), move = true) }
                jobs.recover()
                jobs.recoverOn("s1")
                assertFavoriteFollowed("$from to $to, stopped at $at, done $done", old, new)
                at++
            } while (stopped)
            assertTrue("only $at steps", at > 1)
        }
    }

    @Test
    fun aFoldersFavoriteFollowsItThoughItsShareDoesNotTellThatItMoved() {
        for (rename in listOf(false, true)) for (after in listOf(false, true)) {
            var at = 0
            do {
                fresh()
                val old = favorite(true)
                val new = Transfer.child(if (rename) Transfer.parentOf(old) else folder("To", true), if (rename) "Renamed" else "Series")
                val lost = losing(at, after, forGood = true) {
                    runCatching { if (rename) jobs.rename(old, "Renamed", jobs.look(listOf(old))) else pasted(old, Transfer.parentOf(new), move = true, replace = false) }
                }
                fake.offline = false
                Remotes.retry("s1")
                FileClipboard.clear()
                jobs.recoverOn("s1")
                assertFavoriteFollowed("renamed $rename, lost at $at, after $after", old, new)
                at++
            } while (lost)
            assertTrue("only $at steps", at > 1)
        }
    }

    @Test
    fun aFoldersFavoriteFollowsItOnTheDeviceThoughTheAppStopsAsItIsRenamed() {
        for (name in listOf("Renamed", "SERIES")) {
            fresh()
            val old = favorite(false)
            val new = Transfer.child(Transfer.parentOf(old), name)
            var renamed = 0
            FileSpaces.device = object : FileSpace by DeviceSpace {
                override fun sameAs(other: FileSpace) = other === this
                override fun insisting() = this
                override fun rename(from: String, to: String) = DeviceSpace.rename(from, to).also { if (to == new) stop() }
                override fun renameByListing(from: String, to: String) = DeviceSpace.renameByListing(from, to).also { if (to == new) stop() }
                private fun stop() {
                    renamed++
                    throw Stopped()
                }
            }
            try {
                assertThrows(Stopped::class.java) { jobs.rename(old, name, jobs.look(listOf(old))) }
            } finally {
                FileSpaces.device = DeviceSpace
            }
            assertEquals(1, renamed)
            assertTrue(File(old).parentFile!!.list()!!.contains(name))
            restarted()
            jobs.recover()
            assertEquals(listOf(new), library.favorites())
            assertEquals("rtl", library.folderLayout(new)?.dir)
            assertTidy()
            library.toggleFavoriteFolder(new)
        }
    }

    /** Neither listed since. */
    @Test
    fun aRepackedBookKeepsItsDataOnceItsCopyIsDeleted() {
        val dir = File(folder("Here", false))
        val book = File(dir, "Book.cbz").apply { writeBytes(zipBytes((1..3).map { "$it.jpg" to jpeg(it) })) }
        val id = keep(book.path)
        val done = jobs.rebuild(listOf(book.path), FileJobs.Rebuild.REPACK, true, false, jobs.look(listOf(book.path)), Heard()) as FileWork.Outcome.Done
        val new = library.history().single { it.path == done.path }.id
        assertFalse(id == new)
        val card = folder("Card", false)
        paste(book.path, card, move = false)
        library.seen(BookRef(new, Transfer.child(card, "Book.cbz")))
        delete(Transfer.child(card, "Book.cbz"))
        assertKeptFor(new, book.path)
    }

    /** Its history would open the other book. */
    @Test
    fun aDeletedBookWhoseCopyIsAnotherBookByNowIsForgotten() {
        val book = write(folder("Here", false), "Book.cbz", 1)
        val card = folder("Card", false)
        paste(book, card, move = false)
        val id = keep(book)
        assertArrayEquals(bytes(1), at(write(card, "Book.cbz", 1)).readBytes())
        assertEquals("the same book written again", setOf(id), BookIds.elsewhere(setOf(id), book).keys)
        write(card, "Book.cbz", 2)
        delete(book)
        assertForgotten(id)
    }

    /** As a folder and a book of the one it would replace, picked in the favorites. */
    @Test
    fun aFolderHoldingAnotherItemOfThePasteIsNotReplaced() = places { from, to ->
        for (move in listOf(false, true)) {
            val shelf = folder("Shelf $move", to)
            val inside = write(Transfer.child(shelf, "Loose"), "Book.cbz", 1)
            write(shelf, "Book.cbz", 2)
            val loose = Transfer.child(folder("Other $move", from), "Loose")
            write(loose, "01.cbz", 3)
            val items = listOf(FileClipboard.Item(loose, true), FileClipboard.Item(inside, false))
            val plans = items.map { FileJobs.Plan(it, it.name, replace = true, over = FileSpaces.of(shelf).stat(Transfer.child(shelf, it.name))) }
            val failed = jobs.transfer(FileClipboard.Clip(items, move), shelf, plans, Heard()) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.HOLDS_SOURCE to "Loose", (failed.error as FileProblem).let { it.kind to it.name })
            assertEquals(1, failed.done)
            assertArrayEquals(bytes(1), at(Transfer.child(shelf, "Book.cbz")).readBytes())
            assertArrayEquals(bytes(3), at(Transfer.child(loose, "01.cbz")).readBytes())
            FileClipboard.clear()
        }
    }

    /** Before the app has asked it for the copy: for one call, or for good. */
    @Test
    fun aBookWhoseCopysShareGoesOnceItIsInPlaceKeepsItsDataOnceTheOriginalIsDeleted() {
        for (series in listOf(false, true)) for (forGood in listOf(false, true)) {
            fresh()
            BookIds.clear()
            val here = folder("Here $series $forGood", false)
            val book = write(if (series) Transfer.child(here, "Series") else here, "01.cbz", 1)
            val id = keep(book)
            val shelf = folder("Shelf", true)
            val item = if (series) Transfer.parentOf(book) else book
            var placed = false
            fake.step = { what, done ->
                if (done && what.startsWith("rename")) placed = true
                else if (placed && !done && what.startsWith("stat Shelf/")) {
                    placed = false
                    fake.offline = forGood
                    throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
                }
            }
            paste(item, shelf, move = false)
            assertFalse("the share told of the copy", placed)
            delete(item)
            fake.step = { _, _ -> }
            fake.offline = false
            Remotes.retry("s1")
            val copy = shelf + (if (series) "/Series" else "") + "/01.cbz"
            assertKeptFor(id, copy)
            if (forGood) assertEquals("read once the share tells of it", null, BookIds.known(Remotes.file(copy)))
            assertEquals(id, idOf(copy))
        }
    }

    /** Its favorite would open the other book. */
    @Test
    fun aBookReplacedJustBeforeItsShareGoesIsForgotten() {
        for (move in listOf(false, true)) for (forGood in listOf(false, true)) {
            // Moved, its original is gone: nothing tells what came in the other's place.
            if (move && forGood) continue
            fresh()
            BookIds.clear()
            val old = keep(write(folder("Shelf", true), "01.cbz", 2))
            val new = write(folder("Here", false), "01.cbz", 1)
            val id = keep(new)
            var left = false
            fake.step = { what, done ->
                if (done && what.startsWith("delete Shelf/.01.cbz")) left = true
                else if (left && !done && what.startsWith("stat Shelf/")) {
                    left = false
                    fake.offline = forGood
                    throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
                }
            }
            paste(new, "/net/s1/Shelf", move, replace = true)
            assertFalse("the share told of the copy", left)
            assertForgotten(old)
            assertKeptFor(id, if (move) "/net/s1/Shelf/01.cbz" else new)
        }
    }

    /** By another device, before the books of a large folder are all known. */
    @Test
    fun aBookPutInPlaceOfOneJustCopiedIsNotTakenForIt() {
        val book = write(folder("Here", false), "Book.cbz", 1)
        val id = keep(book)
        val shelf = folder("Other", true)
        val copy = "$shelf/Book.cbz"
        fake.step = { what, done -> if (done && what.startsWith("rename") && what.endsWith("Other/Book.cbz")) at(copy).writeBytes(bytes(900)) }
        paste(book, shelf, move = false)
        fake.step = { _, _ -> }
        Remotes.list(shelf)
        assertEquals(BookIds.peek(at(copy)), idOf(copy))
        assertFalse(id == idOf(copy))
    }

    /** One file refuses to go, and the folder stays with it. */
    @Test
    fun aFolderDeletedInPartForgetsTheBooksThatWent() {
        val series = Transfer.child(folder("Library", true), "Series")
        val kept = write(series, "01.cbz", 1)
        val gone = listOf(write(series, "02.cbz", 2), write(Transfer.child(series, "Extras"), "03.cbz", 3))
        val ids = (listOf(kept) + gone).map(::keep)
        library.toggleFavoriteFolder(Transfer.child(series, "Extras"))
        fake.step = { what, done -> if (!done && what == "delete Library/Series") {
            for (n in listOf("02.cbz", "Extras")) assertTrue(File(at(series), n).deleteRecursively())
            throw ChangeRefused(ChangeRefused.Why.READ_ONLY)
        } }
        val failed = jobs.delete(listOf(FileClipboard.Item(series, true)), jobs.look(listOf(series)), Heard())
        fake.step = { _, _ -> }
        assertTrue("$failed", failed is FileWork.Outcome.Failed)
        assertKeptFor(ids[0], kept)
        ids.drop(1).forEach(::assertForgotten)
        assertFalse(library.isFavoriteFolder(Transfer.child(series, "Extras")))
    }
}
