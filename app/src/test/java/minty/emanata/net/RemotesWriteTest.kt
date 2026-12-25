package minty.emanata.net

import minty.emanata.data.BookIdBytes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/** Changes to shares through [Remotes]: what was remembered of the places changed is forgotten. */
class RemotesWriteTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var fake: FakeRemoteFs

    @Before
    fun setUp() {
        dir = tmp.newFolder("share")
        File(dir, "Series").mkdirs()
        File(dir, "Series/001.cbz").writeBytes(ByteArray(10))
        fake = FakeRemoteFs(dir)
        Remotes.serve(listOf(FakeRemoteFs.share()), tmp.newFolder("listings")) { fake }
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @Test
    fun renamingForgetsTheOldPlaceAndBothFoldersListings() {
        Remotes.list("/net/s1")
        Remotes.list("/net/s1/Series")
        assertNotNull(Remotes.cachedStat("/net/s1/Series/001.cbz"))
        Remotes.mkdir("/net/s1/Other")
        Remotes.rename("/net/s1/Series/001.cbz", "/net/s1/Other/001.cbz")
        assertNull(Remotes.cachedStat("/net/s1/Series/001.cbz"))
        assertNull(Remotes.cachedList("/net/s1/Series"))
        assertNull(Remotes.cachedList("/net/s1"))
        assertEquals(listOf("001.cbz"), Remotes.list("/net/s1/Other").map { it.name })
    }

    /** A new file may have the size and time of the one before: read anew. */
    @Test
    fun theEndsReadOfAFileAreForgottenAsItChanges() {
        val path = "/net/s1/Series/001.cbz"
        val changes = listOf<() -> Unit>(
            { Remotes.rename(path, "/net/s1/a.cbz") }, { Remotes.create(path, ByteArrayInputStream(ByteArray(10)), 10) },
            { Remotes.remove(path) }, { Remotes.delete("/net/s1/Series") }
        )
        for (change in changes) {
            FileEnds.put(path, 10, 5, 5, ByteArray(BookIdBytes.length(10)))
            FileEnds.put("/net/s1/Series 2/001.cbz", 10, 5, 5, ByteArray(BookIdBytes.length(10)))
            assertNotNull(FileEnds.head(path, 10, 5, 4))
            change()
            assertNull(FileEnds.head(path, 10, 5, 4))
        }
        assertNotNull(FileEnds.head("/net/s1/Series 2/001.cbz", 10, 5, 4))
    }

    @Test
    fun writesAndDeletes() {
        Remotes.create("/net/s1/new.cbz", ByteArrayInputStream(ByteArray(7)), 7)
        assertEquals(7L, Remotes.stat("/net/s1/new.cbz")?.size)
        Remotes.list("/net/s1/Series")
        Remotes.delete("/net/s1/Series")
        assertNull(Remotes.cachedList("/net/s1/Series"))
        assertNull(Remotes.stat("/net/s1/Series"))
        assertTrue(File(dir, "new.cbz").isFile)
    }

    @Test
    fun neverDeletesOrRenamesAShareOrAcrossShares() {
        for (change in listOf<() -> Unit>(
            { Remotes.delete("/net/s1") },
            { Remotes.rename("/net/s1", "/net/s1/x") },
            { Remotes.rename("/net/s1/Series", "/net/s2/Series") }
        )) {
            try {
                change()
                fail("no failure")
            } catch (e: IllegalArgumentException) {
                // Expected.
            }
        }
        assertTrue(File(dir, "Series").isDirectory)
    }

    @Test
    fun aWriteAskingForASignInLeavesTheShareReadable() {
        FakeDavServer(dir).use { server ->
            Remotes.serve(listOf(server.share("d1"))) { DavFs(it) }
            server.changeAnswer = 401
            try {
                Remotes.create("/net/d1/new.cbz", ByteArrayInputStream(ByteArray(7)), 7)
                fail("no failure")
            } catch (e: RemoteException) {
                assertEquals(RemoteException.Reason.DENIED, e.reason)
            }
            assertEquals(listOf("Series"), Remotes.list("/net/d1").map { it.name })
        }
    }

    @Test
    fun aReadOnlyShareStaysBrowsable() {
        fake.readOnly = true
        try {
            Remotes.mkdir("/net/s1/x")
            fail("no failure")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.DENIED, e.reason)
        }
        assertEquals(listOf("Series"), Remotes.list("/net/s1").map { it.name })
    }
}
