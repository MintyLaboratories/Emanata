package minty.emanata.net

import minty.emanata.files.Transfer
import minty.emanata.net.FakeSmbServer.Answer
import minty.emanata.net.FakeSmbServer.Drop
import minty.emanata.testing.Waits
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Changes to SMB shares by the real client against [FakeSmbServer] on the loopback, serving a local folder. */
class SmbFsWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val limit: Timeout = Timeout(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)

    private lateinit var dir: File
    private lateinit var files: FakeSmbFiles
    private lateinit var server: FakeSmbServer
    private lateinit var fs: SmbFs

    @Before
    fun setUp() {
        dir = tmp.newFolder("share")
        files = FakeSmbFiles(dir)
        server = FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { Answer() }, files = files)
        fs = SmbFs(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret"))
    }

    @After
    fun tearDown() {
        fs.close()
        server.close()
    }

    private fun create(path: String, bytes: ByteArray) = fs.create(path, ByteArrayInputStream(bytes), bytes.size.toLong())

    @Test
    fun writesReadsListsRenamesAndDeletes() {
        fs.mkdir("Shelf")
        val bytes = Random(1).nextBytes(2_500_000)
        create("Shelf/Zażółć 1.cbz", bytes)
        assertArrayEquals(bytes, File(dir, "Shelf/Zażółć 1.cbz").readBytes())
        assertEquals(2_500_000L, fs.stat("Shelf/Zażółć 1.cbz")!!.size)
        fs.open("Shelf/Zażółć 1.cbz").use { input ->
            assertEquals(2_500_000L, input.length)
            val back = ByteArray(bytes.size)
            assertEquals(bytes.size, input.readFully(0, back, 0, back.size))
            assertArrayEquals(bytes, back)
        }
        fs.rename("Shelf/Zażółć 1.cbz", "Shelf/b.cbz")
        create("empty.cbz", ByteArray(0))
        assertEquals(listOf("Shelf", "empty.cbz"), fs.list("").map { it.name }.sorted())
        assertEquals(listOf("b.cbz"), fs.list("Shelf").map { it.name })
        assertNull(fs.stat("Shelf/Zażółć 1.cbz"))
        fs.remove("empty.cbz")
        fs.delete("Shelf")
        assertEquals(0, dir.list()!!.size)
        assertEquals(3_000_000_000L / 4096 * 4096, fs.space()!!.first)
    }

    /** A move deletes its source once the copy is written: the server has it on its disk by then. */
    @Test
    fun whatIsWrittenIsFlushedOnTheWayAndBeforeItIsClosed() {
        create("a.cbz", ByteArray(130 shl 20))
        val steps = server.events.filter { it.endsWith(" a.cbz") }
        val written = steps.joinToString(" ") { it.substringBefore(' ') }.split("flush").map { part -> part.split(' ').count { it == "write" } }
        assertEquals("$written", 4, written.size)
        // Of 130 MB, 64, 64, the rest, then nothing.
        assertEquals("$written", listOf(written[0], written[0], written[0] / 32, 0), written)
        assertTrue("$written", written[0] >= 64)
        assertEquals("close a.cbz", steps.last())
    }

    @Test
    fun aServerThatFlushesNothingTakesFilesButOneThatFailsToDoesNot() {
        files.refuse = { if (it == "flush a.cbz") FakeSmbFiles.NOT_SUPPORTED else null }
        create("a.cbz", ByteArray(5))
        assertEquals(5L, File(dir, "a.cbz").length())
        files.refuse = { if (it == "flush b.cbz") FakeSmbFiles.DISK_FULL else null }
        assertEquals(ChangeRefused.Why.FULL, assertThrows(ChangeRefused::class.java) { create("b.cbz", ByteArray(5)) }.why)
    }

    @Test
    fun aFileTakesTheTimeItIsGiven() {
        create("a.cbz", ByteArray(3))
        fs.setModified("a.cbz", 1_600_000_000_000L)
        assertEquals(1_600_000_000_000L, File(dir, "a.cbz").lastModified())
        assertEquals(1_600_000_000_000L, fs.stat("a.cbz")!!.modified)
        assertEquals(3L, File(dir, "a.cbz").length())
    }

    @Test
    fun aTakenNameIsNeverWrittenOver() {
        create("a.cbz", ByteArray(3))
        create("b.cbz", ByteArray(4))
        for (change in listOf<() -> Unit>({ create("b.cbz", ByteArray(5)) }, { fs.rename("a.cbz", "b.cbz") }, { fs.mkdir("b.cbz") })) {
            assertEquals(ChangeRefused.Why.TAKEN, assertThrows(ChangeRefused::class.java) { change() }.why)
        }
        assertEquals(4L, File(dir, "b.cbz").length())
        fs.rename("a.cbz", "A.cbz")
        assertEquals(listOf("A.cbz", "b.cbz"), dir.list()!!.sorted())
    }

    @Test
    fun aFileNeverTakesAFoldersPlace() {
        fs.mkdir("Shelf")
        assertEquals(ChangeRefused.Why.TAKEN, assertThrows(ChangeRefused::class.java) { create("Shelf", ByteArray(5)) }.why)
        assertTrue(File(dir, "Shelf").isDirectory)
    }

    /** Samba lists a link to a folder as that folder: what it points to stays. */
    @Test
    fun deletingAFolderNeverReachesThroughALinkInIt() {
        for (folder in listOf("Series", "Series/Inner", "Series/Link")) fs.mkdir(folder)
        create("Series/Inner/a.cbz", ByteArray(3))
        create("Series/Link/Elsewhere.cbz", ByteArray(4))
        files.links += "Series/Link"
        assertTrue(fs.isLink("Series/Link"))
        assertFalse(fs.isLink("Series/Inner"))
        assertFalse(fs.list("Series").any { it.isLink })
        fs.delete("Series/Inner")
        fs.delete("Series")
        // The link went; the folder standing in for what it pointed to did not.
        assertEquals(emptySet<String>(), files.links)
        assertEquals(4L, File(dir, "Series/Link/Elsewhere.cbz").length())
    }

    /** Windows lists both as reparse points; only their tags tell a link from a file kept once for several. */
    @Test
    fun aDeduplicatedFileIsNoLinkAndALinksOwnSizeIsNotItsFiles() {
        fs.mkdir("Series")
        create("Series/Kept.cbz", ByteArray(3))
        create("Series/Link.cbz", ByteArray(4))
        create("Series/Stored.cbz", ByteArray(5))
        files.tags["Series/Link.cbz"] = FakeSmbFiles.LINK_TAG
        files.tags["Series/Stored.cbz"] = FakeSmbFiles.DEDUPLICATED_TAG
        val listed = fs.list("Series").sortedBy { it.name }
        assertEquals(listOf(false, true, false), listed.map { it.isLink })
        assertEquals(listOf(3L, -1L, 5L), listed.map { it.size })
        assertEquals(listOf(false, false), listOf("Link", "Stored").map { fs.stat("Series/$it.cbz")!!.isLink })
        val device = tmp.newFolder("device")
        Remotes.serve(listOf(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "", ""))) { fs }
        try {
            val copied = Transfer().run("/net/s1/Series", device.path, "Series", move = false, replace = false)
            assertEquals(listOf("Kept.cbz", "Stored.cbz"), File(copied.path).list()!!.sorted())
            Transfer().run("/net/s1/Series/Stored.cbz", device.path, "Stored.cbz", move = true, replace = false)
            assertEquals(5L, File(device, "Stored.cbz").length())
            assertFalse(File(dir, "Series/Stored.cbz").exists())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** A folder is asked itself whether it is a link, which tells no tag. */
    @Test
    fun filesAndFoldersTieredToACloudAreNoLinks() {
        for (folder in listOf("Series", "Series/Tiered", "Series/Linked")) fs.mkdir(folder)
        create("Series/Tiered/a.cbz", ByteArray(3))
        create("Series/Linked/b.cbz", ByteArray(4))
        files.tags["Series/Tiered"] = FakeSmbFiles.TIERED_FOLDER_TAG
        files.tags["Series/Tiered/a.cbz"] = FakeSmbFiles.TIERED_TAG
        files.tags["Series/Linked"] = FakeSmbFiles.LINK_TAG
        files.links += "Series/Linked"
        assertEquals(mapOf("Tiered" to false, "Linked" to true), fs.list("Series").associate { it.name to it.isLink })
        assertEquals(listOf(false, true), listOf("Tiered", "Linked").map { fs.isLink("Series/$it") })
        Remotes.serve(listOf(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "", ""))) { fs }
        try {
            val copied = File(Transfer().run("/net/s1/Series", tmp.newFolder("device").path, "Series", move = false, replace = false).path)
            assertEquals(listOf("Tiered", "Tiered/a.cbz"), copied.walk().drop(1).map { it.relativeTo(copied).path.replace('\\', '/') }.toList())
            assertEquals(3L, File(copied, "Tiered/a.cbz").length())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun aLinkIsRenamedAndDeletedAsItself() {
        create("Link.cbz", ByteArray(4))
        files.links += "Link.cbz"
        fs.rename("Link.cbz", "Named.cbz")
        assertEquals(setOf("Named.cbz"), files.links.toSet())
        create("Named.cbz", ByteArray(5))
        fs.remove("Named.cbz")
        assertEquals(emptySet<String>(), files.links)
        assertEquals(listOf("Link.cbz", "Named.cbz"), dir.list()!!.sorted())
    }

    @Test
    fun aFileMarkedReadOnlyIsDeletedAllTheSame() {
        for (name in listOf("a.cbz", "b.cbz")) create(name, ByteArray(4))
        files.marked += listOf("a.cbz", "b.cbz")
        fs.remove("a.cbz")
        assertEquals(listOf("b.cbz"), dir.list()!!.toList())
        // The mark is not taken off, or is not why.
        files.refuse = { if (it.startsWith("mark")) FakeSmbFiles.CANNOT_DELETE else null }
        assertEquals(ChangeRefused.Why.NO_DELETE, assertThrows(ChangeRefused::class.java) { fs.remove("b.cbz") }.why)
        assertEquals(listOf("b.cbz"), dir.list()!!.toList())
    }

    @Test
    fun aFileKnownToBeOneIsOpenedOnceToBeDeleted() {
        create("a.cbz", ByteArray(4))
        val asked = ArrayList<String>()
        files.refuse = { asked += it; null }
        fs.removeFile("a.cbz")
        assertEquals(listOf("open a.cbz"), asked.filter { it.startsWith("open") })
        assertEquals(0, dir.list()!!.size)
    }

    /** On a server with streams, `a.cbz: 1` would be written into `a.cbz`, listed nowhere. */
    @Test
    fun namesTheShareCannotHoldAreNeverSent() {
        create("a.cbz", ByteArray(3))
        val asked = ArrayList<String>()
        files.refuse = { asked += it; null }
        for (name in listOf("a.cbz: 1", "a?", "a*", "a<b", "a>b", "a|b", "a\"b", "a\\b", "a\tb", "a.", "a ")) {
            for (change in listOf<() -> Unit>({ create(name, ByteArray(5)) }, { fs.mkdir(name) }, { fs.copy("a.cbz", name) {} }, { fs.checkName("Shelf/$name") })) {
                val e = assertThrows(name, ChangeRefused::class.java) { change() }
                assertEquals(ChangeRefused.Why.BAD_NAME, e.why)
                assertEquals(name, e.name)
            }
            // An item set aside goes back under any name it may have had.
            if (name != "a." && name != "a ") assertEquals(ChangeRefused.Why.BAD_NAME, assertThrows(ChangeRefused::class.java) { fs.rename("a.cbz", name) }.why)
        }
        assertEquals(emptyList<String>(), asked)
        for (name in listOf("a.b.cbz", ".a", " a", "Zażółć & 100% #1.cbz")) fs.checkName(name)
    }

    /** A name too long, say. */
    @Test
    fun aNameTheServerTurnsDownIsNamed() {
        create("a.cbz", ByteArray(3))
        files.refuse = { if ("long" in it || it.startsWith("rename")) FakeSmbFiles.NAME_INVALID else null }
        for (change in listOf<() -> Unit>({ create("long.cbz", ByteArray(5)) }, { fs.mkdir("long.cbz") }, { fs.rename("a.cbz", "long.cbz") })) {
            val e = assertThrows(ChangeRefused::class.java) { change() }
            assertEquals(ChangeRefused.Why.BAD_NAME, e.why)
            assertEquals("long.cbz", e.name)
        }
        // Nothing is there, nor can be.
        assertNull(fs.stat("long.cbz"))
    }

    @Test
    fun refusedChangesSayWhyAndLeaveReadingAlone() {
        create("a.cbz", ByteArray(3))
        files.refuse = { if (it == "open b.cbz" || it.startsWith("rename")) FakeSmbFiles.ACCESS_DENIED else null }
        for (change in listOf<() -> Unit>({ create("b.cbz", ByteArray(5)) }, { fs.rename("a.cbz", "c.cbz") })) {
            val e = assertThrows(RemoteException::class.java) { change() }
            assertEquals(RemoteException.Reason.DENIED, e.reason)
            assertFalse(e.lasting)
        }
        files.refuse = { if (it.startsWith("write")) FakeSmbFiles.DISK_FULL else null }
        assertEquals(ChangeRefused.Why.FULL, assertThrows(ChangeRefused::class.java) { create("d.cbz", ByteArray(5)) }.why)
        assertEquals(3L, fs.stat("a.cbz")!!.size)
    }

    @Test
    fun aFileTheServerCannotStoreOnClosingFails() {
        files.refuse = { if (it == "close a.cbz") FakeSmbFiles.DISK_FULL else null }
        assertEquals(ChangeRefused.Why.FULL, assertThrows(ChangeRefused::class.java) { create("a.cbz", ByteArray(5)) }.why)
        files.refuse = { null }
        server.drop = { if (it == "close b.cbz") Drop.BEFORE else Drop.NONE }
        assertEquals(RemoteException.Reason.UNREACHABLE, assertThrows(RemoteException::class.java) { create("b.cbz", ByteArray(5)) }.reason)
    }

    /** A write is never repeated: what it reads from is used up. */
    @Test
    fun aWriteTheConnectionDroppedOnFails() {
        var writes = 0
        server.drop = { if (it.startsWith("write") && ++writes == 2) Drop.BEFORE else Drop.NONE }
        val e = assertThrows(RemoteException::class.java) { create("a.cbz", ByteArray(3_000_000)) }
        assertEquals(RemoteException.Reason.UNREACHABLE, e.reason)
        assertEquals(2, writes)
        assertTrue(File(dir, "a.cbz").length() < 3_000_000)
    }

    @Test
    fun aRenameWhoseAnswerWasLostIsNotMadeTwice() {
        create("a.cbz", ByteArray(3))
        var renames = 0
        server.drop = { if (it.startsWith("rename") && renames++ == 0) Drop.AFTER else Drop.NONE }
        fs.rename("a.cbz", "b.cbz")
        assertEquals(1, renames)
        assertEquals(listOf("b.cbz"), dir.list()!!.toList())
    }

    @Test
    fun aRenameTheConnectionDroppedOnIsMadeAgain() {
        create("a.cbz", ByteArray(3))
        var renames = 0
        server.drop = { if (it.startsWith("rename") && renames++ == 0) Drop.BEFORE else Drop.NONE }
        fs.rename("a.cbz", "b.cbz")
        assertEquals(2, renames)
        assertEquals(listOf("b.cbz"), dir.list()!!.toList())
    }
}
