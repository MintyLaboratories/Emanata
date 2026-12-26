package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteStat
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.testing.bookId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONArray
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** Books kept for that no reachable location holds are found; the rest note where they are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MissingBooksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var shelf: File
    private lateinit var device: MissingBooks.Location

    /** A card that is not mounted: its listing fails. */
    private val card = MissingBooks.Location("volume:AAAA-1111", "Card", "/storage/AAAA-1111")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        shelf = tmp.newFolder("Shelf")
        device = MissingBooks.Location(BookLocation.DEVICE, "Device", shelf.path)
    }

    /** A book of [size] bytes of [seed] at [file], read once so the index knows it, and marked read. */
    private fun keep(file: File, size: Int, seed: Int): BookRef {
        file.parentFile!!.mkdirs()
        file.writeBytes(ByteArray(size) { (it * seed).toByte() })
        return BookRef(bookId(file), file.path).also { library.setRead(it, true) }
    }

    @Test
    fun booksFoundAnywhereStayAndMovedOnesNoteWhereTheyAreNow() {
        val there = keep(File(shelf, "A/there.cbz"), 300, 3)
        val moved = keep(File(shelf, "A/moved.cbz"), 400, 5)
        val gone = keep(File(shelf, "A/gone.cbz"), 500, 7)
        val to = File(shelf, "B/renamed.cbz").apply { parentFile!!.mkdirs() }
        assertTrue(File(moved.path).renameTo(to))
        File(gone.path).delete()
        // Unseen, and of no missing book's size: never read.
        val other = File(shelf, "B/other.cbz").apply { writeBytes(ByteArray(700) { 1 }) }

        val result = MissingBooks(library, listOf(device)).run()!!

        assertTrue(result.complete)
        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertEquals(Library.Kept(read = true), result.missing.single().kept)
        assertEquals(to.path, library.pathOf(moved.id))
        assertEquals(there.path, library.pathOf(there.id))
        assertNull(BookIds.known(other.path, other.length(), other.lastModified()))
    }

    /** Samba lists a link to a folder as that folder, around in a circle until it gives up. */
    @Test
    fun aLinkBackToItsOwnFolderOnAShareEndsNoScan() {
        val shared = tmp.newFolder("share")
        val fake = FakeRemoteFs(shared)
        File(shared, "Series/Around").mkdirs()
        File(shared, "Series/a.cbz").writeBytes(ByteArray(300) { it.toByte() })
        val around = object : RemoteFs by fake {
            override fun isLink(path: String) = path.endsWith("/Around")
            override fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> {
                if (path.split("/Around").size > 41) throw RemoteException(RemoteException.Reason.MISSING, path)
                return fake.list(path.replace("/Around", ""), unread)
            }
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { around }
        try {
            val file = Remotes.file("/net/s1/Series/a.cbz")
            val book = BookRef(bookId(file), file.path)
            library.setRead(book, true)
            val share = MissingBooks.Location(BookLocation.of("/net/s1"), "Share A", "/net/s1")
            assertEquals(emptyList<String>() to 1, MissingBooks(library, listOf(share)).run()!!.let { it.skipped to it.found })
            File(shared, "Series/a.cbz").delete()
            val gone = MissingBooks(library, listOf(share)).run()!!
            assertEquals(listOf(book.id), gone.missing.map { it.id })
            assertTrue(gone.complete)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** As a share whose folders are links to other disks. */
    @Test
    fun aBookRenamedInALinkedFolderOfAShareIsFound() = onShare { dir, fs, locations ->
        fs.links += "Linked"
        File(dir, "top.cbz").writeBytes(ByteArray(300) { 1 })
        File(dir, "Linked/Inner").mkdirs()
        val books = listOf("Linked/a.cbz", "Linked/Inner/b.cbz").mapIndexed { i, path ->
            File(dir, path).writeBytes(ByteArray(400 + i) { (it * 3).toByte() })
            BookRef(BookIds.of(Remotes.file("/net/s1/$path")), "/net/s1/$path").also { library.setRead(it, true) }
        }
        assertEquals(0, fs.openFiles.get())
        assertTrue(File(dir, "Linked/a.cbz").renameTo(File(dir, "Linked/a 1.cbz")))
        assertTrue(File(dir, "Linked/Inner/b.cbz").renameTo(File(dir, "Linked/b.cbz")))

        val result = MissingBooks(library, locations).run()!!

        assertEquals(emptyList<BookId>() to 2, result.missing.map { it.id } to result.found)
        assertEquals(listOf("/net/s1/Linked/a 1.cbz", "/net/s1/Linked/b.cbz"), books.map { library.pathOf(it.id) })
    }

    /** As Windows lists links, which the scan does not go into. */
    @Test
    fun aBookLastSeenInAFolderListedAsALinkIsLeftUnticked() = onShare { dir, fs, locations ->
        val told = object : RemoteFs by fs {
            override fun list(path: String, unread: (name: String) -> Unit) = fs.list(path, unread).map { if (it.name == "Linked") it.copy(isLink = true) else it }
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { told }
        File(dir, "top.cbz").writeBytes(ByteArray(300) { 1 })
        val books = listOf("Linked/a.cbz", "Linked 2/b.cbz").mapIndexed { i, path ->
            File(dir, path).apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(400 + i) { (it * 3).toByte() })
            BookRef(BookIds.of(Remotes.file("/net/s1/$path")), "/net/s1/$path").also { library.setRead(it, true) }
        }
        assertEquals(0, fs.openFiles.get())
        assertTrue(File(dir, "Linked/a.cbz").renameTo(File(dir, "Linked/a 1.cbz")))
        assertTrue(File(dir, "Linked 2/b.cbz").delete())

        val result = MissingBooks(library, locations).run()!!

        assertTrue(result.complete)
        assertEquals(books.map { it.id }.zip(listOf(false, true)).toMap(), result.missing.associate { it.id to result.ticked(it) })
        assertEquals(books.map { it.id }.zip(listOf(MissingBooks.Why.LINKED, MissingBooks.Why.GONE)).toMap(), result.missing.associate { it.id to it.why })
    }

    @Test
    fun booksLastSeenWhereNoScanReachedAreKeptAndTheRestLeftUnticked() {
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        File(gone.path).delete()
        val onCard = BookRef(BookId(0xcafe), "/storage/AAAA-1111/Comics/card.cbz")
        library.setRead(onCard, true)

        val result = MissingBooks(library, listOf(device, card)).run()!!

        assertFalse(result.complete)
        assertEquals(listOf("Card"), result.skipped)
        assertEquals(listOf(gone.id), result.missing.map { it.id })
    }

    @Test
    fun aCardNotMountedAtAllIsNamedByItsVolume() {
        val onCard = BookRef(BookId(0xcafe), "/storage/AAAA-1111/Comics/card.cbz")
        library.setRead(onCard, true)
        val result = MissingBooks(library, listOf(device)).run()!!
        assertEquals(listOf("AAAA-1111"), result.skipped)
        assertTrue(result.missing.isEmpty())
    }

    @Test
    fun booksOfAnOnlineCatalogAreLeftBeSilently() {
        val root = "/net/${ArchiveAddress.ID}"
        Remotes.serve(listOf(Share(ArchiveAddress.ID, "Catalog", ArchiveAddress, "", ""))) { throw AssertionError("asked") }
        try {
            library.setRead(BookRef(BookId(0xbeef), "$root/item/a.pdf"), true)
            val gone = keep(File(shelf, "gone.cbz"), 500, 7)
            File(gone.path).delete()
            val roots = listOf(StorageRoot(shelf.path, "Device", StorageRoot.Kind.DEVICE), StorageRoot(root, "Catalog", StorageRoot.Kind.CATALOG))
            val result = MissingBooks(library, MissingBooks.locations(roots)).run()!!
            assertTrue(result.complete)
            assertEquals(listOf(gone.id), result.missing.map { it.id })
            assertTrue(result.ticked(result.missing.single()))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun booksOutsideEveryLocationAreLookedForWhereTheyWere() {
        val elsewhere = tmp.newFolder("Elsewhere")
        val kept = keep(File(elsewhere, "kept.cbz"), 300, 3)
        val gone = keep(File(elsewhere, "gone.cbz"), 400, 5)
        File(gone.path).delete()
        // Hidden folders are not walked, but a book seen there is found where it is.
        val hidden = keep(File(shelf, ".hidden/in.cbz"), 600, 11)

        val result = MissingBooks(library, listOf(device)).run()!!

        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertEquals(kept.path, library.pathOf(kept.id))
        assertEquals(hidden.path, library.pathOf(hidden.id))
    }

    @Test
    fun aCanceledScanFindsNothing() {
        keep(File(shelf, "a.cbz"), 300, 3)
        assertNull(MissingBooks(library, listOf(device), alive = { false }).run())
    }

    @Test
    fun progressCountsFoldersAndBooksButNotLooseImages() {
        keep(File(shelf, "A/a.cbz"), 300, 3)
        keep(File(shelf, "B/b.cbz"), 400, 5)
        File(shelf, "B/photo.jpg").writeBytes(ByteArray(100) { 2 })
        val seen = ArrayList<MissingBooks.Progress>()
        MissingBooks(library, listOf(device), progress = { synchronized(seen) { seen += it } }).run()
        assertEquals(MissingBooks.Progress("Device", 3, 2), seen.last())
    }

    @Test
    fun checkingUnknownFilesShowsHowFarItGot() {
        val moved = keep(File(shelf, "a.cbz"), 300, 3)
        val gone = keep(File(shelf, "b.cbz"), 400, 5)
        File(gone.path).delete()
        // Rewritten under another name: the index does not know it there.
        val bytes = File(moved.path).readBytes()
        File(moved.path).delete()
        File(shelf, "c.cbz").writeBytes(bytes)
        val seen = ArrayList<MissingBooks.Progress>()

        val result = MissingBooks(library, listOf(device), progress = { synchronized(seen) { seen += it } }, lanes = 2).run()!!

        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertEquals(File(shelf, "c.cbz").path, library.pathOf(moved.id))
        // Two last-seen paths, then the one file of a missing book's size.
        val checks = seen.filter { it.checking > 0 }
        assertEquals(MissingBooks.Progress("", 1, 1, 0, 3), checks.first())
        assertEquals(MissingBooks.Progress("", 1, 1, 3, 3), checks.last())
    }

    @Test
    fun aBookOfUnknownSizeIsLookedForInEveryFileButLooseImages() {
        // Kept without a size: no file was read for it here.
        val gone = BookRef(BookId(0xbeef), File(shelf, "gone.cbz").path)
        library.setRead(gone, true)
        val photo = File(shelf, "photo.jpg").apply { writeBytes(ByteArray(100) { 2 }) }
        val other = File(shelf, "other.cbz").apply { writeBytes(ByteArray(700) { 1 }) }
        val image = keep(File(shelf, "Pics/page.png"), 200, 13)

        val result = MissingBooks(library, listOf(device)).run()!!

        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertNull(BookIds.known(photo.path, photo.length(), photo.lastModified()))
        assertNotNull(BookIds.known(other.path, other.length(), other.lastModified()))
        // An image book is found where it was seen, not by the walk.
        assertEquals(image.path, library.pathOf(image.id))
    }

    @Test
    fun aBookOfUnknownSizeIsFoundWhereItWentAfterARestore() {
        val file = File(shelf, "b.cbz").apply { writeBytes(ByteArray(300) { 3 }) }
        val book = BookRef(BookIds.peek(file), File(shelf, "a.cbz").path)
        library.setRead(book, true)

        val result = MissingBooks(library, listOf(device)).run()!!

        assertEquals(emptyList<BookId>(), result.missing.map { it.id })
        assertEquals(file.path, library.pathOf(book.id))
    }

    @Test
    fun aBookOfUnknownSizeLeftBeHasNoFileReadForItAlone() {
        val file = File(shelf, "b.cbz").apply { writeBytes(ByteArray(300) { 3 }) }
        val onCard = BookRef(BookIds.peek(file), "/storage/AAAA-1111/Comics/a.cbz")
        library.setRead(onCard, true)

        val result = MissingBooks(library, listOf(device, card)).run()!!

        assertEquals(emptyList<BookId>() to listOf("Card"), result.missing.map { it.id } to result.skipped)
        assertNull(BookIds.known(file.path, file.length(), file.lastModified()))

        // Read for another book, the file is found to be it.
        library.setRead(BookRef(BookId(0xbeef), File(shelf, "gone.cbz").path), true)
        assertEquals(listOf(BookId(0xbeef)), MissingBooks(library, listOf(device, card)).run()!!.missing.map { it.id })
        assertEquals(file.path, library.pathOf(onCard.id))
    }

    @Test
    fun aBookOfUnknownSizeOnAShareGoneMeanwhileHasNoFileRead() = onShare { dir, fs, locations ->
        File(dir, ".kept").mkdirs()
        File(dir, ".kept/b.cbz").writeBytes(ByteArray(800) { 4 })
        library.setRead(BookRef(BookId(0xbeef), "/net/s1/.kept/b.cbz"), true)
        val other = File(shelf, "other.cbz").apply { writeBytes(ByteArray(700) { 1 }) }
        fs.step = { what, done -> if (!done && what.startsWith("open .kept")) fs.offline = true }

        assertEquals(listOf("Share"), MissingBooks(library, locations).run()!!.skipped)

        assertTrue("the share went away", fs.offline)
        assertNull(BookIds.known(other.path, other.length(), other.lastModified()))
    }

    @Test
    fun aLooseImageOfUnknownSizeIsNoArchiveThatCouldNotBeRead() = onShare { dir, fs, locations ->
        File(dir, "b.cbz").writeBytes(ByteArray(800) { 4 })
        val book = BookRef(BookId(0xbeef), File(shelf, "gone.cbz").path)
        val image = BookRef(BookId(0xcafe), File(shelf, "page.png").path)
        library.setReadMany(listOf(book, image), true)
        fs.step = { what, done -> if (!done && what.startsWith("open ")) throw IOException("Refused") }

        val result = MissingBooks(library, locations).run()!!

        assertEquals(mapOf(book.id to MissingBooks.Why.ELSEWHERE, image.id to MissingBooks.Why.GONE), result.missing.associate { it.id to it.why })
        assertEquals(listOf(image.id), result.missing.filter(result::ticked).map { it.id })
    }

    @Test
    fun aBookWhosePathHoldsAnotherFileNowIsListedUnticked() {
        val edited = keep(File(shelf, "edited.cbz"), 300, 3)
        File(edited.path).writeBytes(ByteArray(320) { 9 })

        val result = MissingBooks(library, listOf(device)).run()!!

        assertTrue(result.complete)
        val book = result.missing.single()
        assertEquals(MissingBooks.Why.CHANGED, book.why)
        assertFalse(result.ticked(book))
    }

    @Test
    fun aBookKeptWithNoPlaceKnownIsListedUnticked() {
        val id = BookId(0xf00d)
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("read", JSONArray(listOf(id.hex)).toString()).commit()

        val result = MissingBooks(library, listOf(device)).run()!!

        val book = result.missing.single()
        assertEquals(id, book.id)
        assertNull(book.seen)
        assertEquals(MissingBooks.Why.UNKNOWN, book.why)
        assertFalse(result.ticked(book))
    }

    @Test
    fun aDeviceThatCannotBeListedIsSkippedLikeAnyLocation() {
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        File(gone.path).delete()
        val unlisted = MissingBooks.Location(BookLocation.DEVICE, "Device", File(tmp.root, "absent").path)

        val result = MissingBooks(library, listOf(unlisted)).run()!!

        assertEquals(listOf("Device"), result.skipped)
        assertTrue(result.missing.isEmpty())
        assertTrue(library.hasData(gone.id))
    }

    /** Serves a folder as the share [FakeRemoteFs.share] for [test], given that folder, the share and the locations to scan. */
    private fun onShare(test: (dir: File, fs: FakeRemoteFs, locations: List<MissingBooks.Location>) -> Unit) {
        val dir = tmp.newFolder("nas")
        val fs = FakeRemoteFs(dir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fs }
        try {
            test(dir, fs, listOf(device, MissingBooks.Location(BookLocation.of("/net/s1"), "Share", "/net/s1")))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** The walk leaves hidden folders out, so a book there is asked for by its path alone, last. */
    @Test
    fun aShareGoingAwayAfterItsWalkMakesNoneOfItsBooksMissing() = onShare { dir, fs, locations ->
        File(dir, "Series").mkdirs()
        File(dir, "Series/a.cbz").writeBytes(ByteArray(900) { 3 })
        File(dir, ".kept").mkdirs()
        File(dir, ".kept/b.cbz").writeBytes(ByteArray(800) { 4 })
        library.setRead(BookRef(BookId(0xbeef), "/net/s1/.kept/b.cbz"), true)
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        File(gone.path).delete()
        fs.step = { what, done -> if (!done && what.startsWith("stat .kept")) fs.offline = true }

        val result = MissingBooks(library, locations).run()!!

        assertTrue("the share went away", fs.offline)
        assertEquals(listOf("Share"), result.skipped)
        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertFalse(result.ticked(result.missing.single()))
    }

    @Test
    fun aBookThatMayBeTheFileItsShareDidNotSendIsLeftUnticked() = onShare { dir, fs, locations ->
        val was = File(dir, "A/tale.cbz").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(900) { (it * 3).toByte() }) }
        val moved = BookRef(BookIds.of(Remotes.file("/net/s1/A/tale.cbz")), "/net/s1/A/tale.cbz")
        library.setRead(moved, true)
        // Renamed there by something else.
        assertTrue(was.renameTo(File(dir, "A/tale 1.cbz")))
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        File(gone.path).delete()
        fs.step = { what, done -> if (!done && what.startsWith("open ")) fs.offline = true }

        val result = MissingBooks(library, locations).run()!!

        assertTrue("the share went away", fs.offline)
        assertEquals(mapOf(gone.id to true, moved.id to false), result.missing.associate { it.id to result.ticked(it) })
        assertEquals(MissingBooks.Why.ELSEWHERE, result.missing.single { it.id == moved.id }.why)
        fs.offline = false
        fs.step = { _, _ -> }
        Remotes.retry("s1")
        assertEquals(listOf(gone.id), MissingBooks(library, locations).run()!!.missing.map { it.id })
        assertEquals("/net/s1/A/tale 1.cbz", library.pathOf(moved.id))
    }

    /** Renamed or deleted by something else, a folder's listing from before still names its books. */
    @Test
    fun aBookOfAShareFolderRenamedOrDeletedSinceItWasListedIsNotTakenToBeThere() = onShare { dir, fs, locations ->
        File(dir, "Other").mkdirs()
        File(dir, "Other/c.cbz").writeBytes(ByteArray(700) { 1 })
        File(dir, "Series").mkdirs()
        File(dir, "Series/a.cbz").writeBytes(ByteArray(900) { (it * 3).toByte() })
        val book = BookRef(BookIds.of(Remotes.list("/net/s1/Series").single()), "/net/s1/Series/a.cbz")
        library.setRead(book, true)

        assertTrue(File(dir, "Series").renameTo(File(dir, "Series 2")))
        assertTrue(MissingBooks(library, locations).run()!!.missing.isEmpty())
        assertEquals("/net/s1/Series 2/a.cbz", library.pathOf(book.id))

        Remotes.list("/net/s1/Series 2")
        assertEquals(0, fs.openFiles.get())
        assertTrue(File(dir, "Series 2").deleteRecursively())
        val result = MissingBooks(library, locations).run()!!
        assertEquals(listOf(book.id), result.missing.map { it.id })
        assertTrue(result.ticked(result.missing.single()))
    }

    @Test
    fun aShareGoingAwayWhileABookIsReadWhereItWasIsNamedNotReached() = onShare { dir, fs, locations ->
        File(dir, ".kept").mkdirs()
        File(dir, ".kept/b.cbz").writeBytes(ByteArray(800) { 4 })
        library.setRead(BookRef(BookId(0xbeef), "/net/s1/.kept/b.cbz"), true)
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        File(gone.path).delete()
        fs.step = { what, done -> if (!done && what.startsWith("open .kept")) fs.offline = true }

        val result = MissingBooks(library, locations).run()!!

        assertTrue("the share went away", fs.offline)
        assertEquals(listOf("Share"), result.skipped)
        assertEquals(listOf(gone.id), result.missing.map { it.id })
        assertFalse(result.ticked(result.missing.single()))
    }

    @Test
    fun aFileThatCannotBeReadWhereABookWasIsNotTakenForAnother() = onShare { dir, fs, locations ->
        File(dir, ".kept").mkdirs()
        File(dir, ".kept/b.cbz").writeBytes(ByteArray(800) { 4 })
        library.setRead(BookRef(BookId(0xbeef), "/net/s1/.kept/b.cbz"), true)
        fs.step = { what, done -> if (!done && what.startsWith("open .kept")) throw IOException("Refused") }

        val result = MissingBooks(library, locations).run()!!

        assertTrue(result.complete)
        assertEquals(MissingBooks.Why.UNREAD, result.missing.single().why)
        assertFalse(result.ticked(result.missing.single()))
        fun again() = MissingBooks(library, locations).again(result.missing).missing.single().why
        assertEquals(MissingBooks.Why.UNREAD, again())
        assertTrue(File(dir, ".kept/b.cbz").delete())
        assertEquals("no file is at its path now", MissingBooks.Why.ELSEWHERE, again())
    }

    /** What a second look says of [books]: those still missing, and those of them just as they were listed. */
    private fun lookAgain(books: List<MissingBooks.Missing>, locations: List<MissingBooks.Location> = listOf(device)): Pair<MissingBooks.Again, List<BookId>> =
        MissingBooks(library, locations).again(books).let { again -> again to again.missing.filter { it in books }.map { it.id } }

    @Test
    fun aSecondLookTellsWhichBooksAreStillMissingAsTheyWere() {
        val gone = keep(File(shelf, "gone.cbz"), 500, 7)
        val back = keep(File(shelf, "back.cbz"), 600, 11)
        val moved = keep(File(shelf, "moved.cbz"), 700, 13)
        val other = keep(File(shelf, "other.cbz"), 800, 17)
        val marked = keep(File(shelf, "marked.cbz"), 900, 19)
        val dropped = keep(File(shelf, "dropped.cbz"), 1000, 23)
        val all = listOf(gone, back, moved, other, marked, dropped)
        val bytes = all.associate { it.id to File(it.path).readBytes() }
        for (b in all) assertTrue(File(b.path).delete())
        val unknown = BookId(0xf00d)
        library.setRead(BookRef(unknown, File(shelf, "x.cbz").path), true)
        val listed = MissingBooks(library, listOf(device)).run()!!.missing.map { if (it.id == unknown) it.copy(why = MissingBooks.Why.UNKNOWN) else it }
        assertEquals(all.map { it.id }.toSet() + unknown, listed.map { it.id }.toSet())

        File(back.path).writeBytes(bytes.getValue(back.id))
        val to = File(shelf, "New/moved.cbz").apply { parentFile!!.mkdirs(); writeBytes(bytes.getValue(moved.id)) }
        library.seen(BookRef(moved.id, to.path))
        File(other.path).writeBytes(ByteArray(50) { 1 })
        library.setFavorite(marked, true)
        library.forgetBooks(setOf(dropped.id))

        val (again, same) = lookAgain(listed)

        assertTrue(again.skipped.isEmpty())
        assertEquals(setOf(gone.id, unknown), same.toSet())
        assertEquals(setOf(gone.id, unknown, other.id, marked.id), again.missing.map { it.id }.toSet())
        assertEquals(MissingBooks.Why.CHANGED, again.missing.single { it.id == other.id }.why)
        assertTrue(again.missing.single { it.id == marked.id }.kept.favorite)
    }

    @Test
    fun aShareIsAskedForAFolderGoneOnceNotForEachOfItsBooks() = onShare { dir, fs, locations ->
        for (folder in listOf("Series", "Gone")) for (i in 1..50) library.setRead(BookRef(BookId(folder.length * 1000L + i), "/net/s1/$folder/$i.cbz"), true)
        File(dir, "Series").mkdirs()
        val stats = fs.stats
        val listed = MissingBooks(library, locations).run()!!.missing
        assertEquals(100, listed.size)
        assertEquals("the folder gone, and each book of the other", 51, fs.stats - stats)
        assertEquals("the top and one folder", 2, fs.lists)

        // Put back since, it is found though its folder was listed before.
        val before = fs.stats
        File(dir, "Series/7.cbz").writeBytes(ByteArray(900) { 1 })
        val again = lookAgain(listed, locations).first.missing
        assertEquals(MissingBooks.Why.CHANGED, again.single { it.seen!!.path == "/net/s1/Series/7.cbz" }.why)
        assertEquals(99, again.count { it.why == MissingBooks.Why.GONE })
        assertEquals("nothing listed again", 2, fs.lists)
        assertTrue("${fs.stats - before} asked for", fs.stats - before in 52..54)
    }

    /** As Windows with access-based enumeration: what the user may not read is not listed, and refused when asked for. */
    @Test
    fun aBookItsShareLeavesOutOfListingsButWillNotTellOfIsNotMissing() = onShare { dir, fs, _ ->
        val share = MissingBooks.Location(BookLocation.of("/net/s1"), "Share", "/net/s1")
        val locked = { path: String -> path.startsWith("Private") || path.contains("locked") }
        val hiding = object : RemoteFs by fs {
            override fun list(path: String, unread: (name: String) -> Unit) =
                fs.list(path, unread).filterNot { locked("$path/${it.name}".trimStart('/')) }
            override fun stat(path: String) = if (locked(path)) throw RemoteException(RemoteException.Reason.DENIED) else fs.stat(path)
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { hiding }
        File(dir, "Series").mkdirs()
        File(dir, "Series/other.cbz").writeBytes(ByteArray(900) { 1 })
        val paths = listOf("Private/1.cbz", "Series/locked.cbz") + (1..10).map { "Series/locked $it.cbz" } + (1..10).map { "Private/In/$it.cbz" }
        for ((i, path) in paths.withIndex()) {
            val book = BookId(0x900L + i)
            library.setRead(BookRef(book, "/net/s1/$path"), true)
            val found = MissingBooks(library, listOf(share)).run()!!
            assertEquals(path, emptyList<BookId>() to listOf("Share"), found.missing.map { it.id } to found.skipped)
        }
        val listed = paths.indices.map { i -> MissingBooks.Missing(BookId(0x900L + i), library.seenAt()[BookId(0x900L + i)], Library.Kept(read = true)) }
        val again = lookAgain(listed, listOf(share)).first
        assertEquals(emptyList<BookId>() to listOf("Share"), again.missing.map { it.id } to again.skipped)
    }

    @Test
    fun aSecondLookAsksTheShareAnewAndNamesOneNotReached() = onShare { dir, fs, locations ->
        val bytes = ByteArray(900) { (it * 3).toByte() }
        File(dir, "Other").mkdirs()
        File(dir, "Other/c.cbz").writeBytes(ByteArray(700) { 1 })
        val file = File(dir, "Series/a.cbz").apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        val book = BookRef(BookIds.of(Remotes.file("/net/s1/Series/a.cbz")), "/net/s1/Series/a.cbz")
        library.setRead(book, true)
        assertTrue(file.delete())
        val listed = MissingBooks(library, locations).run()!!.missing
        assertEquals(listOf(book.id), listed.map { it.id })
        assertEquals(listOf(book.id), lookAgain(listed, locations).second)

        file.writeBytes(bytes)
        assertTrue(lookAgain(listed, locations).first.missing.isEmpty())

        fs.offline = true
        val away = lookAgain(listed, locations).first
        assertTrue(away.missing.isEmpty())
        assertEquals(listOf("Share"), away.skipped)
    }

    /** A server lists the folder of a drive it has not mounted as an empty one. */
    @Test
    fun booksOfAShareThatHoldsNoneAnyMoreAreLeftUnticked() {
        val dir = tmp.newFolder("nas")
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(dir) }
        try {
            library.setRead(BookRef(BookId(0xbeef), "/net/s1/Series/a.cbz"), true)
            val gone = keep(File(shelf, "gone.cbz"), 500, 7)
            File(gone.path).delete()
            val locations = listOf(device, MissingBooks.Location(BookLocation.of("/net/s1"), "Share", "/net/s1"))
            fun ticked() = MissingBooks(library, locations).run()!!.let { r -> r.missing.associate { it.id to r.ticked(it) } }
            assertEquals(mapOf(gone.id to true, BookId(0xbeef) to false), ticked())
            // Another book there: the share is as it was, and the first one gone.
            File(dir, "Series").mkdirs()
            File(dir, "Series/b.cbz").writeBytes(ByteArray(900) { 3 })
            Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(dir) }
            assertEquals(mapOf(gone.id to true, BookId(0xbeef) to true), ticked())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }
}
