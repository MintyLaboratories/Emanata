package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import minty.emanata.compact.PageWork
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.ShareUpload
import minty.emanata.meta.BookMetadata
import minty.emanata.net.ChangeRefused
import minty.emanata.net.Cutter
import minty.emanata.net.LiveServer
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteInput
import minty.emanata.net.Remotes
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Embed metadata and Pack on real servers through the app's own clients; skipped unless [LiveServer]s are given. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class LiveShareJobsTest(private val server: LiveServer) {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private lateinit var output: File

    /** This test's own folder on the share `books`. */
    private lateinit var shelf: String
    private val here get() = "/srv/books/" + shelf.substringAfterLast('/')

    /** Hears each call to the share `books` before it is made. */
    @Volatile
    private var step: (String) -> Unit = {}

    private val images = images(40_000)

    /** Four images, the first of [bytes], each larger by as much. */
    private fun images(bytes: Int) = (1..4).associate { "$it.jpg" to Random(it).nextBytes(bytes * it) }

    private object Going : FileWork.Progress {
        override val alive = true
        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        assumeTrue("set EMANATA_LIVE_SHARES to run", LiveServer.given)
        context = ApplicationProvider.getApplicationContext()
        BookIds.init(context)
        ShareUpload.waiting = {}
        output = tmp.newFolder("Out")
        serve()
        shelf = "/net/books/j" + System.nanoTime().toString(36)
        Remotes.mkdir(shelf)
        fresh()
    }

    @After
    fun tearDown() {
        if (!LiveServer.given) return
        step = {}
        ShareUpload.stopped()
        ShareUpload.waiting = { Thread.sleep(it) }
        serve()
        runCatching { Remotes.delete(shelf) }
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** An empty shelf and library, nothing journaled. */
    private fun fresh() {
        ShareUpload.stopped()
        for (n in names()) Remotes.delete("$shelf/$n")
        for (dir in listOf(File(context.noBackupFilesDir, "share-uploads"), File(context.filesDir, "handovers"), File(output, OutputLocation.FOLDER))) dir.deleteRecursively()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        jobs = FileJobs(context, library, Prefs(context).apply { outputLocation = output.path }) { PageWork(FakeJxl(), FakeImages()) }
    }

    /** [fs], each call told to [step] before it is made. */
    private inner class Told(private val fs: RemoteFs) : RemoteFs by fs {
        override fun list(path: String) = step("list").let { fs.list(path) }
        override fun stat(path: String) = step("stat").let { fs.stat(path) }
        override fun isLink(path: String) = step("link").let { fs.isLink(path) }
        override fun open(path: String): RemoteInput = step("open").let { fs.open(path) }
        override fun create(path: String, input: InputStream, length: Long) = step("create").let { fs.create(path, input, length) }
        override fun setModified(path: String, time: Long) = step("time").let { fs.setModified(path, time) }
        override fun rename(from: String, to: String) = step("rename").let { fs.rename(from, to) }
        override fun delete(path: String) = step("delete").let { fs.delete(path) }
        override fun remove(path: String) = step("remove ${path.substringAfterLast('/')}").let { fs.remove(path) }
        override fun removeFile(path: String) = step("remove ${path.substringAfterLast('/')}").let { fs.removeFile(path) }
    }

    /** Reaches the server's shares anew, `books` at [port]. */
    private fun serve(port: Int = server.port) {
        Remotes.serve(SHARES.map { server.share(it, if (it == "books") port else server.port) }) { share -> Remotes.connect(share).let { if (share.id == "books") Told(it) else it } }
    }

    private fun put(path: String, bytes: ByteArray) = Remotes.create(path, bytes.inputStream(), bytes.size.toLong())

    private fun bytes(path: String): ByteArray = Remotes.wholeStream(path).use { it.readBytes() }

    private fun names(dir: String = shelf) = Remotes.list(dir).map { it.name }.sorted()

    /** The same bytes each time. */
    private fun zip(entries: Map<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name).apply { time = TIME; method = ZipEntry.STORED; size = data.size.toLong(); crc = CRC32().apply { update(data) }.value })
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun entries(zip: ByteArray): Map<String, ByteArray> =
        ZipInputStream(zip.inputStream()).use { z -> generateSequence { z.nextEntry }.map { it.name to z.readBytes() }.toMap() }

    /** Fails unless [zip] holds [pages] byte for byte, with the metadata when [embedded]. */
    private fun assertPages(where: String, zip: ByteArray, embedded: Boolean, pages: Map<String, ByteArray> = images) {
        val found = entries(zip)
        for ((name, data) in pages) assertArrayEquals("$where: $name", data, found[name])
        if (embedded) assertTrue(where, "<Manga>YesAndRightToLeft</Manga>" in found.getValue("ComicInfo.xml").decodeToString())
    }

    private val rtl = BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))

    private fun embed(vararg paths: String) = jobs.embedInPlace(paths.toList(), paths.associateWith { rtl }, jobs.look(paths.toList()), Going)

    private fun folder(path: String, files: Map<String, ByteArray> = images): String {
        Remotes.mkdir(path)
        for ((name, data) in files) put("$path/$name", data)
        return path
    }

    private fun pack(folder: String, back: Boolean = true, compacted: Boolean = false, unusual: List<String> = emptyList(), too: Boolean = false): FileWork.Outcome {
        val plan = FileJobs.PackPlan(folder, folder.substringAfterLast('/') + ".cbz", unusual = unusual, unusualToo = too)
        return jobs.pack(listOf(plan), compacted, jobs.look(listOf(folder)), Going, writeBack = if (back) setOf(Remotes.idOf(folder)!!) else emptySet())
    }

    private fun FileWork.Outcome.failure() = (this as? FileWork.Outcome.Failed)?.error ?: throw AssertionError("$this")

    private fun FileWork.Outcome.done(): FileWork.Outcome.Done {
        if (this is FileWork.Outcome.Failed) throw AssertionError("$error", error)
        return this as FileWork.Outcome.Done
    }

    @Test
    fun metadataIsEmbeddedIntoBooks() {
        for (name in listOf("Book é.cbz", "本 第1巻.cbz")) {
            put("$shelf/$name", zip(images + ("ComicInfo.xml" to "<ComicInfo><Title>Sample</Title></ComicInfo>".toByteArray())))
            val path = "$shelf/$name"
            val old = BookRef(BookIds.of(Remotes.file(path)), path)
            library.setFavorite(old, true)
            // Twice: the second goes over a file of the same size, and where the server lets it, time.
            repeat(2) {
                assertEquals(1, embed(path).done().count)
                assertPages(name, bytes(path), embedded = true)
                assertTrue("<Title>Sample</Title>" in entries(bytes(path)).getValue("ComicInfo.xml").decodeToString())
            }
            assertTrue(library.isFavorite(BookIds.peek(Remotes.file(path))))
            assertEquals(listOf(name), names())
            Remotes.remove(path)
        }
        assertTrue(ShareUpload.journalIn(context).entries().isEmpty())
    }

    @Test
    fun foldersArePackedAndGo() {
        val odd = images + mapOf("ComicInfo.xml" to "<ComicInfo/>".toByteArray(), "Thumbs.db" to ByteArray(9), ".cover.jpg" to ByteArray(7) { 1 }, "0.jpg" to ByteArray(0))
        for (too in listOf(true, false)) {
            val path = folder("$shelf/Loose é 本", odd)
            Remotes.mkdir("$path/.thumbnails")
            Remotes.mkdir("$path/.thumbnails/sub")
            put("$path/.thumbnails/sub/1.jpg", ByteArray(5) { 2 })
            Remotes.mkdir("$path/__MACOSX")
            put("$path/__MACOSX/._1.jpg", ByteArray(5) { 3 })
            library.toggleFavoriteFolder(path)
            val outcome = pack(path, unusual = listOf(".cover.jpg", ".thumbnails", "0.jpg"), too = too).done()
            assertEquals("${outcome.summary}", listOf(path), outcome.gone)
            assertEquals(listOf("Loose é 本.cbz"), names())
            val made = bytes("$path.cbz")
            assertPages("$too", made, embedded = false)
            assertEquals(too, ".thumbnails/sub/1.jpg" in entries(made))
            assertTrue(library.isFavorite(BookIds.peek(Remotes.file("$path.cbz"))))
            Remotes.remove("$path.cbz")
        }
    }

    /** The same files on a share that takes no change; null on a server without one. */
    private val readOnly: String? get() = shelf.replace("/books/", "/readonly/").takeIf { runCatching { Remotes.list("/net/readonly") }.isSuccess }

    /** As many images as a chapter has, on a share that takes no change where there is one. */
    @Test
    fun aFolderOfManyImagesGoesToTheDevice() {
        val many = (1..150).associate { "$it.jpg" to Random(it).nextBytes(60_000) }
        folder("$shelf/Many", many)
        val start = System.nanoTime()
        val outcome = pack("${readOnly ?: shelf}/Many", back = false).done()
        println("$server: 150 images packed to the device in ${(System.nanoTime() - start) / 1_000_000} ms")
        assertPages("many", File(outcome.path!!).readBytes(), embedded = false, pages = many)
        assertEquals(150, names("$shelf/Many").size)
        assertTrue(outcome.gone.isEmpty())
        assertEquals(1, pack("$shelf/Many").done().count)
        assertEquals(listOf("Many.cbz"), names())
        assertPages("many", bytes("$shelf/Many.cbz"), embedded = false, pages = many)
    }

    /** A share that would not take the new file, or lets nothing go, is known before the fetch; what is there stays. */
    @Test
    fun sharesThatCannotBeWrittenAreLeftAsTheyAre() {
        folder("$shelf/Loose")
        put("$shelf/Book.cbz", zip(images))
        readOnly?.let { inside ->
            for (e in listOf(embed("$inside/Book.cbz").failure(), pack("$inside/Loose").failure())) {
                said("read-only", e)
                assertTrue("$e", e is ChangeRefused && e.why == ChangeRefused.Why.READ_ONLY || e is RemoteException && e.reason == RemoteException.Reason.DENIED)
            }
        }
        assertEquals(listOf("Book.cbz", "Loose"), names())
        assertEquals(4, names("$shelf/Loose").size)
        val stamp = System.nanoTime().toString(36)
        val kept = folder("/net/nodelete/Loose $stamp")
        put("/net/nodelete/Book $stamp.cbz", zip(images))
        assumeTrue("deletes", runCatching { Remotes.remove("$kept/1.jpg") }.isFailure)
        for (e in listOf(embed("/net/nodelete/Book $stamp.cbz").failure(), pack(kept).failure())) said("no-delete", e)
        assertArrayEquals(zip(images), bytes("/net/nodelete/Book $stamp.cbz"))
        assertEquals(4, names(kept).size)
        assertFalse(names("/net/nodelete").any { it == "Loose $stamp.cbz" })
        assertFalse(File(output, OutputLocation.FOLDER).exists())
    }

    @Test
    fun aFullShareKeepsTheBookAndTheFolder() {
        val root = "/net/full"
        for (n in names(root)) Remotes.delete("$root/$n")
        val large = images(250_000)
        folder("$root/Loose", large)
        put("$root/Book.cbz", zip(large))
        // Room for neither beside what is there.
        val rest = 8_000_000 - 2 * 2_500_000 - 1_200_000
        put("$root/rest.bin", ByteArray(rest))
        said("full, embed", embed("$root/Book.cbz").failure())
        said("full, pack", pack("$root/Loose").failure())
        assertEquals(listOf("Book.cbz", "Loose", "rest.bin"), names(root))
        assertArrayEquals(zip(large), bytes("$root/Book.cbz"))
        for ((name, data) in large) assertArrayEquals(data, bytes("$root/Loose/$name"))
        for (n in names(root)) Remotes.delete("$root/$n")
    }

    @Test
    fun anEncryptedShareIsServedToo() {
        assumeTrue(server.isSmb && server.name != "oldsamba")
        val dir = shelf.replace("/books/", "/encrypted/")
        folder("$dir/Loose")
        put("$dir/Book.cbz", zip(images))
        assertEquals(1, embed("$dir/Book.cbz").done().count)
        assertEquals(1, pack("$dir/Loose").done().count)
        assertEquals(listOf("Book.cbz", "Loose.cbz"), names())
        assertPages("embed", bytes("$shelf/Book.cbz"), embedded = true)
        assertPages("pack", bytes("$shelf/Loose.cbz"), embedded = false)
    }

    /** Links made on the server's own disk: an image that is one is packed and only the link goes; a folder that is one is never emptied. */
    @Test
    fun whatLinksPointToStays() {
        assumeTrue("told by SMB alone", server.isSmb)
        folder("$shelf/Kept")
        folder("$shelf/Loose", images - "1.jpg")
        server.docker("exec", "ln", "-s", "../Kept/1.jpg", "$here/Loose/1.jpg")
        assertEquals(1, pack("$shelf/Loose").done().count)
        assertPages("linked image", bytes("$shelf/Loose.cbz"), embedded = false)
        assertEquals(listOf("Kept", "Loose.cbz"), names())
        assertEquals(4, names("$shelf/Kept").size)
        // The folder itself.
        server.docker("exec", "ln", "-s", "Kept", "$here/Linked")
        serve()
        assertEquals(FileProblem.Kind.LINK, (pack("$shelf/Linked").failure() as FileProblem).kind)
        // A linked folder in it.
        folder("$shelf/Odd")
        server.docker("exec", "ln", "-s", "../Kept", "$here/Odd/.cache")
        serve()
        assertEquals(FileProblem.Kind.ALTERED, (pack("$shelf/Odd", unusual = listOf(".cache")).failure() as FileProblem).kind)
        server.docker("exec", "rm", "$here/Odd/.cache")
        Remotes.mkdir("$shelf/Odd/.cache")
        server.docker("exec", "ln", "-s", "../../Kept", "$here/Odd/.cache/Up")
        serve()
        val outcome = pack("$shelf/Odd", unusual = listOf(".cache"), too = true).done()
        assertEquals(listOf("Odd"), outcome.summary!!.originalsKept)
        assertEquals(images.keys, entries(bytes("$shelf/Odd.cbz")).keys)
        for ((name, data) in images) assertArrayEquals(data, bytes("$shelf/Kept/$name"))
    }

    /** Books and images marked read-only, as those copied off a disc. */
    @Test
    fun readOnlyFilesAreReplacedAndGo() {
        folder("$shelf/Loose")
        put("$shelf/Book.cbz", zip(images))
        val id = shelf.substringAfterLast('/')
        if (server.isSmb) {
            for (f in listOf("Book.cbz", "Loose\\2.jpg")) server.docker("exec", "smbclient", "//127.0.0.1/books", "-U", "reader%made-up", "-c", "setmode $id\\$f +r")
        } else {
            server.docker("exec", "chmod", "444", "$here/Book.cbz", "$here/Loose/2.jpg")
        }
        assertEquals(1, embed("$shelf/Book.cbz").done().count)
        assertEquals(emptyList<String>(), pack("$shelf/Loose").done().summary!!.originalsKept)
        assertEquals(listOf("Book.cbz", "Loose.cbz"), names())
        assertPages("embed", bytes("$shelf/Book.cbz"), embedded = true)
    }

    /** An image another program has open, letting nobody else have it, while the CBZ is made: it stays, the rest too that come after it. */
    @Test
    fun anImageOpenElsewhereStays() {
        assumeTrue(server.isSmb)
        folder("$shelf/Loose")
        val share = server.share("books")
        SMBClient().use { client ->
            val disk = client.connect("127.0.0.1", server.port)
                .authenticate(AuthenticationContext(share.user, share.password.toCharArray(), "")).connectShare("books") as DiskShare
            disk.openFile(
                shelf.substringAfterLast('/') + "\\Loose\\2.jpg", EnumSet.of(AccessMask.GENERIC_READ), null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, null
            ).use {
                val outcome = pack("$shelf/Loose").done()
                assertEquals(listOf("Loose"), outcome.summary!!.originalsKept)
            }
        }
        assertEquals(listOf("2.jpg", "3.jpg", "4.jpg"), names("$shelf/Loose"))
        assertPages("pack", bytes("$shelf/Loose.cbz"), embedded = false)
    }

    // ------------------------------------------------------------------ the connection and the server lost

    private val book by lazy { zip(images) }

    /** The job named [what] on a shelf made anew: one book to embed into, or one folder to pack. */
    private fun prepared(what: String) {
        fresh()
        if (what == "embed") put("$shelf/Book.cbz", book) else folder("$shelf/Loose")
    }

    private fun work(what: String): FileWork.Outcome = if (what == "embed") embed("$shelf/Book.cbz") else pack("$shelf/Loose")

    /** The share back: every page whole in one place, by the names they had, and nothing hidden left. */
    private fun assertPutRight(what: String, where: String, outcome: FileWork.Outcome) {
        ShareUpload.stopped()
        fun visible() = names().none { it.startsWith('~') || it.startsWith('.') }
        ShareUpload.recover(ShareUpload.journalIn(context), FileSpaces.of(shelf), shelf, names())
        // Samba keeps a deleted file until it misses the connection that wrote it.
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!visible() && System.nanoTime() < end) Thread.sleep(100)
        assertTrue("$where: ${names()}", visible())
        if (what == "embed") {
            assertEquals(where, listOf("Book.cbz"), names())
            val now = bytes("$shelf/Book.cbz")
            val old = now.contentEquals(book)
            if (!old) assertPages(where, now, embedded = true)
            if (outcome is FileWork.Outcome.Done) assertFalse(where, old)
            return
        }
        val left = if ("Loose" in names()) names("$shelf/Loose") else emptyList()
        for (n in left) assertArrayEquals("$where: $n", images[n], bytes("$shelf/Loose/$n"))
        if ("Loose.cbz" in names()) assertPages(where, bytes("$shelf/Loose.cbz"), embedded = false) else assertEquals(where, images.keys.toList(), left)
        if (outcome is FileWork.Outcome.Done) assertTrue(where, "Loose.cbz" in names())
    }

    @Test
    fun aConnectionCutAtAnyPieceLosesNothing() {
        for (what in listOf("embed", "pack")) for (kind in listOf(Cutter.Cut.BEFORE, Cutter.Cut.AFTER)) for (back in listOf(true, false)) {
            var at = 0
            while (true) {
                serve()
                prepared(what)
                var n = 0
                var lost = false
                var way: Cutter? = null
                val outcome = Cutter(server.port) {
                    if (synchronized(this) { n++ == at }) {
                        lost = true
                        way!!.refuses = !back
                        kind
                    } else {
                        Cutter.Cut.NONE
                    }
                }.use {
                    way = it
                    serve(it.port)
                    work(what)
                }
                serve()
                assertPutRight(what, "$what, $kind, piece $at, back $back: $outcome", outcome)
                if (!lost) {
                    outcome.done()
                    break
                }
                at++
            }
            println("$server: $what, cut $kind, back $back: $at pieces")
        }
    }

    @Test
    fun aServerStoppedAtAnyStepLosesNothing() {
        for (what in listOf("embed", "pack")) {
            var at = 0
            while (true) {
                prepared(what)
                val steps = ArrayList<String>()
                var killed = false
                step = { call ->
                    synchronized(steps) {
                        if (!killed && steps.size == at) {
                            killed = true
                            server.docker("kill")
                        }
                        steps += call
                    }
                }
                val outcome = work(what)
                step = {}
                if (killed) server.docker("start")
                awaitServer()
                assertPutRight(what, "$what, step $at of $steps: $outcome", outcome)
                if (!killed) {
                    outcome.done()
                    break
                }
                at++
            }
            println("$server: $what: $at stops")
        }
    }

    private fun awaitServer() {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            serve()
            val e = runCatching { Remotes.list("/net/books") }.exceptionOrNull() ?: return
            if (System.nanoTime() > end) throw e
            Thread.sleep(100)
        }
    }

    private fun said(what: String, e: Throwable) = println("$server: $what: ${e.javaClass.simpleName} ${(e as? ChangeRefused)?.why ?: (e as? RemoteException)?.reason ?: ""} ${e.message}")

    companion object {
        private const val TIME = 1_600_000_000_000L
        private val SHARES = listOf("books", "readonly", "nodelete", "full", "encrypted")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun servers(): List<Array<Any>> = LiveServer.all().map { arrayOf(it) }
    }
}
