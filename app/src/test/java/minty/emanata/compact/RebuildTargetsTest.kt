package minty.emanata.compact

import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteStat
import minty.emanata.net.Remotes
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The books a selection of books and folders gives Compact and Make compatible. */
class RebuildTargetsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(path: String) = File(tmp.root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(4))
    }

    @Test
    fun foldersGiveEveryArchiveInsideInNaturalOrderOnce() {
        val loose = file("Loose.cbz")
        file("Series/Vol 10.cbz")
        file("Series/Vol 2.cb7")
        file("Series/Extras/Art.cbr")
        file("Series/cover.jpg")
        file("Series/Reading.pdf")
        file("Series/.cache/Old.cbz")
        file("Series/._Vol 2.cbz")
        val series = File(tmp.root, "Series")
        val got = RebuildTargets.of(listOf(loose), listOf(series, File(series, "Extras")))
        val names = got.map { it.removePrefix(tmp.root.absolutePath + File.separator).replace(File.separatorChar, '/') }
        assertEquals(listOf("Loose.cbz", "Series/Extras/Art.cbr", "Series/Vol 2.cb7", "Series/Vol 10.cbz"), names)
    }

    @Test
    fun aStoppedSearchEndsBeforeTheNextFolder() {
        file("A/1.cbz")
        file("A/B/2.cbz")
        var asked = 0
        org.junit.Assert.assertThrows(java.util.concurrent.CancellationException::class.java) {
            RebuildTargets.of(emptyList(), listOf(File(tmp.root, "A"))) { ++asked > 1 }
        }
        assertEquals(2, asked)
    }

    @Test
    fun aShareGivesItsBooksButNoLinksAndNamesTheFoldersItDidNotList() {
        file("Series/Vol 2.cbz")
        file("Series/~Vol 3.cbz")
        file("Series/Linked/Else.cbz")
        file("Series/Locked/In.cbz")
        file("Series/Extras/Art.cbr")
        val there = FakeRemoteFs(tmp.root)
        val linked = object : RemoteFs by there {
            override fun list(path: String): List<RemoteStat> {
                if (path.endsWith("Locked")) throw RemoteException(RemoteException.Reason.DENIED)
                return there.list(path).map { if (it.name == "Linked") it.copy(isLink = true) else it }
            }

            override fun list(path: String, unread: (name: String) -> Unit) = list(path)
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { linked }
        try {
            val unread = ArrayList<String>()
            val got = RebuildTargets.of(emptyList(), listOf(Remotes.file("/net/s1/Series")), { unread += it.name })
            assertEquals(listOf("/net/s1/Series/Extras/Art.cbr", "/net/s1/Series/Vol 2.cbz"), got)
            assertEquals(listOf("Locked"), unread)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** The rest would be missed without a word. */
    @Test
    fun aFolderItsShareDoesNotListWholeIsNamedAndLeftOut() {
        file("Shelf/One.cbz")
        file("Shelf/Part/Two.cbz")
        file("Shelf/Part/Three.cbz")
        val fake = FakeRemoteFs(tmp.root)
        fake.untold += "Three.cbz"
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        try {
            val unread = ArrayList<String>()
            assertEquals(listOf("/net/s1/Shelf/One.cbz"), RebuildTargets.of(emptyList(), listOf(Remotes.file("/net/s1/Shelf")), { unread += it.name }))
            assertEquals(listOf("Part"), unread)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** As Samba lists links to folders. */
    @Test
    fun aFolderAShareCallsALinkOnlyWhenAskedIsLeftOut() {
        file("Shelf/One.cbz")
        file("Shelf/Link/Two.cbz")
        val fake = FakeRemoteFs(tmp.root)
        fake.links += "Shelf/Link"
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        try {
            assertEquals(listOf("/net/s1/Shelf/One.cbz"), RebuildTargets.of(emptyList(), listOf(Remotes.file("/net/s1/Shelf"))))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun anEmptyOrMissingFolderGivesNothing() {
        val empty = File(tmp.root, "Empty").apply { mkdirs() }
        assertEquals(emptyList<String>(), RebuildTargets.of(emptyList(), listOf(empty, File(tmp.root, "Gone"))))
    }
}
