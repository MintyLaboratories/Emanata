package minty.emanata.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import minty.emanata.data.Prefs
import minty.emanata.net.ChangeRefused
import minty.emanata.net.Cutter
import minty.emanata.net.LiveServer
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Files written to real servers through the app's own clients; skipped unless [LiveServer]s are given. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34])
internal class LiveSharesTest(private val server: LiveServer) {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var journalDir: File
    private lateinit var journal: UploadJournal
    private lateinit var local: File

    /** This test's own folder on the share `books`, and the same one through `readonly`. */
    private lateinit var shelf: String
    private lateinit var readOnly: String

    private val old = Random(1).nextBytes(300_000)
    private val new = Random(2).nextBytes(2_700_000)

    @Before
    fun setUp() {
        assumeTrue("set EMANATA_LIVE_SHARES to run", LiveServer.given)
        serve()
        val name = "t" + System.nanoTime().toString(36)
        shelf = "/net/books/$name"
        readOnly = "/net/readonly/$name"
        Remotes.mkdir(shelf)
        journalDir = tmp.newFolder()
        journal = UploadJournal(journalDir)
        local = tmp.newFile("made.cbz").apply { writeBytes(new) }
    }

    @After
    fun tearDown() {
        if (!LiveServer.given) return
        ShareUpload.stopped()
        serve()
        runCatching { Remotes.delete(shelf) }
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** Reaches the server's shares anew, `books` at [port]. */
    private fun serve(port: Int = server.port) {
        Remotes.serve(SHARES.map { server.share(it, if (it == "books") port else server.port) }) { Remotes.connect(it) }
    }

    private fun put(path: String, bytes: ByteArray) = Remotes.create(path, bytes.inputStream(), bytes.size.toLong())

    private fun bytes(path: String): ByteArray = Remotes.wholeStream(path).use { it.readBytes() }

    private fun names(dir: String = shelf) = Remotes.list(dir).map { it.name }.sorted()

    private fun original(path: String) = Remotes.stat(path)!!.let { ShareUpload.Original(it.size, it.modified) }

    private fun upload(spaceOf: (String) -> FileSpace = FileSpaces::of, progress: (Long, Long) -> Unit = { _, _ -> }) =
        ShareUpload(journal, spaceOf, progress = progress, pause = {})

    private fun assumeShare(name: String) = assumeTrue("no share $name", runCatching { Remotes.list("/net/$name") }.isSuccess)

    private inline fun <reified T : Throwable> fails(what: String, block: () -> Unit): T {
        val e = runCatching(block).exceptionOrNull() ?: throw AssertionError("$what: no failure")
        if (e is AssertionError) throw e
        return e as? T ?: throw AssertionError("$what: $e", e)
    }

    /** Runs each of [cases], then fails with all that failed. */
    private fun all(cases: Map<String, () -> Unit>) {
        val failed = cases.mapNotNull { (what, case) -> runCatching(case).exceptionOrNull()?.let { "$what: $it" to it } }
        if (failed.isNotEmpty()) throw AssertionError(failed.joinToString("\n") { it.first }, failed.first().second)
    }

    @Test
    fun filesOfAnySizeReadBackAsWritten() {
        val sizes = listOf(0, 1, 65_535, 65_536, 65_537, 1 shl 20, 5_000_001)
        for (size in sizes) {
            val made = Random(size).nextBytes(size)
            put("$shelf/$size.cbz", made)
            assertEquals("$size", size.toLong(), Remotes.stat("$shelf/$size.cbz")!!.size)
            assertArrayEquals("$size", made, bytes("$shelf/$size.cbz"))
        }
        assertEquals(sizes.map { it.toLong() }, Remotes.list(shelf).map { it.stat()!!.size }.sorted())
    }

    @Test
    fun aTakenNameIsNeverWrittenOver() {
        put("$shelf/a.cbz", old)
        put("$shelf/b.cbz", new)
        Remotes.mkdir("$shelf/F")
        val changes = mapOf(
            "create" to { put("$shelf/b.cbz", ByteArray(9)) },
            "create over a folder" to { put("$shelf/F", ByteArray(9)) },
            "rename" to { Remotes.rename("$shelf/a.cbz", "$shelf/b.cbz") },
            "mkdir" to { Remotes.mkdir("$shelf/F") },
            "mkdir over a file" to { Remotes.mkdir("$shelf/b.cbz") }
        )
        all(changes.mapValues { (what, change) ->
            {
                val e = fails<ChangeRefused>(what, change)
                assertEquals(ChangeRefused.Why.TAKEN, e.why)
                assertArrayEquals(old, bytes("$shelf/a.cbz"))
                assertArrayEquals(new, bytes("$shelf/b.cbz"))
                assertEquals(listOf("F", "a.cbz", "b.cbz"), names())
            }
        })
    }

    @Test
    fun renamesMovesAndDeletes() {
        put("$shelf/a.cbz", old)
        assertEquals("$shelf/A.cbz", Transfer().rename("$shelf/a.cbz", "A.cbz"))
        assertEquals(listOf("A.cbz"), names())
        Remotes.mkdir("$shelf/F")
        Remotes.rename("$shelf/A.cbz", "$shelf/F/A.cbz")
        Remotes.rename("$shelf/F", "$shelf/G")
        assertArrayEquals(old, bytes("$shelf/G/A.cbz"))
        val e = fails<IOException>("remove a full folder") { Remotes.remove("$shelf/G") }
        assertFalse("$e", e is RemoteException && e.lasting)
        assertEquals(listOf("A.cbz"), names("$shelf/G"))
        Remotes.delete("$shelf/G")
        assertEquals(emptyList<String>(), names())
        val gone = mapOf(
            "delete" to { Remotes.delete("$shelf/G") },
            "rename" to { Remotes.rename("$shelf/G", "$shelf/H") },
            "remove" to { Remotes.remove("$shelf/x.cbz") }
        )
        all(gone.mapValues { (what, change) -> { assertEquals(RemoteException.Reason.MISSING, fails<RemoteException>(what, change).reason) } })
        assertNull(Remotes.stat("$shelf/G"))
    }

    /** As a folder opened in the library is listed for its rows and for its thumbnail: a server keeps a deleted folder for whoever has it open. */
    @Test
    fun aFolderListedByTwoAtOnceIsGoneOnceDeleted() {
        for (n in 1..20) {
            val dir = "$shelf/F$n"
            Remotes.mkdir(dir)
            for (i in 1..3) put("$dir/$i.jpg", ByteArray(10))
            val both = CyclicBarrier(2)
            val listing = List(2) {
                FutureTask {
                    both.await()
                    Remotes.list(dir).size
                }.also { thread { it.run() } }
            }
            assertEquals(listOf(3, 3), listing.map { it.get(60, TimeUnit.SECONDS) })
            Remotes.delete(dir)
            assertEquals(emptyList<String>(), names())
        }
    }

    @Test
    fun aFileTakesTheTimeItIsGivenWhereTheServerLetsIt() {
        put("$shelf/a.cbz", old)
        Remotes.setModified("$shelf/a.cbz", 1_600_000_000_000L)
        val time = Remotes.stat("$shelf/a.cbz")!!.modified
        if (server.isSmb) assertEquals(1_600_000_000_000L, time) else assertTrue(time > 1_700_000_000_000L)
        assertEquals(time, Remotes.list(shelf).single().stat()!!.modified)
        Remotes.rename("$shelf/a.cbz", "$shelf/b.cbz")
        assertEquals(time, Remotes.stat("$shelf/b.cbz")!!.modified)
        assertArrayEquals(old, bytes("$shelf/b.cbz"))
    }

    /** Names a share of either kind may hold, each through a whole upload and a rebuild in place. */
    @Test
    fun booksOfAnyNameAreUploadedAndReplaced() {
        val names = listOf(
            "Zażółć gęślą jaźń.cbz", "Ele\u0301gie d’été.cbz", "本の名前 第1巻.cbz", "Книга №5.cbz", "كتاب.cbz", "🦊 fox 🐻.cbz",
            "100% & #1 +plus; [x] {y} 'q' ~=@!$^`,.cbz", "a%20b%2Fc.cbz", " leading.cbz", "two  spaces.cbz", ".dotted.cbz", "no extension",
            "あ".repeat(60) + ".cbz", "x".repeat(200) + ".cbz"
        )
        all(names.withIndex().associate { (i, name) ->
            name to {
                val dir = "$shelf/$i ${name.take(20).trim().trimEnd('.')}"
                Remotes.mkdir(dir)
                local.writeBytes(old)
                val upload = upload()
                assertTrue(upload.check(dir, name, 300_000))
                assertEquals("$dir/$name", upload.stage(local, dir, name).commit())
                assertEquals(listOf(name), names(dir))
                local.writeBytes(new)
                assertTrue(upload.check(dir, name, 2_700_000, replaces = true))
                upload.stage(local, dir, name).commit(original("$dir/$name"))
                assertEquals(listOf(name), names(dir))
                assertArrayEquals(new, bytes("$dir/$name"))
                assertTrue(journal.entries().isEmpty())
            }
        })
    }

    /** The longest names: a book by one stays as the name its new file is uploaded under is too long, and longer ones are refused; moved over, it is replaced. */
    @Test
    fun namesTooLongAreRefusedLosingNothing() {
        for (name in listOf("x".repeat(251) + ".cbz", "あ".repeat(83) + "xx.cbz")) {
            assertEquals(255, name.toByteArray().size)
            put("$shelf/$name", old)
            assertArrayEquals(old, bytes("$shelf/$name"))
            // rclone no longer lists a folder it failed to rename in.
            val renames = if (server.name == "rclone") listOf("rename", "mkdir") else emptyList()
            val longer = "y$name"
            val changes = mapOf(
                "check" to { upload().check(shelf, name, 1, replaces = true); Unit },
                "replace" to { upload().stage(local, shelf, name).commit(original("$shelf/$name")); Unit },
                "create" to { put("$shelf/$longer", new) },
                "rename" to { Remotes.rename("$shelf/$name", "$shelf/$longer") },
                "mkdir" to { Remotes.mkdir("$shelf/$longer") }
            )
            all((changes - renames).mapValues { (what, change) ->
                {
                    val e = fails<IOException>(what, change)
                    said("${name.take(1)} $what", e)
                    assertEquals(listOf(name), names())
                    assertArrayEquals(old, bytes("$shelf/$name"))
                    assertArrayEquals(new, local.readBytes())
                    assertTrue(journal.entries().isEmpty())
                    // WebDAV servers have no answer of their own for it.
                    if (server.isSmb) assertEquals("$e", ChangeRefused.Why.BAD_NAME, (e as? ChangeRefused)?.why)
                }
            })
            Transfer(pause = {}).run(local.path, shelf, name, move = true, replace = true)
            assertEquals(listOf(name), names())
            assertArrayEquals(new, bytes("$shelf/$name"))
            local.writeBytes(new)
            Remotes.remove("$shelf/$name")
        }
    }

    /** Names SMB cannot hold: refused, never stored under another name nor as a stream of another file. */
    @Test
    fun namesTheServerCannotHoldAreRefused() {
        assumeTrue(server.isSmb)
        for (share in listOf("books", "streams")) {
            val dir = shelf.replace("/books/", "/$share/")
            put("$dir/Book.cbz", old)
            val names = listOf("Book.cbz: one", "Book: 1.cbz", "What?.cbz", "a*b.cbz", "\"q\".cbz", "a<b>.cbz", "a|b.cbz", "Wait...", "Space ", "Tab\t.cbz")
            all(names.associate { name ->
                "$share: $name" to {
                    for ((what, change) in listOf(
                        "create" to { put("$dir/$name", new) },
                        "rename" to { Transfer().rename("$dir/Book.cbz", name); Unit },
                        "move" to { Transfer().run(local.path, dir, name, move = true, replace = true); Unit },
                        "mkdir" to { Remotes.mkdir("$dir/$name") }
                    )) {
                        val e = fails<IOException>(what, change)
                        said("$share: $name $what", e)
                        assertEquals("$what $e", ChangeRefused.Why.BAD_NAME, (e as? ChangeRefused)?.why)
                    }
                    assertEquals(listOf("Book.cbz"), names(dir))
                }
            })
            assertArrayEquals(old, bytes("$dir/Book.cbz"))
            Remotes.remove("$dir/Book.cbz")
        }
    }

    @Test
    fun aReadOnlyShareRefusesEveryChangeAndStaysReadable() {
        assumeShare("readonly")
        put("$shelf/Book.cbz", old)
        val changes = mapOf(
            "create" to { put("$readOnly/x.cbz", new) },
            "mkdir" to { Remotes.mkdir("$readOnly/F") },
            "rename" to { Remotes.rename("$readOnly/Book.cbz", "$readOnly/x.cbz") },
            "remove" to { Remotes.remove("$readOnly/Book.cbz") },
            "delete" to { Remotes.delete("$readOnly/Book.cbz") },
            "copy" to { Transfer(pause = {}).run("$readOnly/Book.cbz", readOnly, "x.cbz", move = false, replace = false); Unit },
            "check" to { upload().check(readOnly, "x.cbz", 10); Unit },
            "replace" to { upload().stage(local, readOnly, "Book.cbz").commit(original("$readOnly/Book.cbz")); Unit }
        )
        all(changes.mapValues { (what, change) ->
            {
                val e = fails<IOException>(what, change)
                said(what, e)
                assertArrayEquals(old, bytes("$readOnly/Book.cbz"))
                assertEquals(listOf("Book.cbz"), names())
                assertTrue(journal.entries().isEmpty())
                assertTrue("$e", e is ChangeRefused && e.why == ChangeRefused.Why.READ_ONLY || e is RemoteException && e.reason == RemoteException.Reason.DENIED && !e.lasting)
            }
        })
    }

    @Test
    fun aShareThatDeletesNothingKeepsItsBooks() {
        val root = "/net/nodelete"
        val name = "Book ${System.nanoTime()}.cbz"
        put("$root/$name", old)
        assumeTrue("deletes", runCatching { Remotes.remove("$root/$name") }.isFailure)
        // Several jobs leave one empty file.
        val before = names(root)
        repeat(3) {
            val checked = runCatching { upload().check(root, name, 2_700_000, replaces = true) }
            println("$server: check $checked")
            assertFalse(checked.getOrDefault(false))
        }
        assertEquals(before.size + 1, names(root).size)
        val upload = upload()
        runCatching { upload.check(root, name, 2_700_000, replaces = true) }
        said("replace", fails<IOException>("replace") { upload.stage(local, root, name).commit(original("$root/$name")) })
        assertArrayEquals(old, bytes("$root/$name"))
        assertArrayEquals(new, local.readBytes())
        val home = tmp.newFolder()
        val moved = Transfer(pause = {}).run("$root/$name", home.path, name, move = true, replace = false)
        assertTrue(moved.sourceLeft)
        assertArrayEquals(old, bytes("$root/$name"))
    }

    @Test
    fun aFullShareTakesNoPartOfABook() {
        val root = "/net/full"
        for (n in names(root)) Remotes.delete("$root/$n")
        put("$root/Book.cbz", old)
        val big = tmp.newFile("big.cbz").apply { writeBytes(Random(5).nextBytes(12_000_000)) }
        // Known beforehand where the server tells its free space.
        if (server.isSmb) assertEquals(ChangeRefused.Why.FULL, fails<ChangeRefused>("check") { upload().check(root, "Book.cbz", 12_000_000) }.why)
        val changes = mapOf(
            "stage" to { upload().stage(big, root, "Book.cbz").commit(original("$root/Book.cbz")); Unit },
            "copy" to { Transfer(pause = {}).run(big.path, root, "x.cbz", move = false, replace = false); Unit },
            "move over" to { Transfer(pause = {}).run(big.path, root, "Book.cbz", move = true, replace = true); Unit }
        )
        all(changes.mapValues { (what, change) ->
            {
                val e = fails<IOException>(what, change)
                said(what, e)
                assertEquals(listOf("Book.cbz"), names(root))
                assertArrayEquals(old, bytes("$root/Book.cbz"))
                assertTrue(big.isFile)
                assertTrue(journal.entries().isEmpty())
                assertFalse("$e", e is RemoteException)
            }
        })
        Remotes.remove("$root/Book.cbz")
    }

    @Test
    fun foldersCopyAndMoveBetweenTheDeviceAndTheShare() {
        val series = tmp.newFolder("Series")
        File(series, "Inner").mkdirs()
        File(series, "One.cbz").writeBytes(old)
        File(series, "Inner/Zwei ü.cbz").writeBytes(new)
        File(series, "Inner/empty.cbz").writeBytes(ByteArray(0))
        fun check(root: String) {
            assertEquals(listOf("Inner", "One.cbz"), FileSpaces.of(root).list(root).map { it.name }.sorted())
            val sep = if (Remotes.isRemote(root)) "/" else File.separator
            for ((n, b) in listOf("One.cbz" to old, "Inner${sep}Zwei ü.cbz" to new, "Inner${sep}empty.cbz" to ByteArray(0))) {
                assertArrayEquals("$root: $n", b, FileSpaces.of(root).open(root + sep + n).use { it.readBytes() })
            }
        }
        Transfer().run(series.path, shelf, "Series", move = false, replace = false)
        check("$shelf/Series")
        // On the server itself.
        Transfer().run("$shelf/Series", shelf, "Series 2", move = false, replace = false)
        check("$shelf/Series 2")
        Remotes.mkdir("$shelf/Sub")
        Transfer().run("$shelf/Series 2", "$shelf/Sub", "Moved", move = true, replace = false)
        check("$shelf/Sub/Moved")
        assertEquals(listOf("Series", "Sub"), names())
        // Over another, then back to the device.
        assertFalse(Transfer().run(series.path, "$shelf/Sub", "Moved", move = true, replace = true).sourceLeft)
        assertFalse(series.exists())
        check("$shelf/Sub/Moved")
        assertEquals(listOf("Moved"), names("$shelf/Sub"))
        val home = tmp.newFolder("home")
        assertFalse(Transfer().run("$shelf/Sub/Moved", home.path, "Back", move = true, replace = false).sourceLeft)
        check(File(home, "Back").path)
        assertEquals(emptyList<String>(), names("$shelf/Sub"))
    }

    /** Books converted: over a ZIP book, as a `.cbz` in place of another, and beside one. */
    @Test
    fun convertedBooksAreWrittenBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val hears = object : BookDelivery.Hears {
            override val alive = true
            override fun report(back: Boolean, done: Long, total: Long) = Unit
            override fun stoppable(can: Boolean) = Unit
        }
        val delivery = BookDelivery(context, Prefs(context), hears)
        for ((name, inPlace, then) in listOf(
            Triple("Book é.cbz", true, listOf("Book é.cbz")), Triple("Book é.cbr", true, listOf("Book é.cbz")),
            Triple("Book é.cbr", false, listOf("Book é.cbr", "Book é.cbz")), Triple("Book é.cbz", false, listOf("Book é (compacted).cbz", "Book é.cbz"))
        )) {
            for (n in names()) Remotes.delete("$shelf/$n")
            put("$shelf/$name", old)
            delivery.check("$shelf/$name", 300_000, inPlace)
            val fetched = delivery.fetch(RemoteFile("$shelf/$name"), tmp.newFolder(), reuse = false)
            assertArrayEquals(old, fetched.file.readBytes())
            val placed = delivery.toShare(local, "$shelf/$name", fetched.original, inPlace, "compacted") { _, _, put -> put() }
            assertEquals(name, then, names())
            assertArrayEquals(new, bytes(placed.path))
            assertEquals(inPlace && name.endsWith("cbr"), placed.removed)
            if (!inPlace) assertArrayEquals(old, bytes("$shelf/$name"))
        }
        assertTrue(ShareUpload.journalIn(context).entries().isEmpty())
    }

    /** Links made on the server's own disk: deleting a folder never deletes what a link in it points to. */
    @Test
    fun linksOnTheServerGoAloneWithTheirFolder() {
        Remotes.mkdir("$shelf/Kept")
        put("$shelf/Kept/Book.cbz", old)
        Remotes.mkdir("$shelf/Series")
        Remotes.mkdir("$shelf/Series/Inner")
        put("$shelf/Series/Inner/a.cbz", new)
        val here = "/srv/books/" + shelf.substringAfterLast('/')
        server.docker("exec", "ln", "-s", "../Kept", "$here/Series/Folder")
        server.docker("exec", "ln", "-s", "../Kept/Book.cbz", "$here/Series/Link.cbz")
        server.docker("exec", "ln", "-s", "..", "$here/Series/Up")
        serve()
        // A server deleting a whole folder by itself may follow its links, unseen from here.
        assumeTrue("deletes through links", server.name != "nginx")
        runCatching { Remotes.delete("$shelf/Series") }.exceptionOrNull()?.let { said("delete a folder with links", it) }
        assertArrayEquals(old, bytes("$shelf/Kept/Book.cbz"))
        if (server.isSmb) assertEquals(listOf("Kept"), names())
        else server.docker("exec", "rm", "-r", "$here/Series")
    }

    /** A book that is a link on the server: renamed, replaced and deleted as a link. */
    @Test
    fun aLinkedBookIsReplacedWithoutTouchingWhatItPointsTo() {
        assumeTrue("hides links", server.isSmb || server.name == "nginx")
        Remotes.mkdir("$shelf/Kept")
        put("$shelf/Kept/Book.cbz", old)
        val here = "/srv/books/" + shelf.substringAfterLast('/')
        server.docker("exec", "ln", "-s", "Kept/Book.cbz", "$here/Link.cbz")
        serve()
        Remotes.rename("$shelf/Link.cbz", "$shelf/Named.cbz")
        assertEquals(listOf("Kept", "Named.cbz"), names())
        assertArrayEquals(old, bytes("$shelf/Named.cbz"))
        assertArrayEquals(old, bytes("$shelf/Kept/Book.cbz"))
        upload().check(shelf, "Named.cbz", 10, replaces = true)
        upload().stage(local, shelf, "Named.cbz").commit(original("$shelf/Named.cbz"))
        assertArrayEquals(new, bytes("$shelf/Named.cbz"))
        assertArrayEquals(old, bytes("$shelf/Kept/Book.cbz"))
        server.docker("exec", "ln", "-s", "Kept/Book.cbz", "$here/Again.cbz")
        Remotes.remove("$shelf/Again.cbz")
        assertArrayEquals(old, bytes("$shelf/Kept/Book.cbz"))
        assertEquals(listOf("Kept", "Named.cbz"), names())
    }

    /** Books marked read-only, as those copied off a disc: SMB renames them, but does not delete them so. */
    @Test
    fun readOnlyBooksAreReplacedAndDeleted() {
        val here = "/srv/books/" + shelf.substringAfterLast('/')
        fun mark() {
            if (server.isSmb) server.docker("exec", "smbclient", "//127.0.0.1/books", "-U", "reader%made-up", "-c", "setmode ${shelf.substringAfterLast('/')}\\Book.cbz +r")
            else server.docker("exec", "chmod", "444", "$here/Book.cbz")
        }
        put("$shelf/Book.cbz", old)
        mark()
        replace()
        assertEquals(listOf("Book.cbz"), names())
        assertArrayEquals(new, bytes("$shelf/Book.cbz"))
        mark()
        Transfer(pause = {}).run(tmp.newFile("other.cbz").apply { writeBytes(old) }.path, shelf, "Book.cbz", move = true, replace = true)
        assertEquals(listOf("Book.cbz"), names())
        mark()
        assertFalse(Transfer(pause = {}).run("$shelf/Book.cbz", tmp.newFolder().path, "Book.cbz", move = true, replace = false).sourceLeft)
        assertEquals(emptyList<String>(), names())
    }

    /** Open in another program that lets nobody else have it: said so, and left as it is. */
    @Test
    fun aBookOpenElsewhereStaysAsItIs() {
        assumeTrue(server.isSmb)
        put("$shelf/Book.cbz", old)
        val share = server.share("books")
        SMBClient().use { client ->
            val disk = client.connect("127.0.0.1", server.port)
                .authenticate(AuthenticationContext(share.user, share.password.toCharArray(), "")).connectShare("books") as DiskShare
            disk.openFile(
                shelf.substringAfterLast('/') + "\\Book.cbz", EnumSet.of(AccessMask.GENERIC_READ), null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, null
            ).use {
                for ((what, change) in listOf<Pair<String, () -> Unit>>(
                    "replace" to { replace() }, "delete" to { Remotes.delete("$shelf/Book.cbz") }, "rename" to { Remotes.rename("$shelf/Book.cbz", "$shelf/b.cbz") }
                )) {
                    assertEquals(what, ChangeRefused.Why.IN_USE, fails<ChangeRefused>(what, change).why)
                    assertEquals(listOf("Book.cbz"), names())
                    assertArrayEquals(old, bytes("$shelf/Book.cbz"))
                }
            }
        }
        replace()
        assertArrayEquals(new, bytes("$shelf/Book.cbz"))
    }

    /** Over a share taking encrypted requests only. */
    @Test
    fun anEncryptedShareTakesBooks() {
        assumeTrue(server.isSmb)
        val dir = shelf.replace("/books/", "/encrypted/")
        assumeTrue("too old to encrypt", server.name != "oldsamba")
        put("$dir/Book.cbz", old)
        val upload = upload()
        upload.check(dir, "Book.cbz", new.size.toLong(), replaces = true)
        upload.stage(local, dir, "Book.cbz").commit(original("$dir/Book.cbz"))
        assertArrayEquals(new, bytes("$dir/Book.cbz"))
        assertEquals(listOf("Book.cbz"), names(dir))
    }

    /** With Always encrypt: the server tells each session is encrypted; one that cannot encrypt is refused. */
    @Test
    fun aShareAlwaysEncryptedIsEncryptedOrRefused() {
        assumeTrue(server.isSmb)
        put("$shelf/Book.cbz", old)
        Remotes.serve(listOf(server.share("books").copy(encrypt = true))) { Remotes.connect(it) }
        if (server.name == "oldsamba") {
            val e = assertThrows(RemoteException::class.java) { names() }
            assertEquals(RemoteException.Reason.NO_ENCRYPTION, e.reason)
            return
        }
        assertArrayEquals(old, bytes("$shelf/Book.cbz"))
        val sessions = JSONObject(server.docker("exec", "smbstatus", "--json")).getJSONObject("sessions")
        val degrees = sessions.keys().asSequence().map { sessions.getJSONObject(it).getJSONObject("encryption").getString("degree") }.toList()
        assertTrue("$degrees", degrees.isNotEmpty() && degrees.none { it == "none" })
    }

    /** A book long enough for reads to go over a second connection. */
    @Test
    fun aLargeBookIsUploadedReplacedAndCopied() {
        val big = tmp.newFile("big.cbz").apply { writeBytes(Random(7).nextBytes(60_000_000)) }
        put("$shelf/Book.cbz", old)
        val upload = upload()
        upload.check(shelf, "Book.cbz", big.length(), replaces = true)
        upload.stage(big, shelf, "Book.cbz").commit(original("$shelf/Book.cbz"))
        Transfer().run("$shelf/Book.cbz", shelf, "Copy.cbz", move = false, replace = false)
        assertArrayEquals(big.readBytes(), bytes("$shelf/Copy.cbz"))
        assertEquals(listOf("Book.cbz", "Copy.cbz"), names())
    }

    private fun said(what: String, e: Throwable) = println("$server: $what: ${e.javaClass.simpleName} ${(e as? ChangeRefused)?.why ?: (e as? RemoteException)?.reason ?: ""} ${e.message}")

    /** One whole book, the old or the new, by some name. */
    private fun assertOneWhole(where: String) {
        val whole = Remotes.list(shelf).any { f -> f.stat()!!.size in listOf(old.size.toLong(), new.size.toLong()) && bytes(f.path).let { it.contentEquals(old) || it.contentEquals(new) } }
        assertTrue("$where: ${names()}", whole)
    }

    /** A shelf with the old book alone, nothing journaled. */
    private fun fresh() {
        ShareUpload.stopped()
        for (n in names()) Remotes.delete("$shelf/$n")
        journalDir.listFiles()!!.forEach { it.delete() }
        put("$shelf/Book.cbz", old)
    }

    private fun replace(spaceOf: (String) -> FileSpace = FileSpaces::of, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val upload = upload(spaceOf, progress)
        val book = original("$shelf/Book.cbz")
        upload.check(shelf, "Book.cbz", new.size.toLong(), replaces = true)
        upload.stage(local, shelf, "Book.cbz").commit(book)
    }

    /** Whatever [replace] ended as, the share back: one whole book by its name, the new one when it was said to be there. */
    private fun assertPutRight(where: String, result: Result<Unit>) {
        assertOneWhole(where)
        if (result.isSuccess) assertArrayEquals(where, new, bytes("$shelf/Book.cbz"))
        ShareUpload.stopped()
        LiveServer.putRight(journal, shelf) { names() == listOf("Book.cbz") }
        assertEquals(where, listOf("Book.cbz"), names())
        assertTrue(where, bytes("$shelf/Book.cbz").let { it.contentEquals(old) || it.contentEquals(new) })
        ShareUpload.recover(journal, FileSpaces.of(shelf), shelf, names(), System.currentTimeMillis() + ShareUpload.FORGET_MS + 1)
        assertTrue(where, journal.entries().isEmpty())
    }

    @Test
    fun aConnectionCutAtAnyPieceLeavesOneWholeBook() {
        for (kind in listOf(Cutter.Cut.BEFORE, Cutter.Cut.AFTER)) for (back in listOf(true, false)) {
            var at = 0
            while (true) {
                serve()
                fresh()
                var n = 0
                var lost = false
                var way: Cutter? = null
                val result = Cutter(server.port) {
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
                    runCatching { replace() }
                }
                serve()
                assertPutRight("$kind, piece $at, back $back: $result", result)
                if (!lost) {
                    result.getOrThrow()
                    break
                }
                at++
            }
            println("$server: cut $kind, back $back: $at pieces")
        }
    }

    /** [space], [before] hearing each call before it is made. */
    private class Stepped(private val space: FileSpace, private val before: (String) -> Unit) : FileSpace by space {
        override fun sameAs(other: FileSpace) = other is Stepped && space.sameAs(other.space)
        override fun stat(path: String) = before("stat").let { space.stat(path) }
        override fun list(path: String) = before("list").let { space.list(path) }
        override fun listWhole(path: String, missing: ((String) -> Unit)?) = before("list").let { space.listWhole(path, missing) }
        override fun mkdir(path: String) = before("mkdir").let { space.mkdir(path) }
        override fun open(path: String) = before("open").let { space.open(path) }
        override fun create(path: String, input: InputStream, length: Long, modified: Long) = before("create").let { space.create(path, input, length, modified) }
        override fun rename(from: String, to: String) = before("rename").let { space.rename(from, to) }
        override fun delete(path: String) = before("delete").let { space.delete(path) }
        override fun remove(path: String) = before("remove").let { space.remove(path) }
        override fun removeFile(path: String) = before("remove").let { space.removeFile(path) }
        override fun discard(path: String) = before("discard").let { space.discard(path) }
        override fun peek(path: String, position: Long, count: Int) = before("peek").let { space.peek(path, position, count) }
        override fun setModified(path: String, time: Long) = before("time").let { space.setModified(path, time) }
        override fun free(path: String) = before("free").let { space.free(path) }
        override fun insisting() = Stepped(space.insisting(), before)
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

    /** Runs [work], the server killed as it tells its [at]th step and started again after; whether it was. */
    private fun killedAt(at: Int, work: (step: () -> Unit) -> Unit): Pair<Boolean, Result<Unit>> {
        var n = 0
        var killed = false
        val result = runCatching {
            work {
                if (!killed && n++ == at) {
                    killed = true
                    server.docker("kill")
                }
            }
        }
        if (killed) server.docker("start")
        awaitServer()
        return killed to result
    }

    @Test
    fun aServerStoppedAtAnyStepOfReplacingLeavesOneWholeBook() {
        // Between the calls, then within the body and its reading back.
        for (inside in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val steps = ArrayList<String>()
                val (killed, result) = killedAt(at) { step ->
                    if (inside) {
                        var heard = 0L
                        replace(progress = { done, _ -> if (done - heard > 600_000) { heard = done; step() } })
                    } else {
                        replace(spaceOf = { p -> Stepped(FileSpaces.of(p)) { what -> steps += what; step() } })
                    }
                }
                assertPutRight("inside $inside, step $at of $steps: $result", result)
                if (!killed) {
                    result.getOrThrow()
                    break
                }
                at++
            }
            println("$server: replacing, inside $inside: $at stops")
        }
    }

    /** A move ends with its source whole or its copy in place; a book it replaces stays, or is replaced whole. */
    @Test
    fun aServerStoppedAtAnyStepOfAMoveLosesNothing() {
        for (out in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val home = tmp.newFolder()
                val mine = File(home, "Mine.cbz").apply { writeBytes(new) }
                val (killed, result) = killedAt(at) { step ->
                    val transfer = Transfer(spaceOf = { p -> FileSpaces.of(p).let { if (it is ShareSpace) Stepped(it) { step() } else it } }, pause = {})
                    if (out) transfer.run("$shelf/Book.cbz", home.path, "Book.cbz", move = true, replace = false)
                    else transfer.run(mine.path, shelf, "Book.cbz", move = true, replace = true)
                }
                val where = "out $out, step $at: $result"
                Transfer.sweep(FileSpaces.of(shelf), shelf, names(), System.currentTimeMillis() + 2 * Transfer.SHARE_COPY_AGE_MS)
                val there = if ("Book.cbz" in names()) bytes("$shelf/Book.cbz") else null
                if (out) {
                    val here = File(home, "Book.cbz").takeIf { it.exists() }?.readBytes()
                    assertTrue(where, here != null || there != null)
                    assertTrue(where, here == null || here.contentEquals(old))
                    assertTrue(where, there == null || there.contentEquals(old))
                    if (result.isFailure) assertNotNull(where, there)
                } else {
                    assertEquals(where, listOf("Book.cbz"), names())
                    assertTrue(where, there.contentEquals(new) || there.contentEquals(old) && mine.exists())
                    if (result.isFailure) assertTrue(where, mine.exists())
                    if (mine.exists()) assertArrayEquals(where, new, mine.readBytes())
                }
                if (!killed) {
                    result.getOrThrow()
                    break
                }
                at++
            }
            println("$server: move, out $out: $at stops")
        }
    }

    /** A server frozen past the wait for an answer may still carry the request out once it wakes. */
    @Test
    fun aServerFrozenAtAnyStepOfReplacingLeavesOneWholeBook() {
        // WebDAV changes are waited on for minutes.
        assumeTrue(server.isSmb)
        var at = 0
        while (true) {
            fresh()
            Remotes.answerMs = 1_000
            var n = 0
            var frozen = false
            val result = runCatching {
                replace(spaceOf = { p ->
                    Stepped(FileSpaces.of(p)) {
                        if (!frozen && n++ == at) {
                            frozen = true
                            server.docker("pause")
                        }
                    }
                })
            }
            if (frozen) server.docker("unpause")
            Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
            awaitServer()
            assertPutRight("step $at: $result", result)
            if (!frozen) {
                result.getOrThrow()
                break
            }
            at++
        }
        println("$server: $at freezes")
    }

    companion object {
        private val SHARES = listOf("books", "readonly", "nodelete", "full", "streams", "encrypted")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun servers(): List<Array<Any>> = LiveServer.all().map { arrayOf(it) }
    }
}
