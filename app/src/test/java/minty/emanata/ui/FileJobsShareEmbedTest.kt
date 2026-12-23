package minty.emanata.ui

import android.app.Application
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.compact.Compactor
import minty.emanata.compact.InPlaceEmbed
import minty.emanata.compact.OutputMarks
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.OpenBooks
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeRemoteFs.Change
import minty.emanata.net.FakeSmbFiles
import minty.emanata.net.FakeSmbServer
import minty.emanata.net.FakeWeb
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.SmbFs
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.PageSizes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/** "Convert › Embed metadata" for books on a share: each replaced by one with the metadata, or left whole as it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class FileJobsShareEmbedTest : ShareJobsCase() {

    private val pages = (1..3).map { "$it.jpg" to jpeg(it) }

    private val info = "ComicInfo.xml" to "<ComicInfo><Title>Sample</Title></ComicInfo>".toByteArray()

    private val rtl = BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))

    /** A book on the share holding [entries], of a time of its own. */
    private fun book(name: String = "Book.cbz", entries: List<Pair<String, ByteArray>> = pages + info): String {
        on(name).writeBytes(zipBytes(entries))
        on(name).setLastModified(TIME)
        return "$SHELF/$name"
    }

    private fun embed(vararg paths: String, p: FileWork.Progress = Heard(), data: BookMetadata = rtl) =
        jobs.embedInPlace(paths.toList(), paths.associateWith { data }, jobs.look(paths.toList()), p)

    private fun comicInfo(file: File) = ZipFile(file).use { z -> z.getEntry("ComicInfo.xml")?.let { z.getInputStream(it).readBytes().decodeToString() } }.orEmpty()

    /** Fails unless [file] holds the metadata, and every page byte for byte. */
    private fun assertEmbedded(file: File) {
        assertTrue(comicInfo(file), "<Manga>YesAndRightToLeft</Manga>" in comicInfo(file))
        ZipFile(file).use { z -> for ((name, bytes) in pages) assertArrayEquals(bytes, z.getInputStream(z.getEntry(name)).readBytes()) }
    }

    @Test
    fun theBookIsReplacedByOneWithTheMetadataAndItsDataFollows() {
        val path = book()
        assertTrue(OutputMarks.write(on("Book.cbz"), ByteArray(0), listOf(OutputMarks.Operation.COMPACT), BookIds.xxh3))
        on("Book.cbz").setLastModified(TIME)
        val old = keep(path)
        library.setNameCharset(BookRef(old, path), "Shift_JIS")
        val names = pages.map { it.first }
        PageSizes(PageSizes.dirIn(context.cacheDir)).write("id:${old.hex}", names, Array(3) { intArrayOf(100 + it, 150) })
        val facts = BookFacts(3, 2014, DirectionDetection.Detected(ReadingDirection.RTL, DirectionDetection.Source.PUBLISHER))
        BookFactsCache(context).put(old, facts)
        val outcome = embed(path) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(path, outcome.path)
        assertTrue(outcome.gone.isEmpty())
        assertEquals(listOf("Book.cbz"), names())
        assertEmbedded(on("Book.cbz"))
        assertTrue("<Title>Sample</Title>" in comicInfo(on("Book.cbz")))
        val mark = ZipFile(on("Book.cbz")).use { it.comment }
        assertTrue(mark, mark.startsWith("[i: Emanata:compact:v1, Emanata:embed:v1 | "))
        assertEquals("Emanata", OutputMarks.verified(on("Book.cbz"), BookIds.xxh3).compactedBy)
        val now = BookIds.peek(on("Book.cbz"))
        assertNotEquals(old, now)
        assertEquals("known without reading it from the share", now, BookIds.known(Remotes.file(path)))
        assertKeptFor(now, path)
        assertFalse(library.hasData(old))
        // Every page is as it was: its names' charset, sizes and facts follow.
        assertEquals("Shift_JIS", library.nameCharset(now))
        assertArrayEquals(intArrayOf(101, 150), PageSizes(PageSizes.dirIn(context.cacheDir)).read("id:${now.hex}", names)!![1])
        assertEquals(facts, BookFactsCache(context).get(now))
        assertEquals("nothing on the device", emptyList<String>(), converted())
        assertTidy()
    }

    @Test
    fun theDirectionWrittenIsNotedAsTheFilesOwnWhereverTheAppStopped() {
        var noted = 0
        for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val path = book()
                library.setEmbedSeeded(refOf(path), ReadingDirection.LTR)
                keep(path)
                val stopped = stoppedAt(at, done) { embed(path) }
                jobs.recover()
                listed()
                val written = "<Manga>" in comicInfo(on("Book.cbz"))
                assertEquals("step $at, done $done", if (written) ReadingDirection.RTL else ReadingDirection.LTR, library.embeddedDirection(idOf(path)))
                if (!stopped) break
                if (written) noted++
                at++
            }
        }
        assertTrue("$noted stops with the book in place", noted > 0)
    }

    @Test
    fun aCatalogsBookIsRefusedBeforeAnyOfItIsFetched() {
        FakeWeb().use { web ->
            web.text("books.example", "/list/f", "")
            val bytes = zipBytes(pages + info)
            web.file("books.example", "/a.cbz", bytes)
            val catalog = FakeCatalog(web)
            catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "urn:a", web.https("books.example", "/a.cbz").toString(), size = bytes.size.toLong())), Follows.BY_NAME)
            CatalogShare(catalog, tmp.newFolder()).use {
                val path = CatalogShare.path("f", "a.cbz")
                val embedded = embed(path) as FileWork.Outcome.Failed
                assertEquals(ChangeRefused.Why.READ_ONLY, (embedded.error as ChangeRefused).why)
                assertEquals(emptyList<String>(), web.paths("books.example").filter { "a.cbz" in it })
                val back = jobs.rebuild(listOf(path), FileJobs.Rebuild.REPACK, true, false, jobs.look(listOf(path)), Heard(), writeBack = setOf(CatalogShare.ID)) as FileWork.Outcome.Failed
                assertEquals(ChangeRefused.Why.READ_ONLY, (back.error as ChangeRefused).why)
            }
        }
        assertEquals(emptyList<String>(), converted())
        assertTidy()
    }

    /** The second time over a file of the very size and time: what was read of the first is not taken for it. */
    @Test
    fun aBookEmbeddedAgainAtTheSameSizeReadsAsItIsNow() {
        val path = book()
        fun cover() = ArchiveReader.open(Remotes.file(path), "UTF-8")!!.use { r ->
            r.read(r.entries.single { it.path == "ComicInfo.xml" }) { ComicInfo.parse(it.readBytes()).emanata!!.cover }
        }
        assertTrue(embed(path, data = rtl.copy(cover = "1.jpg")) is FileWork.Outcome.Done)
        fake.step = { what, done -> if (done && what.startsWith("rename Shelf/~")) on("Book.cbz").takeIf { it.exists() }?.setLastModified(TIME) }
        on("Book.cbz").setLastModified(TIME)
        BookIds.peek(Remotes.file(path))
        val size = on("Book.cbz").length()
        val first = idOf(path)
        assertEquals("1.jpg", cover())
        assertTrue(embed(path, data = rtl.copy(cover = "2.jpg")) is FileWork.Outcome.Done)
        assertEquals(size, on("Book.cbz").length())
        assertEquals(TIME, on("Book.cbz").lastModified())
        assertEquals("2.jpg", cover())
        assertNotEquals(first, idOf(path))
    }

    /** A share that keeps the time it is told, as SMB does, and another place showing its folder, as another device is. */
    @Test
    fun aBookEmbeddedAgainIsSeenAsChangedElsewhereWhateverItsSize() {
        val shares = listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2"))
        Remotes.serve(shares) {
            object : RemoteFs by fake {
                override fun setModified(path: String, time: Long) {
                    File(share, path).setLastModified(time)
                }
            }
        }
        val path = book()
        fun elsewhere() = Remotes.list("/net/s2/Shelf").single().let { it.length() to BookIds.of(it) }
        val seen = ArrayList<Pair<Long, BookId>>()
        // The last at the size of the second, two writes later.
        for (cover in listOf("1.jpg", "2.jpg", null, "3.jpg")) {
            assertTrue(embed(path, data = rtl.copy(cover = cover)) is FileWork.Outcome.Done)
            seen += elsewhere()
            assertEquals("$cover", BookIds.peek(on("Book.cbz")), seen.last().second)
        }
        assertEquals("of one size", 1, listOf(seen[0], seen[1], seen[3]).map { it.first }.toSet().size)
        assertEquals("different books", 4, seen.map { it.second }.toSet().size)
        assertEquals(TIME + 4 * 2_000, on("Book.cbz").lastModified())
    }

    @Test
    fun booksThatCannotTakeItStayUntouchedAndAreNamed() {
        val unread = book("Unread.cbz", pages + ("ComicInfo.xml" to "<ComicInfo><Title>".toByteArray()))
        val locked = book("Locked.cbz")
        // Its first entry marked as encrypted, in the directory and before its bytes.
        on("Locked.cbz").readBytes().let { b ->
            val at = b.indices.first { b[it] == 0x50.toByte() && b[it + 1] == 0x4B.toByte() && b[it + 2] == 1.toByte() && b[it + 3] == 2.toByte() }
            b[6] = 1
            b[at + 8] = 1
            on("Locked.cbz").writeBytes(b)
        }
        on("Seven.cb7").writeBytes(byteArrayOf(1, 2, 3))
        on("Fake.cbz").writeBytes(ByteArray(200) { 7 })
        val good = book("Good.cbz")
        val before = listOf("Unread.cbz", "Locked.cbz", "Seven.cb7", "Fake.cbz").associateWith { on(it).readBytes() }
        fun why(path: String) = ((embed(path) as FileWork.Outcome.Failed).error as InPlaceEmbed.Refused).let { it.why to it.book }
        assertEquals(InPlaceEmbed.Why.ENCRYPTED to "Locked.cbz", why(locked))
        assertEquals(InPlaceEmbed.Why.NOT_ZIP to "Seven.cb7", why("$SHELF/Seven.cb7"))
        assertEquals(InPlaceEmbed.Why.NOT_ZIP to "Fake.cbz", why("$SHELF/Fake.cbz"))
        val outcome = embed(unread, good) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(listOf("Unread.cbz"), outcome.summary!!.infoKept)
        assertEmbedded(on("Good.cbz"))
        for ((name, bytes) in before) assertArrayEquals(name, bytes, on(name).readBytes())
        assertEquals(5, names().size)
        assertTidy()
    }

    /** Known by an empty file made there, before a byte of the book is fetched. */
    @Test
    fun aShareWhereNothingIsReplacedIsKnownBeforeTheFetch() {
        val path = book()
        idOf(path)
        val before = on("Book.cbz").readBytes()
        val opened = ArrayList<String>()
        fun refused(set: () -> Unit): Throwable {
            set()
            opened.clear()
            fake.step = { what, _ -> if (what.startsWith("open")) opened += what }
            return (embed(path) as FileWork.Outcome.Failed).error.also { assertEquals(emptyList<String>(), opened) }
        }
        assertEquals(RemoteException.Reason.DENIED, (refused { fake.readOnly = true } as RemoteException).reason)
        assertEquals(ChangeRefused.Why.NO_DELETE, (refused { fake.readOnly = false; fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY } as ChangeRefused).why)
        assertEquals(ChangeRefused.Why.FULL, (refused { fake.refuses.clear(); fake.space = 10L to 100L } as ChangeRefused).why)
        assertArrayEquals(before, on("Book.cbz").readBytes())
    }

    @Test
    fun anUploadCutOffLeavesTheBookAndEndsTheSharesTurn() {
        val first = book("A.cbz")
        val second = book("B.cbz")
        val local = tmp.newFile("Local.cbz").apply { writeBytes(zipBytes(pages)) }
        val before = on("A.cbz").readBytes()
        val old = keep(first)
        val asked = ArrayList<String>()
        fake.step = { what, done ->
            if (fake.offline && "B.cbz" in what) asked += what
            if (what.startsWith("write Shelf/~A.cbz") && !done) {
                fake.offline = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE)
            }
        }
        // Its silence is not remembered here: only this job knows the share is gone.
        Remotes.clock = { clock.also { clock += Remotes.QUIET_MS } }
        val outcome = embed(first, second, local.path) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.UNREACHABLE, (outcome.error as RemoteException).reason)
        assertEquals("the device's own book still done", 1, outcome.done)
        assertEmbedded(local)
        assertEquals("nothing more is asked of the share", emptyList<String>(), asked)
        assertArrayEquals(before, on("A.cbz").readBytes())
        assertKeptFor(old, first)
        // Embedding again is as quick: no copy is left on the device.
        assertEquals(emptyList<String>(), converted())
        fake.offline = false
        fake.step = { _, _ -> }
        clock += Remotes.QUIET_MS
        listed()
        assertEquals(listOf("A.cbz", "B.cbz"), names())
        assertTidy()
    }

    @Test
    fun aBookChangedOrOpenedMeanwhileIsLeftAlone() {
        val path = book()
        val other = zipBytes(listOf("1.jpg" to jpeg(9)))
        fun uploaded(what: String, done: Boolean) = done && what == "create Shelf/~Book.cbz" && on("~Book.cbz").length() > 0
        fake.step = { what, done -> if (uploaded(what, done)) on("Book.cbz").writeBytes(other) }
        assertEquals(FileProblem.Kind.ALTERED, ((embed(path) as FileWork.Outcome.Failed).error as FileProblem).kind)
        assertArrayEquals(other, on("Book.cbz").readBytes())
        fake.step = { what, done -> if (uploaded(what, done)) OpenBooks.opened(path) }
        try {
            assertEquals(ChangeRefused.Why.IN_READER, ((embed(path) as FileWork.Outcome.Failed).error as ChangeRefused).why)
            // Open from the start: nothing is asked of the share.
            val writes = ArrayList<String>()
            fake.step = { what, _ -> if (WRITES.any(what::startsWith)) writes += what }
            assertEquals(ChangeRefused.Why.IN_READER, ((embed(path) as FileWork.Outcome.Failed).error as ChangeRefused).why)
            assertEquals(emptyList<String>(), writes)
        } finally {
            OpenBooks.closed(path)
        }
        assertArrayEquals(other, on("Book.cbz").readBytes())
        assertEquals(listOf("Book.cbz"), names())
        assertTidy()
    }

    /** Storage here that gives back other bytes than were written: the book is not replaced. */
    @Test
    fun aCopyGoneBadHereNeverReplacesTheBook() {
        val path = book()
        val before = on("Book.cbz").readBytes()
        var opened = false
        fake.step = { what, _ ->
            if (what == "open Shelf/Book.cbz") opened = true
            // The look at the book once its copy is written.
            if (opened && what == "stat Shelf/Book.cbz") File(Compactor.scratchIn(context), "fetched/book.cbz").takeIf { it.length() == before.size.toLong() }?.let { f -> f.writeBytes(f.readBytes().also { it[2000]++ }) }
        }
        val outcome = embed(path) as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.DIFFERS, (outcome.error as FileProblem).kind)
        assertArrayEquals(before, on("Book.cbz").readBytes())
        assertEquals(listOf("Book.cbz"), names())
        assertTidy()
    }

    @Test
    fun canceledInEachPhaseNothingIsLeft() {
        for (phase in listOf("open Shelf/Book.cbz", "write Shelf/~Book.cbz", "open Shelf/~Book.cbz")) {
            fresh()
            val path = book()
            idOf(path)
            val before = on("Book.cbz").readBytes()
            val heard = Heard()
            fake.step = { what, _ -> if (what == phase) heard.on = false }
            assertTrue(phase, embed(path, p = heard) is FileWork.Outcome.Canceled)
            assertEquals(phase, listOf("Book.cbz"), names())
            assertArrayEquals(before, on("Book.cbz").readBytes())
            assertTidy()
        }
    }

    @Test
    fun aServerSendingFilesOnlyWholeIsServedToo() {
        fake.seekable = false
        val path = book()
        val old = BookIds.peek(on("Book.cbz"))
        library.setFavorite(BookRef(old, path), true)
        assertEquals(1, (embed(path) as FileWork.Outcome.Done).count)
        assertEmbedded(on("Book.cbz"))
        assertTrue(library.isFavorite(BookIds.peek(on("Book.cbz"))))
        assertTidy()
    }

    /** The time left counts the book's way here and back; a book on the device takes none. */
    @Test
    fun theTimeAndProgressCoverTheWayHereAndBack() {
        val path = book()
        val size = on("Book.cbz").length()
        val local = tmp.newFile("Local.cbz").apply { writeBytes(zipBytes(pages)) }
        var plan = emptyList<Double>()
        val heard = object : Heard() {
            override fun plan(seconds: List<Double>) {
                plan = seconds
            }
        }
        assertEquals(2, (embed(local.path, path, p = heard) as FileWork.Outcome.Done).count)
        assertEquals(2, plan.size)
        assertTrue("$plan", plan[0] < 0.1 && plan[1] > plan[0])
        val done = heard.reports.map { it.first }
        assertEquals(done.sorted(), done)
        assertEquals(size, done.last())
        assertTrue(heard.reports.all { it.second == size })
    }

    /** The app's own clients, each against a server of its kind in this process. */
    @Test
    fun overWebDavAndSmbAlike() {
        val dav = { FakeDavServer(share).let { it to it.share("s1") } }
        val smb = {
            FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(share))
                .let { it to Share("s1", "Share A", SharePath("127.0.0.1", it.port, "books", ""), "user", "secret") }
        }
        for (serve in listOf<() -> Pair<AutoCloseable, Share>>(dav, smb)) {
            fresh()
            val path = book()
            val (server, at) = serve()
            server.use {
                Remotes.serve(listOf(at)) { if (it.path is SharePath) SmbFs(it) else DavFs(it) }
                keep(path)
                val outcome = embed(path)
                assertTrue("${at.kind}: $outcome", outcome is FileWork.Outcome.Done)
                assertEquals("${at.kind}", listOf("Book.cbz"), names())
                assertEmbedded(on("Book.cbz"))
                assertKeptFor(BookIds.peek(on("Book.cbz")), path)
                assertTidy()
            }
        }
    }

    /** Fails unless the shelf holds one book, [old] whole or the one with the metadata, and what is kept is kept for that. */
    private fun assertWhole(where: String, old: ByteArray, id: BookId) {
        assertEquals(where, listOf("Book.cbz"), names())
        val embedded = !on("Book.cbz").readBytes().contentEquals(old)
        if (embedded) assertEmbedded(on("Book.cbz"))
        val holder = if (embedded) BookIds.peek(on("Book.cbz")) else id
        assertTrue("$where: favorite", library.isFavorite(holder))
        assertEquals("$where: history", 1, library.historyFor(holder)?.page)
        assertTrue(where, jobs.handovers.entries().isEmpty())
    }

    @Test
    fun theAppStoppingAtAnyStepLosesNeitherBookNorData() {
        var stops = 0
        for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val path = book()
                val old = on("Book.cbz").readBytes()
                val id = keepAlike(path)
                val where = "step $at, done $done"
                if (!stoppedAt(at, done) { embed(path) }) break
                stops++
                assertTrue(where, File(share, "Shelf").listFiles()!!.any { f -> f.readBytes().contentEquals(old) || runCatching { assertEmbedded(f) }.isSuccess })
                jobs.recover()
                listed()
                assertWhole(where, old, id)
                // The copy written here goes with the next job.
                assertTrue(where, embed(path) is FileWork.Outcome.Done)
                assertFalse(where, Compactor.scratchIn(context).exists())
                at++
            }
        }
        assertTrue("$stops stops", stops > 12)
    }

    /** The share lost at every step in turn, for that one call or for good: the app goes on. */
    @Test
    fun theShareLostAtAnyStepLosesNeitherBookNorData() {
        var losses = 0
        for (forGood in listOf(false, true)) for (after in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val path = book()
                val old = on("Book.cbz").readBytes()
                val id = keepAlike(path)
                if (!losing(at, after, forGood) { embed(path) }) break
                losses++
                fake.offline = false
                clock += Remotes.QUIET_MS
                listed()
                assertWhole("step $at, after $after, for good $forGood", old, id)
                at++
            }
        }
        assertTrue("$losses losses", losses > 25)
    }

    private companion object {
        const val TIME = 1_600_000_000_000L
    }
}
