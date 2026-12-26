package minty.emanata.files

import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeRemoteFs.Change
import minty.emanata.net.FakeSmbFiles
import minty.emanata.net.FakeSmbServer
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.SmbFs
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import kotlin.random.Random

/** Books uploaded beside or over others on a share: checked first, whole at every step, leftovers put right. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareUploadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var share: File
    private lateinit var fake: FakeRemoteFs
    private lateinit var journalDir: File
    private lateinit var journal: UploadJournal
    private lateinit var local: File

    /** Milliseconds, moved on by waits. */
    private var clock = START

    private val old = Random(1).nextBytes(5_000)
    private val new = Random(2).nextBytes(7_000)
    private val own = Random(3).nextBytes(300)

    @Before
    fun setUp() {
        local = tmp.newFile("made.cbz").apply { writeBytes(new) }
        fresh()
    }

    @After
    fun tearDown() {
        ShareUpload.stopped()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** A share holding a book and the user's own `~` file, nothing journaled. */
    private fun fresh() {
        ShareUpload.stopped()
        clock = START
        share = tmp.newFolder()
        File(share, "Shelf").mkdirs()
        File(share, "Shelf/Book.cbz").writeBytes(old)
        File(share, "Shelf/~Own.cbz").writeBytes(own)
        journalDir = tmp.newFolder()
        journal = UploadJournal(journalDir)
        fake = FakeRemoteFs(share)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        Remotes.clock = { clock }
    }

    private fun upload(alive: () -> Boolean = { true }, progress: (Long, Long) -> Unit = { _, _ -> }, spaceOf: (String) -> FileSpace = FileSpaces::of) =
        ShareUpload(journal, spaceOf, alive, progress, pause = { clock += it }, now = { clock })

    private fun names() = File(share, "Shelf").list()!!.sorted()

    private fun bytes(name: String) = File(share, "Shelf/$name").readBytes()

    private fun original() = Remotes.stat("$SHELF/Book.cbz")!!.let { ShareUpload.Original(it.size, it.modified) }

    private fun recover(names: Collection<String>? = names()) = ShareUpload.recover(journal, ShareSpace("s1"), SHELF, names, clock)

    @Test
    fun uploadsUnderAHiddenNameThenNamesTheBook() {
        val heard = ArrayList<Pair<Long, Long>>()
        val upload = upload(progress = { d, t -> heard += d to t })
        assertTrue(upload.check(SHELF, "New.cbz", 7_000))
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        val staged = upload.stage(local, SHELF, "New.cbz")
        assertEquals("$SHELF/~New.cbz", staged.path)
        assertEquals(listOf("Book.cbz", "~New.cbz", "~Own.cbz"), names())
        // Written, then read back.
        assertEquals(14_000L to 14_000L, heard.last())
        assertEquals("$SHELF/New.cbz", staged.commit())
        assertEquals(listOf("Book.cbz", "New.cbz", "~Own.cbz"), names())
        assertArrayEquals(new, bytes("New.cbz"))
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun takesThePlaceOfTheBookItWasMadeFrom() {
        val upload = upload()
        val over = original()
        upload.check(SHELF, "Book.cbz", 7_000)
        assertEquals("$SHELF/Book.cbz", upload.stage(local, SHELF, "Book.cbz").commit(over))
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertArrayEquals(new, bytes("Book.cbz"))
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun aBookChangedMeanwhileIsKept() {
        val upload = upload()
        val over = original()
        val staged = upload.stage(local, SHELF, "Book.cbz")
        File(share, "Shelf/Book.cbz").setLastModified(1_000_000_000_000L)
        val e = assertThrows(FileProblem::class.java) { staged.commit(over) }
        assertEquals(FileProblem.Kind.ALTERED, e.kind)
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertArrayEquals(old, bytes("Book.cbz"))
        assertTrue(journal.entries().isEmpty())
    }

    /** Another book put there after the check, just before the old one is set aside. */
    @Test
    fun aBookPutThereAtTheLastMomentGoesBack() {
        val upload = upload()
        val over = original()
        val staged = upload.stage(local, SHELF, "Book.cbz")
        val other = Random(9).nextBytes(400)
        fake.step = { what, done -> if (what.startsWith("rename Shelf/Book.cbz") && !done) File(share, "Shelf/Book.cbz").writeBytes(other) }
        assertThrows(FileProblem::class.java) { staged.commit(over) }
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertArrayEquals(other, bytes("Book.cbz"))
    }

    /** The same, by a book of the very same size. */
    @Test
    fun aBookOfTheSameSizePutThereAtTheLastMomentGoesBack() {
        val other = Random(9).nextBytes(old.size)
        for (crc in listOf(null, crcOf(old))) {
            fresh()
            val staged = upload().stage(local, SHELF, "Book.cbz")
            val over = original().copy(crc = crc)
            fake.step = { what, done ->
                if (what.startsWith("rename Shelf/Book.cbz") && !done) File(share, "Shelf/Book.cbz").apply { writeBytes(other); setLastModified(1_700_000_000_000L) }
            }
            val e = assertThrows(FileProblem::class.java) { staged.commit(over) }
            assertEquals(FileProblem.Kind.ALTERED, e.kind)
            assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
            assertArrayEquals(other, bytes("Book.cbz"))
            assertTrue(journal.entries().isEmpty())
        }
    }

    /** The book is told by its bytes where a rename changes its time. */
    @Test
    fun aServerGivingRenamedFilesANewTimeStillHasItsBooksReplaced() {
        val staged = upload().stage(local, SHELF, "Book.cbz")
        val over = original().copy(crc = crcOf(old))
        fake.step = { what, done -> if (what.startsWith("rename") && done) File(share, what.substringAfterLast(" ").let { if ("Shelf/" in it) it else "Shelf/$it" }).setLastModified(1_700_000_000_000L) }
        assertEquals("$SHELF/Book.cbz", staged.commit(over))
        assertArrayEquals(new, bytes("Book.cbz"))
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
    }

    private fun crcOf(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

    /** Another device takes the book's name between the two renames: both that file and the book stay, to be seen. */
    @Test
    fun aNameTakenBetweenTheRenamesKeepsBothBooks() {
        val upload = upload()
        val over = original()
        val staged = upload.stage(local, SHELF, "Book.cbz")
        val other = Random(9).nextBytes(400)
        fake.step = { what, done -> if (what.startsWith("rename Shelf/~Book.cbz") && !done) File(share, "Shelf/Book.cbz").writeBytes(other) }
        assertThrows(ChangeRefused::class.java) { staged.commit(over) }
        assertEquals(listOf("Book (2).cbz", "Book.cbz", "~Own.cbz"), names())
        assertArrayEquals(old, bytes("Book (2).cbz"))
        assertArrayEquals(other, bytes("Book.cbz"))
    }

    @Test
    fun aTakenNameKeepsTheUploadForAnother() {
        val upload = upload()
        val staged = upload.stage(local, SHELF, "Book.cbz")
        assertThrows(FileWork.NameTaken::class.java) { staged.commit() }
        assertArrayEquals(old, bytes("Book.cbz"))
        assertEquals("$SHELF/Book (2).cbz", staged.commit(name = "Book (2).cbz"))
        assertEquals(listOf("Book (2).cbz", "Book.cbz", "~Own.cbz"), names())
    }

    @Test
    fun aHiddenNameTheUserHasIsLeftAlone() {
        val staged = upload().stage(local, SHELF, "Own.cbz")
        assertEquals("$SHELF/~Own (2).cbz", staged.path)
        staged.discard()
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertArrayEquals(own, bytes("~Own.cbz"))
        assertTrue(journal.entries().isEmpty())
    }

    /** The name is found free, then taken by another device before the file is made. */
    @Test
    fun aHiddenNameTakenMeanwhileIsLeftAlone() {
        var taken = false
        fake.step = { what, done ->
            if (!taken && !done && what == "create Shelf/~New.cbz") {
                taken = true
                File(share, "Shelf/~New.cbz").writeBytes(own)
            }
        }
        val staged = upload().stage(local, SHELF, "New.cbz")
        assertEquals("$SHELF/~New (2).cbz", staged.path)
        staged.commit()
        assertEquals(listOf("Book.cbz", "New.cbz", "~New.cbz", "~Own.cbz"), names())
        assertArrayEquals(own, bytes("~New.cbz"))
    }

    @Test
    fun anUploadStoredWrongIsDeleted() {
        // One byte wrong, the size right.
        val flipping = object : FileSpace by ShareSpace("s1") {
            override fun create(path: String, input: InputStream, length: Long, modified: Long) {
                val b = input.readBytes()
                b[4_000] = (b[4_000] + 1).toByte()
                Remotes.create(path, b.inputStream(), length)
            }
        }
        val e = assertThrows(FileProblem::class.java) { upload(spaceOf = { flipping }).stage(local, SHELF, "New.cbz") }
        assertEquals(FileProblem.Kind.DIFFERS, e.kind)
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun cancelingDeletesTheUpload() {
        var alive = true
        assertThrows(CancellationException::class.java) {
            upload(alive = { alive }, progress = { d, _ -> if (d > 7_000) alive = false }).stage(local, SHELF, "New.cbz")
        }
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun anUploadCutOffByTheNetworkGoesOnceTheFolderIsListedAgain() {
        fake.dropWritesAfter = 3_000
        assertThrows(RemoteException::class.java) { upload().stage(local, SHELF, "New.cbz") }
        assertEquals(listOf("Book.cbz", "~New.cbz", "~Own.cbz"), names())
        assertEquals("$SHELF/~New.cbz", journal.entries().single().part)
        // Still away: kept for later.
        assertFalse(recover())
        assertEquals(1, journal.entries().size)
        fake.offline = false
        clock += Remotes.QUIET_MS
        assertTrue(recover())
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
    }

    /** Some servers say nothing is there, then store what they got of an upload whose connection dropped: canceled, or lost. */
    @Test
    fun anUploadStoredOnlyAfterItsConnectionDroppedGoesOnceTheFolderIsListedAgain() {
        for (canceled in listOf(true, false)) FakeDavServer(share).use { server ->
            server.drop = { if (it.method == "PUT") FakeDavServer.Drop.BEFORE else FakeDavServer.Drop.NONE }
            Remotes.serve(listOf(server.share("s1"))) { DavFs(it) }
            Remotes.clock = { clock }
            var alive = true
            val e = runCatching { upload(alive = { alive }, progress = { d, _ -> if (canceled && d > 0) alive = false }).stage(local, SHELF, "New.cbz") }.exceptionOrNull()
            assertTrue("$e", if (canceled) e is CancellationException else e is RemoteException)
            assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
            clock += Remotes.QUIET_MS
            assertFalse(recover())
            File(share, "Shelf/~New.cbz").writeBytes(new.copyOf(3_000))
            assertTrue("canceled $canceled", recover())
            assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
            assertArrayEquals(own, bytes("~Own.cbz"))
            assertTrue(journal.entries().isEmpty())
        }
    }

    /** The server answered: nothing of the upload comes later. */
    @Test
    fun anUploadTheServerTurnedDownIsForgotten() {
        for (code in listOf(403, 404, 500, 507)) FakeDavServer(share).use { server ->
            server.changeAnswer = code
            Remotes.serve(listOf(server.share("s1"))) { DavFs(it) }
            assertThrows(IOException::class.java) { upload().stage(local, SHELF, "New.cbz") }
            assertTrue("$code", journal.entries().isEmpty())
        }
    }

    @Test
    fun anUploadUnderWayIsNotPutRight() {
        val staged = upload().stage(local, SHELF, "New.cbz")
        assertFalse(recover())
        assertEquals("$SHELF/New.cbz", staged.commit())
    }

    /** Left from an earlier try, never made: the same book's upload now is not taken for it. */
    @Test
    fun anUploadUnderTheNameOfAnOldEntryIsNotPutRight() {
        upload().stage(local, SHELF, "New.cbz")
        ShareUpload.stopped()
        File(share, "Shelf/~New.cbz").delete()
        val staged = upload().stage(local, SHELF, "New.cbz")
        assertEquals(2, journal.entries().size)
        assertFalse(recover())
        staged.commit()
        assertArrayEquals(new, bytes("New.cbz"))
    }

    /** What has an upload's name by now is another file: the user's, or another device's. */
    @Test
    fun aLeftoverWhoseNameAnotherFileTookIsLeftAlone() {
        upload().stage(local, SHELF, "New.cbz")
        ShareUpload.stopped()
        File(share, "Shelf/~New.cbz").writeBytes(own)
        recover()
        assertArrayEquals(own, bytes("~New.cbz"))
        assertTrue(journal.entries().isEmpty())
    }

    /** A disk not mounted lists as an empty folder: nothing is forgotten for a while. */
    @Test
    fun aLeftoverNotFoundIsRememberedForAWhile() {
        upload().stage(local, SHELF, "New.cbz")
        ShareUpload.stopped()
        assertFalse(recover(emptyList()))
        assertEquals(1, journal.entries().size)
        clock += ShareUpload.FORGET_MS + 1
        assertFalse(recover(emptyList()))
        assertTrue(journal.entries().isEmpty())
    }

    /** Its folder was moved or deleted since, on a computer say: gone when another folder is listed, after a while. */
    @Test
    fun aLeftoverWhoseFolderWentIsForgottenAfterAWhile() {
        File(share, "Gone").mkdirs()
        File(share, "Quiet").mkdirs()
        for (dir in listOf("/net/s1/Gone", "/net/s1/Quiet")) upload().stage(local, dir, "New.cbz")
        val (gone, quiet) = journal.entries().sortedBy { it.part }
        // Another share, without such a folder.
        val second = FakeRemoteFs(tmp.newFolder())
        Remotes.serve(listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2", "Share B"))) { if (it.id == "s2") second else fake }
        val other = quiet.copy(id = "other", part = "/net/s2/Gone/~New.cbz").also(journal::put)
        ShareUpload.stopped()
        File(share, "Gone").deleteRecursively()
        assertFalse(recover())
        assertEquals("not old yet", 3, journal.entries().size)
        clock += ShareUpload.FORGET_MS + 1
        fake.offline = true
        assertFalse(recover())
        assertEquals("the share does not tell", 3, journal.entries().size)
        // The app runs anew, its share back.
        fake.offline = false
        Remotes.retry("s1")
        ShareUpload.stopped()
        assertFalse(recover())
        assertEquals(setOf(quiet.id, other.id), journal.entries().map { it.id }.toSet())
        assertFalse(gone.id in journal.entries().map { it.id })
        assertEquals("another share is not asked", 0, second.tries)
        // What is there still waits for its own folder, and is asked about once.
        val asked = ArrayList<String>()
        fake.step = { what, _ -> asked += what }
        assertFalse(recover())
        assertEquals(emptyList<String>(), asked)
        assertArrayEquals(new, File(share, "Quiet/~New.cbz").readBytes())
        assertTrue(ShareUpload.recover(journal, ShareSpace("s1"), "/net/s1/Quiet", listOf("~New.cbz"), clock))
        assertEquals(emptyList<String>(), File(share, "Quiet").list()!!.toList())
        assertEquals(listOf("other"), journal.entries().map { it.id })
    }

    /** Its disk away for long, other folders listed meanwhile: a book set aside is put right once its folder is there again. */
    @Test
    fun aBookSetAsideInAFolderLongAwayIsPutRightOnceItIsBack() {
        val away = File(share.parentFile, "away")
        var at = 0
        var aside = 0
        while (true) {
            fresh()
            File(share, "Other").mkdirs()
            val over = original()
            if (!stoppedAt(at++, done = true) { upload().stage(local, SHELF, "Book.cbz").commit(over) }) break
            if (journal.entries().none { it.aside != null }) continue
            aside++
            assertTrue(File(share, "Shelf").renameTo(away))
            clock += 2 * ShareUpload.FORGET_MS
            assertFalse(ShareUpload.recover(journal, ShareSpace("s1"), "/net/s1/Other", emptyList(), clock))
            assertTrue(away.renameTo(File(share, "Shelf")))
            recover()
            Transfer.sweep(ShareSpace("s1"), SHELF, names(), clock)
            assertEquals("step $at", listOf("Book.cbz", "~Own.cbz"), names())
            assertTrue("step $at", journal.entries().isEmpty())
        }
        assertTrue("$aside", aside > 1)
    }

    @Test
    fun aRefusalIsKnownBeforeAnythingIsUploaded() {
        for (change in listOf(Change.CREATE, Change.RENAME)) {
            fresh()
            fake.refuses[change] = ChangeRefused.Why.READ_ONLY
            val e = assertThrows(ChangeRefused::class.java) { upload().check(SHELF, "New.cbz", 7_000) }
            assertEquals(ChangeRefused.Why.READ_ONLY, e.why)
            assertEquals("$change", listOf("Book.cbz", "~Own.cbz"), names())
            assertTrue(journal.entries().isEmpty())
            // Reading goes on.
            assertEquals(listOf("Shelf"), Remotes.list("/net/s1").map { it.name })
        }
    }

    @Test
    fun aShareWithoutRoomForTheBookIsKnownBeforehand() {
        fake.space = 6_999L to 9_000L
        val e = assertThrows(ChangeRefused::class.java) { upload().check(SHELF, "New.cbz", 7_000) }
        assertEquals(ChangeRefused.Why.FULL, e.why)
        fake.space = 7_000L to 9_000L
        upload().check(SHELF, "New.cbz", 7_000)
        // Not told: tried.
        fake.space = null
        upload().check(SHELF, "New.cbz", 7_000)
    }

    /** The empty file made to try the share cannot go: hidden, deleted once the share lets it, and no book is replaced there. */
    @Test
    fun aShareThatDeletesNothingTakesNewBooksOnly() {
        fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY
        val upload = upload()
        val over = original()
        assertFalse(upload.check(SHELF, "Book.cbz", 7_000))
        assertEquals(listOf("Book.cbz", "~Book (2).cbz", "~Own.cbz"), names())
        assertEquals("$SHELF/~Book (2).cbz", journal.entries().single().part)
        val e = assertThrows(ChangeRefused::class.java) { upload.stage(local, SHELF, "Book.cbz").commit(over) }
        assertEquals(ChangeRefused.Why.NO_DELETE, e.why)
        assertArrayEquals(old, bytes("Book.cbz"))
        upload.stage(local, SHELF, "New.cbz").commit()
        assertArrayEquals(new, bytes("New.cbz"))
        fake.refuses.clear()
        assertTrue(recover())
        assertEquals(listOf("Book.cbz", "New.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
    }

    /** Job after job, each trying the share anew: the one empty file is used again. */
    @Test
    fun aShareThatDeletesNothingKeepsOneEmptyFileOnly() {
        fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY
        for (name in listOf("Book.cbz", "Book.cbz", "Other.cbz", "Book.cbz")) for (replaces in listOf(false, true)) {
            assertFalse(upload().check(SHELF, name, 7_000, replaces))
            assertEquals(1, journal.entries().size)
            assertEquals(3, names().size)
            assertTrue(Transfer.nameOf(journal.entries().single().part) in names())
        }
        assertArrayEquals(old, bytes("Book.cbz"))
        assertArrayEquals(own, bytes("~Own.cbz"))
        // Turned read-only since, it says so.
        fake.refuses[Change.RENAME] = ChangeRefused.Why.READ_ONLY
        assertThrows(ChangeRefused::class.java) { upload().check(SHELF, "Book.cbz", 7_000) }
        assertEquals(3, names().size)
        fake.refuses.clear()
        assertTrue(upload().check(SHELF, "Book.cbz", 7_000))
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
    }

    /** A user's file by the empty one's name is never renamed. */
    @Test
    fun aFileInTheEmptyOnesPlaceIsLeftAlone() {
        fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY
        upload().check(SHELF, "Book.cbz", 7_000)
        val left = Transfer.nameOf(journal.entries().single().part)
        File(share, "Shelf/$left").writeBytes(own)
        upload().check(SHELF, "Book.cbz", 7_000)
        assertArrayEquals(own, bytes(left))
    }

    /** What sets a book aside needs a longer name than the book has: tried first, for every longer book. */
    @Test
    fun aNameTooLongToSetTheBookAsideIsKnownBeforehand() {
        fake.nameBytes = 200
        val upload = upload()
        val made = ArrayList<String>()
        fake.step = { what, done -> if (done && what.startsWith("create")) made += what }
        assertTrue(upload.check(SHELF, "あ".repeat(57) + ".cbz", 7_000, replaces = true))
        assertTrue(upload.check(SHELF, "Book.cbz", 7_000, replaces = true))
        assertEquals("a shorter name is not tried", 1, made.size)
        assertThrows(IOException::class.java) { upload.check(SHELF, "あ".repeat(58) + ".cbz", 7_000, replaces = true) }
        assertEquals(2, made.size)
        // Beside the book it fits.
        assertTrue(upload.check(SHELF, "あ".repeat(58) + ".cbz", 7_000))
        assertEquals(listOf("Book.cbz", "~Own.cbz"), names())
        assertTrue(journal.entries().isEmpty())
        // As long as the name it is then set aside under.
        val name = "あ".repeat(57) + ".cbz"
        File(share, "Shelf/$name").writeBytes(old)
        val over = Remotes.stat("$SHELF/$name")!!.let { ShareUpload.Original(it.size, it.modified) }
        upload.stage(local, SHELF, name).commit(over)
        assertArrayEquals(new, bytes(name))
    }

    /** Cut short, the name it is set aside under fits. */
    @Test
    fun aBookNamedAlmostAsLongAsNamesMayBeIsReplaced() {
        fake.nameBytes = 255
        val name = "あ".repeat(83) + ".cbz"
        File(share, "Shelf/$name").writeBytes(old)
        val over = Remotes.stat("$SHELF/$name")!!.let { ShareUpload.Original(it.size, it.modified) }
        val upload = upload()
        assertTrue(upload.check(SHELF, name, 7_000, replaces = true))
        upload.stage(local, SHELF, name).commit(over)
        assertArrayEquals(new, bytes(name))
        assertEquals(setOf("Book.cbz", "~Own.cbz", name), names().toSet())
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun aFolderIsTriedOnce() {
        val upload = upload()
        val made = ArrayList<String>()
        fake.step = { what, done -> if (done && what.startsWith("create")) made += what }
        upload.check(SHELF, "A.cbz", 10)
        upload.check(SHELF, "B.cbz", 10)
        assertEquals(1, made.size)
    }

    /** As the app stopping: nothing after it runs. */
    private class Stopped : Error()

    /**
     * Runs [block], the app stopping at step [at] of the share, before it or, for those that change
     * it, once it was made ([done]); false when [block] ended first. The journal is as it was at that moment.
     */
    private fun stoppedAt(at: Int, done: Boolean, block: () -> Unit): Boolean {
        var n = 0
        var dead = false
        val kept = tmp.newFolder()
        fake.step = { what, after ->
            if (dead) throw Stopped()
            if (after == done && (!done || FakeRemoteFs.changes(what)) && n++ == at) {
                dead = true
                journalDir.copyRecursively(kept, overwrite = true)
                throw Stopped()
            }
        }
        try {
            block()
        } catch (e: Stopped) {
            // The app is gone.
        }
        fake.step = { _, _ -> }
        ShareUpload.stopped()
        if (!dead) return false
        journalDir.listFiles()!!.forEach { it.delete() }
        kept.copyRecursively(journalDir, overwrite = true)
        return true
    }

    /** Fails unless the old or the new book is whole on the share, under any name. */
    private fun assertOneWhole(where: String) {
        val all = File(share, "Shelf").listFiles()!!.map { it.readBytes() }
        assertTrue(where, all.any { it.contentEquals(old) || it.contentEquals(new) })
    }

    private fun assertPutRight(where: String, names: List<String> = listOf("Book.cbz", "~Own.cbz")) {
        assertEquals(where, names, names())
        val book = bytes("Book.cbz")
        assertTrue(where, book.contentEquals(old) || book.contentEquals(new))
        assertArrayEquals(where, own, bytes("~Own.cbz"))
        // What was journaled but never made is forgotten in time.
        ShareUpload.recover(journal, ShareSpace("s1"), SHELF, names(), clock + ShareUpload.FORGET_MS + 1)
        assertTrue(where, journal.entries().isEmpty())
    }

    /** All a stop leaves for [recover]: the shelf's files and the journal's entries, their file names (random) aside. */
    private fun left(): List<String> =
        File(share, "Shelf").listFiles()!!.map { "${it.name} ${crcOf(it.readBytes())}" }.sorted() + journalDir.listFiles()!!.map { it.readText() }.sorted()

    /**
     * Each stop is put right; what putting it right does when stopped in turn is tried once for
     * each different state left, as it depends on nothing else: steps that only read leave the
     * state of the one before.
     */
    @Test
    fun stoppingAtAnyStepOfReplacingLeavesOneWholeBook() {
        var stops = 0
        val states = HashSet<List<String>>()
        for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val replace = {
                    val upload = upload()
                    val over = original()
                    upload.check(SHELF, "Book.cbz", 7_000)
                    upload.stage(local, SHELF, "Book.cbz").commit(over)
                    Unit
                }
                if (!stoppedAt(at, done, replace)) break
                stops++
                val where = "step $at, done $done"
                assertOneWhole(where)
                if (!states.add(left())) {
                    recover()
                    assertPutRight(where)
                    at++
                    continue
                }
                // Stopped again at each step of putting it right.
                val shelf = tmp.newFolder().also { File(share, "Shelf").copyRecursively(it, overwrite = true) }
                val entries = tmp.newFolder().also { journalDir.copyRecursively(it, overwrite = true) }
                for (again in listOf(false, true)) {
                    var step = 0
                    while (true) {
                        File(share, "Shelf").apply { listFiles()!!.forEach { it.delete() } }.also { shelf.copyRecursively(it, overwrite = true) }
                        journalDir.apply { listFiles()!!.forEach { it.delete() } }.also { entries.copyRecursively(it, overwrite = true) }
                        if (!stoppedAt(step, again) { recover() }) break
                        assertOneWhole("$where, then $step, done $again")
                        recover()
                        assertPutRight("$where, then $step, done $again")
                        step++
                    }
                }
                assertPutRight(where)
                at++
            }
            // The run no stop reached ended with the new book.
            assertArrayEquals(new, bytes("Book.cbz"))
        }
        assertTrue("$stops steps, ${states.size} states", stops > 25 && states.size >= 10)
    }

    /** The app's data was cleared, or the device is gone for good: any device puts the book back. */
    @Test
    fun withoutTheJournalTheOldBookIsStillPutBack() {
        for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val over = original()
                val staged = upload().stage(local, SHELF, "Book.cbz")
                if (!stoppedAt(at, done) { staged.commit(over) }) break
                journalDir.listFiles()!!.forEach { it.delete() }
                val names = names()
                if (names.any(Transfer::isSideName)) Transfer.sweep(ShareSpace("s1"), SHELF, names, clock + Transfer.SWEEP_AGE_MS)
                assertTrue("step $at, done $done: ${names()}", "Book.cbz" in names())
                val book = bytes("Book.cbz")
                assertTrue(book.contentEquals(old) || book.contentEquals(new))
                at++
            }
        }
    }

    @Test
    fun aShareLostAtAnyStepOfReplacingLeavesOneWholeBook() {
        for (done in listOf(false, true)) for (back in listOf(true, false)) {
            var at = 0
            while (true) {
                fresh()
                var n = 0
                var lost = false
                fake.step = { what, after ->
                    if (lost && !back || after == done && (!done || FakeRemoteFs.changes(what)) && n++ == at) {
                        lost = true
                        throw RemoteException(RemoteException.Reason.UNREACHABLE)
                    }
                }
                val result = runCatching {
                    val upload = upload()
                    val over = original()
                    upload.check(SHELF, "Book.cbz", 7_000)
                    upload.stage(local, SHELF, "Book.cbz").commit(over)
                }
                if (!lost) break
                val where = "step $at, done $done, back $back"
                assertOneWhole(where)
                // Said to be done: it is.
                if (result.isSuccess) assertArrayEquals(where, new, bytes("Book.cbz"))
                // The share back at once: put right at once.
                if (back) {
                    assertPutRight(where)
                    assertEquals(where, result.isSuccess, bytes("Book.cbz").contentEquals(new))
                }
                fake.step = { _, _ -> }
                clock += Remotes.QUIET_MS
                recover()
                assertPutRight(where)
                at++
            }
        }
    }

    /**
     * Serves [share] as [serve] does, which asks for each request, told whether it may change a
     * file, if it is lost: before it is carried out, or with [changesOnly] after. A request that
     * only reads, lost after, is to both sides the same as lost before: only those that may
     * change a file are lost so.
     */
    private fun assertOneWholeWhenLostAtAnyRequest(changesOnly: Boolean, serve: (lose: (changes: Boolean) -> Boolean) -> Pair<AutoCloseable, Share>, fsOf: (Share) -> RemoteFs) {
        for (back in listOf(true, false)) {
            var at = 0
            while (true) {
                fresh()
                var lost = false
                var over = false
                var n = 0
                val lose = { changes: Boolean ->
                    val loses = !over && (lost && !back || (changes || !changesOnly) && n++ == at)
                    if (loses) lost = true
                    loses
                }
                val (server, shared) = serve(lose)
                val ended = server.use {
                    Remotes.serve(listOf(shared)) { fsOf(it) }
                    Remotes.clock = { clock }
                    val result = runCatching {
                        val upload = upload()
                        val book = original()
                        upload.check(SHELF, "Book.cbz", 7_000)
                        upload.stage(local, SHELF, "Book.cbz").commit(book)
                    }
                    if (!lost) {
                        result.getOrThrow()
                        return@use true
                    }
                    val where = "request $at, back $back"
                    assertOneWhole(where)
                    if (result.isSuccess) assertArrayEquals(where, new, bytes("Book.cbz"))
                    over = true
                    clock += Remotes.QUIET_MS
                    recover()
                    assertPutRight(where)
                    false
                }
                if (ended) break
                at++
            }
            assertTrue("$at requests", at > if (changesOnly) 5 else 10)
        }
    }

    @Test
    fun aWebDavServerLostAtAnyRequestLeavesOneWholeBook() {
        for (kind in listOf(FakeDavServer.Drop.BEFORE, FakeDavServer.Drop.AFTER)) {
            assertOneWholeWhenLostAtAnyRequest(kind == FakeDavServer.Drop.AFTER, { lose ->
                val server = FakeDavServer(share)
                server.drop = { if (lose(it.method !in setOf("PROPFIND", "GET"))) kind else FakeDavServer.Drop.NONE }
                server to server.share("s1")
            }, { DavFs(it) })
        }
    }

    /** False for the SMB request [label] ([FakeSmbFiles.label]) only when it reads: an open of a file not there may make it. */
    private fun mayChange(label: String): Boolean = when (label.substringBefore(' ')) {
        "read", "stat", "list", "close" -> false
        "open" -> !File(share, label.substringAfter(' ')).exists()
        else -> true
    }

    @Test
    fun anSmbServerLostAtAnyRequestLeavesOneWholeBook() {
        for (kind in listOf(FakeSmbServer.Drop.BEFORE, FakeSmbServer.Drop.AFTER)) {
            assertOneWholeWhenLostAtAnyRequest(kind == FakeSmbServer.Drop.AFTER, { lose ->
                val server = FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(share))
                server.drop = { if (lose(mayChange(it))) kind else FakeSmbServer.Drop.NONE }
                server to Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret")
            }, { SmbFs(it) })
        }
    }

    @Test
    fun anUploadKeepsTheTimeOfTheFileMadeWhereTheShareLetsIt() {
        FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(share)).use { server ->
            Remotes.serve(listOf(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret"))) { SmbFs(it) }
            local.setLastModified(1_600_000_000_000L)
            upload().stage(local, SHELF, "New.cbz").commit()
            assertEquals(1_600_000_000_000L, File(share, "Shelf/New.cbz").lastModified())
        }
    }

    private companion object {
        const val SHELF = "/net/s1/Shelf"
        const val START = 1_800_000_000_000L
    }
}
