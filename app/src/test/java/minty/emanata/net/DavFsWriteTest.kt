package minty.emanata.net

import minty.emanata.data.Presence
import minty.emanata.data.PresenceCheck
import minty.emanata.files.FileProblem
import minty.emanata.files.ShareSpace
import minty.emanata.files.Transfer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlin.random.Random

/** Changes to WebDAV shares against a server on this machine: MKCOL, PUT, MOVE, COPY, DELETE. */
class DavFsWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var server: FakeDavServer
    private lateinit var fs: DavFs

    @Before
    fun setUp() {
        dir = tmp.newFolder("share")
        server = FakeDavServer(dir)
        fs = DavFs(server.share())
    }

    @After
    fun tearDown() {
        fs.close()
        server.close()
    }

    @Test
    fun makesFoldersAndWritesFilesOnlyWhereNothingIs() {
        fs.mkdir("New Folder")
        assertTrue(File(dir, "New Folder").isDirectory)
        assertEquals("/dav/New%20Folder/", server.paths("MKCOL").single())
        val bytes = Random(1).nextBytes(300_000)
        fs.create("New Folder/a #1.cbz", ByteArrayInputStream(bytes), bytes.size.toLong())
        assertArrayEquals(bytes, File(dir, "New Folder/a #1.cbz").readBytes())
        val put = server.requests.single { it.method == "PUT" }
        assertEquals("*", put.getHeader("If-None-Match"))
        expectFailure { fs.create("New Folder/a #1.cbz", ByteArrayInputStream(ByteArray(3)), 3) }
        assertArrayEquals(bytes, File(dir, "New Folder/a #1.cbz").readBytes())
        expectFailure { fs.mkdir("New Folder") }
    }

    @Test
    fun aTakenNameIsRefusedWhereTheServerWouldWriteOverIt() {
        server.overwrites = true
        File(dir, "a.cbz").writeBytes(ByteArray(5))
        File(dir, "Folder").mkdirs()
        for (change in listOf<() -> Unit>(
            { fs.create("a.cbz", ByteArrayInputStream(ByteArray(3)), 3) }, { fs.create("Folder", ByteArrayInputStream(ByteArray(3)), 3) },
            { fs.mkdir("Folder") }, { fs.mkdir("a.cbz") }
        )) {
            try {
                change()
                fail("no failure")
            } catch (e: ChangeRefused) {
                assertEquals(ChangeRefused.Why.TAKEN, e.why)
            }
        }
        assertEquals(5L, File(dir, "a.cbz").length())
    }

    /** Listings leave names with a backslash out: such a book would seem lost. */
    @Test
    fun namesListingsLeaveOutAreNeverSent() {
        File(dir, "a.cbz").writeBytes(ByteArray(5))
        for (change in listOf<() -> Unit>(
            { fs.create("x\\y.cbz", ByteArrayInputStream(ByteArray(3)), 3) }, { fs.mkdir("x\\y.cbz") },
            { fs.rename("a.cbz", "x\\y.cbz") }, { fs.copy("a.cbz", "x\\y.cbz") {} }
        )) {
            try {
                change()
                fail("no failure")
            } catch (e: ChangeRefused) {
                assertEquals(ChangeRefused.Why.BAD_NAME, e.why)
                assertEquals("x\\y.cbz", e.name)
            }
        }
        assertEquals(0, server.requests.size)
        fs.checkName("What: is * this?.cbz")
    }

    /** 405 answers a folder made where one is, and any change a server does not take: only the first is a taken name. */
    @Test
    fun aServerWithoutFolderMakingIsReadOnly() {
        server.changeAnswer = 405
        try {
            fs.mkdir("New")
            fail("no failure")
        } catch (e: ChangeRefused) {
            assertEquals(ChangeRefused.Why.READ_ONLY, e.why)
        }
    }

    @Test
    fun renamesWithoutOverwritingAndNeverFollowsRedirects() {
        File(dir, "old.cbz").writeBytes(ByteArray(10))
        File(dir, "taken.cbz").writeBytes(ByteArray(3))
        File(dir, "Folder").mkdirs()
        fs.rename("old.cbz", "Folder/new name.cbz")
        assertTrue(File(dir, "Folder/new name.cbz").isFile)
        assertFalse(File(dir, "old.cbz").exists())
        val move = server.requests.single { it.method == "MOVE" }
        assertEquals("F", move.getHeader("Overwrite"))
        assertTrue(move.getHeader("Destination")!!.endsWith("/dav/Folder/new%20name.cbz"))
        expectFailure { fs.rename("Folder/new name.cbz", "taken.cbz") }
        assertEquals(3L, File(dir, "taken.cbz").length())
        // A folder moves by its folder address.
        fs.rename("Folder", "Moved")
        assertTrue(File(dir, "Moved/new name.cbz").isFile)
        assertTrue(server.paths("MOVE").last().endsWith("/dav/Folder/"))
    }

    @Test
    fun deletesFoldersWithAllInside() {
        File(dir, "Series/Inner").mkdirs()
        File(dir, "Series/Inner/001.cbz").writeBytes(ByteArray(5))
        fs.delete("Series")
        assertFalse(File(dir, "Series").exists())
        try {
            fs.delete("Series")
            fail("no failure")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.MISSING, e.reason)
        }
    }

    /** DELETE takes a folder with everything inside: also what the server lists without telling of it. */
    @Test
    fun aFolderHoldingWhatTheServerDoesNotTellOfIsNotRemoved() {
        File(dir, "Series").mkdirs()
        File(dir, "Series/002.cbz").writeBytes(ByteArray(5_000))
        server.unread["002.cbz"] = 403
        expectFailure { fs.remove("Series") }
        assertTrue(File(dir, "Series/002.cbz").isFile)
        // One the server says is gone, as a link to nothing, keeps no folder.
        server.unread["002.cbz"] = 404
        fs.remove("Series")
        assertFalse(File(dir, "Series").exists())
    }

    /** A copy lacks what the server does not tell of; a move would delete it, and a cut listing does not name it. */
    @Test
    fun aFolderTheServerDoesNotListWholeIsCopiedWithoutWhatItNamesButNotMoved() {
        for (name in listOf("001.cbz", "002.cbz")) File(dir, "Series/$name").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(5_000)) }
        val device = tmp.newFolder("device")
        fun refused(move: Boolean, replace: Boolean = false): String {
            val there = device.list()!!.toList()
            val e = assertThrows(FileProblem::class.java) { Transfer().run("/net/d1/Series", device.path, "Series", move, replace) }
            assertEquals(FileProblem.Kind.NOT_READ, e.kind)
            assertEquals(there, device.list()!!.toList())
            assertEquals(listOf("001.cbz", "002.cbz"), File(dir, "Series").list()!!.sorted())
            return e.name
        }
        Remotes.serve(listOf(server.share())) { fs }
        try {
            server.unread["002.cbz"] = 403
            assertEquals("002.cbz", refused(move = true))
            val part = Transfer().run("/net/d1/Series", device.path, "Series", move = false, replace = false)
            assertEquals(listOf("002.cbz"), part.missing)
            assertEquals(listOf("001.cbz"), File(part.path).list()!!.toList())
            // What it would replace may hold what the copy lacks.
            File(part.path, "002.cbz").writeBytes(ByteArray(10))
            assertEquals("002.cbz", refused(move = false, replace = true))
            assertEquals(listOf("001.cbz", "002.cbz"), File(part.path).list()!!.sorted())
            File(part.path).deleteRecursively()
            // Nothing else is there to copy.
            server.unread["001.cbz"] = 403
            assertEquals("001.cbz", refused(move = false))
            server.unread.clear()
            server.cutsShort = true
            assertEquals("Series", refused(move = false))
            assertEquals("Share D", assertThrows(FileProblem::class.java) { ShareSpace.wholeOf("/net/d1") }.name)
            server.cutsShort = false
            // One the server says is gone holds up nothing.
            File(dir, "Series/003.cbz").writeBytes(ByteArray(10))
            server.unread["003.cbz"] = 404
            val copied = Transfer().run("/net/d1/Series", device.path, "Series", move = false, replace = false)
            assertEquals(listOf("001.cbz", "002.cbz"), File(copied.path).list()!!.sorted())
            assertEquals(emptyList<String>(), copied.missing)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Its listing names all but one: only asking for that one tells. */
    @Test
    fun aBookTheServerListsWithAnErrorIsNotMissing() {
        File(dir, "001.cbz").writeBytes(ByteArray(10))
        File(dir, "002.cbz").writeBytes(ByteArray(10))
        Remotes.serve(listOf(server.share())) { fs }
        try {
            val presence = PresenceCheck.live { true }
            server.unread["002.cbz"] = 403
            assertEquals(listOf("001.cbz"), Remotes.list("/net/d1").map { it.name })
            assertFalse(presence.quick("/net/d1/002.cbz").missing)
            // Nor when it is all the server tells of the book alone.
            server.unreadAlone = true
            for (status in listOf(403, 500)) {
                server.unread["002.cbz"] = status
                assertEquals(Presence.UNREACHABLE, presence.stat("/net/d1/002.cbz").presence)
                assertFalse(Remotes.unreachable("d1"))
            }
            server.unread["002.cbz"] = 404
            assertTrue(presence.stat("/net/d1/002.cbz").missing)
            // Listed again without it, it is asked for before it counts as gone.
            Remotes.list("/net/d1")
            val listed = presence.quick("/net/d1/002.cbz")
            assertEquals(Presence.MISSING, listed.presence)
            assertFalse(listed.missing)
            assertTrue(presence.asks("/net/d1/002.cbz", listed))
            assertTrue(presence.stat("/net/d1/002.cbz").missing)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Looked at as it is found, once read, and before it goes. */
    @Test
    fun aFileMovedOffTheShareIsNotAskedForAgainToBeDeleted() {
        File(dir, "a.cbz").writeBytes(ByteArray(5_000) { it.toByte() })
        Remotes.serve(listOf(server.share())) { fs }
        try {
            val moved = Transfer().run("/net/d1/a.cbz", tmp.newFolder("device").path, "a.cbz", move = true, replace = false)
            assertEquals(5_000L, File(moved.path).length())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
        assertFalse(File(dir, "a.cbz").exists())
        assertEquals(listOf("PROPFIND", "GET", "PROPFIND", "PROPFIND", "DELETE"), server.requests.map { it.method })
    }

    @Test
    fun copiesOnTheServerWhenItCan() {
        File(dir, "a.cbz").writeBytes(ByteArray(10) { it.toByte() })
        assertTrue(fs.copy("a.cbz", "b.cbz") {})
        assertArrayEquals(File(dir, "a.cbz").readBytes(), File(dir, "b.cbz").readBytes())
        assertEquals("0", server.requests.single { it.method == "COPY" }.getHeader("Depth"))
        server.noCopy = true
        assertFalse(fs.copy("a.cbz", "c.cbz") {})
        assertFalse(File(dir, "c.cbz").exists())
        // Refused by a rule or by a proxy in front: copied through the device.
        server.noCopy = false
        for (code in listOf(403, 502)) {
            server.copyAnswer = code
            assertFalse(fs.copy("a.cbz", "c.cbz") {})
        }
        server.copyAnswer = null
        assertFalse(File(dir, "c.cbz").exists())
    }

    @Test
    fun changesAreWaitedOnLongerThanReads() {
        assertTrue(DavFs.CHANGE_WAIT_MS >= 5 * 60_000L)
        // A 5 GB copy is waited on for over 13 minutes.
        assertTrue(DavFs.copyWaitMs(5_000_000_000L) > 13 * 60_000L)
        assertEquals(DavFs.CHANGE_WAIT_MS, DavFs.copyWaitMs(0))
    }

    @Test
    fun aReadOnlyShareTurnsChangesDownWithoutLockingTheShare() {
        server.readOnly = true
        try {
            fs.mkdir("x")
            fail("no failure")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.DENIED, e.reason)
            assertFalse(e.lasting)
        }
    }

    @Test
    fun aChangeAskingForASignInLeavesReadingAlone() {
        File(dir, "a.cbz").writeBytes(ByteArray(10))
        server.changeAnswer = 401
        for (change in listOf<() -> Unit>(
            { fs.mkdir("x") }, { fs.create("b.cbz", ByteArrayInputStream(ByteArray(3)), 3) }, { fs.rename("a.cbz", "b.cbz") },
            { fs.delete("a.cbz") }, { fs.remove("a.cbz") }, { fs.copy("a.cbz", "b.cbz") {} }
        )) {
            try {
                change()
                fail("no failure")
            } catch (e: RemoteException) {
                assertEquals(RemoteException.Reason.DENIED, e.reason)
                assertFalse(e.lasting)
            }
        }
    }

    /** A sign-in turned down on a read still holds until the user retries: trying again could lock the account. */
    @Test
    fun aReadTurnedDownStaysTurnedDown() {
        server.password = "other"
        try {
            fs.stat("a.cbz")
            fail("no failure")
        } catch (e: RemoteException) {
            assertTrue(e.lasting)
        }
    }

    @Test
    fun refusedChangesSayWhy() {
        File(dir, "a.cbz").writeBytes(ByteArray(10))
        for ((code, why) in listOf(405 to ChangeRefused.Why.READ_ONLY, 413 to ChangeRefused.Why.TOO_LARGE, 507 to ChangeRefused.Why.FULL, 423 to ChangeRefused.Why.IN_USE)) {
            server.changeAnswer = code
            try {
                fs.delete("a.cbz")
                fail("no failure")
            } catch (e: ChangeRefused) {
                assertEquals(why, e.why)
            }
        }
        server.changeAnswer = null
        File(dir, "b.cbz").writeBytes(ByteArray(3))
        try {
            fs.rename("a.cbz", "b.cbz")
            fail("no failure")
        } catch (e: ChangeRefused) {
            assertEquals(ChangeRefused.Why.TAKEN, e.why)
        }
    }

    @Test
    fun aFailingSourceOrCancelingPassesThroughUnchanged() {
        val failing = object : InputStream() {
            var n = 0
            override fun read(): Int = if (n++ < 1000) 1 else throw IOException("source broke")
        }
        try {
            fs.create("a.cbz", failing, 5000)
            fail("no failure")
        } catch (e: IOException) {
            assertFalse(e is RemoteException)
            assertEquals("source broke", e.message)
        }
        val canceled = object : InputStream() {
            override fun read(): Int = throw CancellationException("stop")
        }
        try {
            fs.create("b.cbz", canceled, 10)
            fail("no failure")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    private fun expectFailure(block: () -> Unit) {
        try {
            block()
            fail("no failure")
        } catch (e: IOException) {
            // Expected.
        }
    }
}
