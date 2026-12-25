package minty.emanata.files

import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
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
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.text.Normalizer
import java.util.concurrent.CancellationException
import kotlin.random.Random

/** Copying and moving within the device, onto a share and back: checks, side names, canceling, replacing. */
class TransferTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var device: File
    private lateinit var shareDir: File
    private lateinit var fake: FakeRemoteFs

    @Before
    fun setUp() {
        device = tmp.newFolder("device")
        shareDir = tmp.newFolder("share")
        fake = FakeRemoteFs(shareDir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun write(f: File, size: Int, seed: Int = size): ByteArray {
        f.parentFile!!.mkdirs()
        return Random(seed).nextBytes(size).also { f.writeBytes(it) }
    }

    /** [rel] on the device, in the device's own form. */
    private fun p(rel: String) = File(device, rel).path

    /** Names in [dir], side names included. */
    private fun names(dir: File) = dir.list()!!.sorted()

    @Test
    fun copiesAFileUnderASideNameThenRenamesIt() {
        val bytes = write(File(device, "A/book.cbz"), 3_000_000)
        File(device, "B").mkdirs()
        val seen = ArrayList<Long>()
        var total = 0L
        val result = Transfer(progress = { d, t -> seen += d; total = t }).run(p("A/book.cbz"), p("B"), "book.cbz", move = false, replace = false)
        assertEquals(p("B/book.cbz"), result.path)
        assertArrayEquals(bytes, File(device, "B/book.cbz").readBytes())
        assertTrue(File(device, "A/book.cbz").isFile)
        assertEquals(listOf("book.cbz"), names(File(device, "B")))
        assertEquals(3_000_000L, total)
        assertEquals(total, seen.last())
    }

    @Test
    fun aReadOnlyTargetFolderIsToldByTheItemsOwnName() {
        write(File(device, "a.cbz"), 10)
        write(File(device, "Series/1.cbz"), 10)
        write(File(shareDir, "far.cbz"), 10)
        val card = File(device, "Card").apply { mkdirs() }
        // Too long for any file system: making its side name fails, as on a read-only card.
        val name = "b".repeat(300)
        DeviceSpace.canWrite = { it != card }
        try {
            for ((source, move) in listOf(p("a.cbz") to false, p("Series") to false, "/net/s1/far.cbz" to true)) {
                val e = assertThrows(source, FileProblem::class.java) {
                    Transfer(pause = {}).run(source, card.path, name, move = move, replace = false)
                }
                assertEquals(source, FileProblem.Kind.READ_ONLY to name, e.kind to e.name)
            }
        } finally {
            DeviceSpace.canWrite = { it.canWrite() }
        }
        assertTrue(File(shareDir, "far.cbz").isFile)
        assertEquals(emptyList<String>(), names(card))
    }

    @Test
    fun keepsTheModificationTimeOfDeviceCopies() {
        write(File(device, "a.cbz"), 10)
        File(device, "a.cbz").setLastModified(1_600_000_000_000L)
        File(device, "B").mkdirs()
        Transfer().run(p("a.cbz"), p("B"), "a.cbz", move = false, replace = false)
        assertEquals(1_600_000_000_000L, File(device, "B/a.cbz").lastModified())
    }

    @Test
    fun foldersCopiedToTheDeviceKeepTheirTimesToo() {
        write(File(device, "Series/Extras/a.cbz"), 10)
        val extras = File(device, "Series/Extras").apply { setLastModified(1_600_000_000_000L) }
        extras.parentFile!!.setLastModified(1_500_000_000_000L)
        File(device, "B").mkdirs()
        Transfer().run(p("Series"), p("B"), "Series", move = false, replace = false)
        assertEquals(1_600_000_000_000L, File(device, "B/Series/Extras").lastModified())
        assertEquals(1_500_000_000_000L, File(device, "B/Series").lastModified())
    }

    @Test
    fun movesWithinOneSpaceByRenaming() {
        write(File(device, "A/Series/001.cbz"), 100)
        File(device, "B").mkdirs()
        var reported = false
        Transfer(progress = { _, _ -> reported = true }).run(p("A/Series"), p("B"), "Series", move = true, replace = false)
        assertTrue(File(device, "B/Series/001.cbz").isFile)
        assertFalse(File(device, "A/Series").exists())
        // Nothing was copied.
        assertFalse(reported)
    }

    @Test
    fun movesAFolderOntoAShareCheckingEveryFileThenDeletesTheSource() {
        val one = write(File(device, "Series/001.cbz"), 200_000)
        val two = write(File(device, "Series/Extras/cover.jpg"), 5_000)
        var last = 0L to 0L
        val result = Transfer(progress = { d, t -> last = d to t }).run(p("Series"), "/net/s1", "Series", move = true, replace = false)
        assertEquals("/net/s1/Series", result.path)
        assertFalse(result.sourceLeft)
        assertArrayEquals(one, File(shareDir, "Series/001.cbz").readBytes())
        assertArrayEquals(two, File(shareDir, "Series/Extras/cover.jpg").readBytes())
        assertFalse(File(device, "Series").exists())
        assertEquals(listOf("Series"), names(shareDir))
        // Each byte written, then read back.
        assertEquals(2L * (200_000 + 5_000), last.second)
        assertEquals(last.second, last.first)
    }

    @Test
    fun copiesFromAShareToTheDevice() {
        val bytes = write(File(shareDir, "Loose.cbz"), 70_000)
        Transfer().run("/net/s1/Loose.cbz", device.path, "Loose.cbz", move = false, replace = false)
        assertArrayEquals(bytes, File(device, "Loose.cbz").readBytes())
        assertTrue(File(shareDir, "Loose.cbz").isFile)
    }

    @Test
    fun movesFromAWebDavShareThatTellsNoSizes() {
        val dav = tmp.newFolder("dav")
        FakeDavServer(dav).use { server ->
            server.sizes = false
            Remotes.serve(listOf(server.share("d1"))) { DavFs(it) }
            val bytes = write(File(dav, "a.cbz"), 100_000)
            Transfer().run("/net/d1/a.cbz", device.path, "a.cbz", move = true, replace = false)
            assertArrayEquals(bytes, File(device, "a.cbz").readBytes())
            assertFalse(File(dav, "a.cbz").exists())
        }
    }

    @Test
    fun aCopyThatDiffersFromItsSourceFailsTheMoveKeepingTheSource() {
        val bytes = write(File(device, "book.cbz"), 50_000)
        // A share that stores one byte wrong.
        val flipping = object : FileSpace by ShareSpace("s1") {
            override fun sameAs(other: FileSpace) = other === this

            override fun create(path: String, input: InputStream, length: Long, modified: Long) =
                Remotes.create(path, Flip(input), length)
        }
        val spaces = { p: String -> if (Remotes.isRemote(p)) flipping else DeviceSpace }
        try {
            Transfer(spaceOf = spaces).run(p("book.cbz"), "/net/s1", "book.cbz", move = true, replace = false)
            fail("no failure")
        } catch (e: FileProblem) {
            assertEquals(FileProblem.Kind.DIFFERS, e.kind)
            assertEquals("book.cbz", e.name)
        }
        assertArrayEquals(bytes, File(device, "book.cbz").readBytes())
        assertEquals(emptyList<String>(), names(shareDir))
    }

    @Test
    fun aMoveToAnotherDriveOfTheDeviceChecksEveryCopy() {
        val bytes = write(File(device, "A/book.cbz"), 50_000)
        File(device, "B").mkdirs()
        // Another drive: renaming fails, so the move copies; this one stores a byte wrong.
        val otherDrive = object : FileSpace by DeviceSpace {
            override fun rename(from: String, to: String) = false

            override fun create(path: String, input: InputStream, length: Long, modified: Long) =
                DeviceSpace.create(path, Flip(input), length, modified)
        }
        try {
            Transfer(spaceOf = { otherDrive }).run(p("A/book.cbz"), p("B"), "book.cbz", move = true, replace = false)
            fail("no failure")
        } catch (e: FileProblem) {
            assertEquals(FileProblem.Kind.DIFFERS, e.kind)
        }
        assertArrayEquals(bytes, File(device, "A/book.cbz").readBytes())
        assertEquals(emptyList<String>(), names(File(device, "B")))
    }

    @Test
    fun cancelingCannotStopRenamesNorCopiesAServerMakesInOneRequest() {
        write(File(device, "A/book.cbz"), 10)
        File(device, "B").mkdirs()
        val heard = ArrayList<Boolean>()
        Transfer(stoppable = { heard += it }).run(p("A/book.cbz"), p("B"), "book.cbz", move = true, replace = false)
        assertEquals(listOf(false), heard)

        val dav = tmp.newFolder("dav")
        FakeDavServer(dav).use { server ->
            Remotes.serve(listOf(server.share("d1"))) { DavFs(it) }
            write(File(dav, "a.cbz"), 1000)
            File(dav, "Copies").mkdirs()
            heard.clear()
            Transfer(stoppable = { heard += it }).run("/net/d1/a.cbz", "/net/d1/Copies", "a.cbz", move = false, replace = false)
            assertEquals(listOf(false, true), heard)
            assertEquals(1, server.paths("COPY").size)
        }
    }

    @Test
    fun cancelingDeletesThePartCopy() {
        write(File(device, "big.cbz"), 4_000_000)
        File(device, "B").mkdirs()
        var reads = 0
        try {
            Transfer(alive = { reads++ < 2 }).run(p("big.cbz"), p("B"), "big.cbz", move = false, replace = false)
            fail("not canceled")
        } catch (e: CancellationException) {
            // Expected.
        }
        assertEquals(emptyList<String>(), names(File(device, "B")))
        assertTrue(File(device, "big.cbz").isFile)
    }

    @Test
    fun aCopyDroppedByTheNetworkIsDeletedOnceTheShareIsBack() {
        write(File(device, "book.cbz"), 300_000)
        fake.dropWritesAfter = 100_000
        val waits = ArrayList<Long>()
        try {
            // The network comes back after the first wait.
            Transfer(pause = { waits += it; fake.offline = false }).run(p("book.cbz"), "/net/s1", "book.cbz", move = true, replace = false)
            fail("no failure")
        } catch (e: RemoteException) {
            assertEquals("dropped", e.message)
        }
        // Deleted although the share counts as unreachable for a while after the failure.
        assertTrue(Remotes.unreachable("s1"))
        assertEquals(1, waits.size)
        assertEquals(emptyList<String>(), names(shareDir))
        assertTrue(File(device, "book.cbz").isFile)
    }

    @Test
    fun aFailedCopyLeavesWhatItWouldReplace() {
        write(File(device, "A/book.cbz"), 10)
        val old = write(File(device, "B/book.cbz"), 20)
        val broken = object : FileSpace by DeviceSpace {
            override fun sameAs(other: FileSpace) = false

            override fun open(path: String): InputStream = object : InputStream() {
                override fun read(): Int = throw IOException("unreadable")
            }
        }
        try {
            Transfer(spaceOf = { path -> if (path.startsWith(p("A"))) broken else DeviceSpace })
                .run(p("A/book.cbz"), p("B"), "book.cbz", move = true, replace = true)
            fail("no failure")
        } catch (e: IOException) {
            assertEquals("unreadable", e.message)
        }
        assertArrayEquals(old, File(device, "B/book.cbz").readBytes())
        assertEquals(listOf("book.cbz"), names(File(device, "B")))
        assertTrue(File(device, "A/book.cbz").isFile)
    }

    @Test
    fun replacesOnlyOnceTheNewCopyIsComplete() {
        val new = write(File(device, "book.cbz"), 30)
        write(File(shareDir, "book.cbz"), 99)
        Transfer().run(p("book.cbz"), "/net/s1", "book.cbz", move = false, replace = true)
        assertArrayEquals(new, File(shareDir, "book.cbz").readBytes())
        assertEquals(listOf("book.cbz"), names(shareDir))
        // A move within one space replaces too.
        write(File(device, "B/book.cbz"), 5)
        Transfer().run(p("book.cbz"), p("B"), "book.cbz", move = true, replace = true)
        assertArrayEquals(new, File(device, "B/book.cbz").readBytes())
        assertEquals(listOf("book.cbz"), names(File(device, "B")))
    }

    /** As another device or program puts it there while a large book is copied over the one chosen. */
    @Test
    fun whatCameInPlaceOfTheItemToReplaceStays() {
        for ((dir, targetDir) in listOf(File(device, "B") to p("B"), shareDir to "/net/s1")) for (move in listOf(false, true)) {
            val book = write(File(device, "book.cbz"), 3_000_000)
            write(File(dir, "book.cbz"), 99)
            val over = FileSpaces.of(targetDir).stat(Transfer.child(targetDir, "book.cbz"))
            var new = ByteArray(0)
            val e = assertThrows(FileProblem::class.java) {
                Transfer(spaceOf = ::copying, progress = { done, _ -> if (done > 0 && new.isEmpty()) new = write(File(dir, "book.cbz"), 98) })
                    .run(p("book.cbz"), targetDir, "book.cbz", move, replace = true, over)
            }
            assertEquals(FileProblem.Kind.ALTERED to "book.cbz", e.kind to e.name)
            assertArrayEquals(new, File(dir, "book.cbz").readBytes())
            assertArrayEquals(book, File(device, "book.cbz").readBytes())
            assertEquals(listOf("book.cbz"), names(dir))
        }
    }

    /** A move within one place looks for a free name to set it aside under, a request to a share. */
    @Test
    fun whatCameInPlaceOfTheItemToReplaceStaysAsAMoveSetsItAside() {
        val book = write(File(shareDir, "A/book.cbz"), 500)
        val there = File(shareDir, "book.cbz")
        write(there, 99)
        val over = FileSpaces.of("/net/s1").stat("/net/s1/book.cbz")
        var new = ByteArray(0)
        fake.step = { what, done -> if (done && new.isEmpty() && what.startsWith("stat .book.cbz.")) new = write(there, 98) }
        val e = assertThrows(FileProblem::class.java) { Transfer().run("/net/s1/A/book.cbz", "/net/s1", "book.cbz", move = true, replace = true, over) }
        assertEquals(FileProblem.Kind.ALTERED to "book.cbz", e.kind to e.name)
        assertEquals(98, new.size)
        assertArrayEquals(new, there.readBytes())
        assertArrayEquals(book, File(shareDir, "A/book.cbz").readBytes())
        assertEquals(listOf("A", "book.cbz"), names(shareDir))
    }

    /** The device's storage as several drives: a move copies. */
    private fun copying(path: String): FileSpace {
        val space = FileSpaces.of(path)
        if (space !== DeviceSpace) return space
        return object : FileSpace by DeviceSpace {
            override fun rename(from: String, to: String) = if (from == p("book.cbz")) false else DeviceSpace.rename(from, to)
        }
    }

    /** As Samba lists links to folders. */
    @Test
    fun linksAShareListsAsFoldersAreLeftOut() {
        val one = write(File(shareDir, "Series/One.cbz"), 10)
        write(File(shareDir, "Series/Link/Elsewhere.cbz"), 20)
        fake.links += "Series/Link"
        assertTrue(Transfer().run("/net/s1/Series", device.path, "Series", move = true, replace = false).sourceLeft)
        assertArrayEquals(one, File(device, "Series/One.cbz").readBytes())
        assertEquals(listOf("One.cbz"), names(File(device, "Series")))
        assertEquals(listOf("Link"), names(File(shareDir, "Series")))
        assertTrue(File(shareDir, "Series/Link/Elsewhere.cbz").isFile)
        assertEquals(0L, Transfer.bytesOf(FileSpaces.of("/net/s1"), "/net/s1/Series", Node("Series", true, 0)))
        val e = assertThrows(FileProblem::class.java) { Transfer().run("/net/s1/Series/Link", device.path, "Link", move = false, replace = false) }
        assertEquals(FileProblem.Kind.LINK, e.kind)
    }

    /** The side name a copy is made under may pass: its own is tried first. */
    @Test
    fun aNameTheShareCannotHoldFailsBeforeAnythingIsMade() {
        fake.badName = { it == "Wait" }
        File(device, "Wait").mkdirs()
        write(File(device, "Wait/001.jpg"), 10)
        File(device, "Series/Wait").mkdirs()
        write(File(shareDir, "a.cbz"), 10)
        val made = ArrayList<String>()
        fake.step = { what, _ -> if (what.startsWith("mkdir") || what.startsWith("rename")) made += what }
        for (change in listOf<() -> Unit>(
            { Transfer().run(p("Wait"), "/net/s1", "Wait", move = true, replace = false) },
            { Transfer().run("/net/s1/a.cbz", "/net/s1", "Wait", move = true, replace = false) },
            { Transfer().rename("/net/s1/a.cbz", "Wait") }
        )) {
            val e = assertThrows(ChangeRefused::class.java) { change() }
            assertEquals("Wait", e.name)
        }
        // Inside a folder, however deep.
        write(File(device, "Series/001.jpg"), 10)
        for (move in listOf(true, false)) {
            assertEquals("Wait", assertThrows(ChangeRefused::class.java) { Transfer().run(p("Series"), "/net/s1", "Series", move = move, replace = false) }.name)
        }
        assertEquals(emptyList<String>(), made)
        assertEquals(listOf("a.cbz"), names(shareDir))
        assertTrue(File(device, "Wait/001.jpg").isFile)
        assertTrue(File(device, "Series/Wait").isDirectory)
        assertTrue(File(device, "Series/001.jpg").isFile)
        // A link is left out of the copy, whatever its name.
        File(shareDir, "Linked/Wait").mkdirs()
        fake.links += "Linked/Wait"
        Transfer().run("/net/s1/Linked", "/net/s1", "Copy", move = false, replace = false)
        assertEquals(emptyList<String>(), names(File(shareDir, "Copy")))
    }

    @Test
    fun refusesToOverwriteUnasked() {
        write(File(device, "book.cbz"), 30)
        val there = write(File(device, "B/book.cbz"), 5)
        try {
            Transfer().run(p("book.cbz"), p("B"), "book.cbz", move = false, replace = false)
            fail("no failure")
        } catch (e: IOException) {
            // Expected.
        }
        assertArrayEquals(there, File(device, "B/book.cbz").readBytes())
    }

    @Test
    fun neverReplacesWhatHoldsTheSource() {
        val inner = write(File(device, "Box/Box/inner.cbz"), 40)
        try {
            Transfer().run(p("Box/Box"), device.path, "Box", move = true, replace = true)
            fail("no failure")
        } catch (e: FileProblem) {
            assertEquals(FileProblem.Kind.HOLDS_SOURCE, e.kind)
        }
        assertArrayEquals(inner, File(device, "Box/Box/inner.cbz").readBytes())
    }

    /** A share, and another of its folder `Shelf`: one place reached two ways. */
    private fun serveTwice() = Remotes.serve(listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2"))) { share ->
        if (share.id == "s1") fake else FakeRemoteFs(File(shareDir, "Shelf"))
    }

    @Test
    fun neverReplacesTheItemItselfReachedThroughAnotherShare() {
        serveTwice()
        val book = write(File(shareDir, "Shelf/a.cbz"), 40)
        val one = write(File(shareDir, "Shelf/Series/001.cbz"), 50)
        val inner = write(File(shareDir, "Shelf/Series/Series/002.cbz"), 60)
        for (move in listOf(true, false)) {
            for ((source, dir, name) in listOf(
                Triple("/net/s1/Shelf/a.cbz", "/net/s2", "a.cbz"),
                Triple("/net/s2/a.cbz", "/net/s1/Shelf", "a.cbz"),
                Triple("/net/s1/Shelf/Series", "/net/s2", "Series"),
                // Inside what it would replace.
                Triple("/net/s1/Shelf/Series/Series", "/net/s2", "Series")
            )) {
                val e = assertThrows("$move $source", FileProblem::class.java) { Transfer(pause = {}).run(source, dir, name, move, replace = true) }
                assertEquals(FileProblem.Kind.HOLDS_SOURCE, e.kind)
                assertEquals(listOf("Series", "a.cbz"), names(File(shareDir, "Shelf")))
                assertArrayEquals(book, File(shareDir, "Shelf/a.cbz").readBytes())
                assertArrayEquals(one, File(shareDir, "Shelf/Series/001.cbz").readBytes())
                assertArrayEquals(inner, File(shareDir, "Shelf/Series/Series/002.cbz").readBytes())
            }
        }
        // Another item of that name is replaced as ever.
        val other = write(File(shareDir, "a.cbz"), 70)
        assertFalse(Transfer(pause = {}).run("/net/s1/a.cbz", "/net/s2", "a.cbz", move = true, replace = true).sourceLeft)
        assertArrayEquals(other, File(shareDir, "Shelf/a.cbz").readBytes())
        assertFalse(File(shareDir, "a.cbz").exists())
    }

    @Test
    fun neverCopiesAFolderIntoItselfReachedThroughAnotherShare() {
        Remotes.serve(listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2"))) { share -> if (share.id == "s1") fake else FakeRemoteFs(File(shareDir, "Shelf/Series")) }
        val book = write(File(shareDir, "Shelf/001.cbz"), 40)
        val inner = write(File(shareDir, "Shelf/Series/002.cbz"), 50)
        for (move in listOf(true, false)) {
            var opened = 0
            // Else it would never end.
            fake.step = { what, done -> if (what.startsWith("open") && !done) check(++opened < 10) { "Copied again and again" } }
            val e = assertThrows("$move", FileProblem::class.java) { Transfer(pause = {}).run("/net/s1/Shelf", "/net/s2", "Shelf", move, replace = false) }
            assertEquals(FileProblem.Kind.INTO_ITSELF, e.kind)
            assertEquals(listOf("001.cbz", "Series"), names(File(shareDir, "Shelf")))
            assertEquals(listOf("002.cbz"), names(File(shareDir, "Shelf/Series")))
            assertArrayEquals(book, File(shareDir, "Shelf/001.cbz").readBytes())
            assertArrayEquals(inner, File(shareDir, "Shelf/Series/002.cbz").readBytes())
        }
    }

    @Test
    fun aCopyFromAShareToTheDeviceIsNotUndoneByAShareGoneSince() {
        val bytes = write(File(shareDir, "a.cbz"), 40)
        write(File(device, "a.cbz"), 20)
        var opened = 0
        val once = object : FileSpace by ShareSpace("s1") {
            override fun stat(path: String): Node? = if (opened > 0) throw IOException("Gone") else ShareSpace("s1").stat(path)

            override fun open(path: String): InputStream = if (opened++ > 0) throw IOException("Gone") else ShareSpace("s1").open(path)
        }
        Transfer(spaceOf = { if (it.startsWith("/net/")) once else DeviceSpace }, pause = {}).run("/net/s1/a.cbz", device.path, "a.cbz", move = false, replace = true)
        assertEquals(1, opened)
        assertArrayEquals(bytes, File(device, "a.cbz").readBytes())
        assertEquals(listOf("a.cbz"), names(device))
    }

    /** As a server listing its folders from a database does. */
    @Test
    fun anItemItsServerStillListsThoughItWentIsNotReplacedByItself() {
        val book = write(File(shareDir, "Shelf/a.cbz"), 40)
        serveTwice()
        val stale = object : FileSpace by ShareSpace("s1") {
            override fun stat(path: String) = Node("a.cbz", false, 40)
        }
        assertThrows(Exception::class.java) {
            Transfer(spaceOf = { if (it.startsWith("/net/s1")) stale else ShareSpace("s2") }, pause = {}).run("/net/s1/Shelf/a.cbz", "/net/s2", "a.cbz", move = true, replace = true)
        }
        assertEquals(listOf("a.cbz"), names(File(shareDir, "Shelf")))
        assertArrayEquals(book, File(shareDir, "Shelf/a.cbz").readBytes())
    }

    @Test
    fun aLongNameIsCopiedMovedReplacedAndChangesCase() {
        val name = "n".repeat(240) + ".cbz"
        fake.nameBytes = 255
        val bytes = write(File(device, name), 30)
        write(File(shareDir, name), 20)
        Transfer().run(p(name), "/net/s1", name, move = true, replace = true)
        assertArrayEquals(bytes, File(shareDir, name).readBytes())
        assertEquals(listOf(name), names(shareDir))
        val upper = "N".repeat(240) + ".cbz"
        val blind = Memory(ignoreCase = true).apply { add("/net/s1/$name") }
        val made = ArrayList<String>()
        val heard = object : FileSpace by blind {
            override fun rename(from: String, to: String) = blind.rename(from, to).also { made += Transfer.nameOf(to) }
        }
        Transfer(spaceOf = { heard }).rename("/net/s1/$name", upper)
        assertEquals(listOf("/net/s1/$upper"), blind.paths())
        assertTrue("$made", made.all { it.toByteArray().size <= 255 })
        // Keep both.
        val both = Transfer.keepBothName("本".repeat(83) + ".cbz", isDir = false) { false }
        assertTrue(both, both.endsWith(" (2).cbz") && both.toByteArray().size in 250..255)
    }

    @Test
    fun sweepingTellsItemsOfLongNamesApart() {
        val now = 10_000_000_000L
        val old = (now - Transfer.SWEEP_AGE_MS).toString(36)
        val (first, second) = (1..2).map { "n".repeat(240) + it + ".cbz" }
        fun aside(name: String) = File(device, Transfer.sideName(name, "emanata-old", old))
        write(aside(first), 10)
        val lost = write(aside(second), 11)
        val there = write(File(device, first), 12)
        assertTrue(Transfer.sweep(DeviceSpace, device.path, names(device), now))
        // The one whose place was taken went; the other is back, named as it was set aside.
        assertArrayEquals(there, File(device, first).readBytes())
        val back = names(device).single { it != first }
        assertTrue(back, back.startsWith("nnn") && back.endsWith(".cbz"))
        assertArrayEquals(lost, File(device, back).readBytes())
    }

    @Test
    fun neverPutsAFolderInsideItself() {
        File(device, "Series/Sub").mkdirs()
        for (into in listOf(p("Series"), p("Series/Sub"))) {
            try {
                Transfer().run(p("Series"), into, "Series", move = true, replace = false)
                fail("no failure")
            } catch (e: IllegalArgumentException) {
                // Expected.
            }
        }
        assertTrue(File(device, "Series/Sub").isDirectory)
    }

    @Test
    fun aMoveDeletesOnlyWhatItCopied() {
        write(File(device, "Series/001.cbz"), 1000)
        // A file comes into the folder while it is copied.
        val growing = object : FileSpace by DeviceSpace {
            override fun open(path: String): InputStream {
                File(device, "Series/002.cbz").writeBytes(ByteArray(5))
                return DeviceSpace.open(path)
            }
        }
        val result = Transfer(spaceOf = { if (Remotes.isRemote(it)) ShareSpace("s1") else growing })
            .run(p("Series"), "/net/s1", "Series", move = true, replace = false)
        assertTrue(result.sourceLeft)
        assertEquals(listOf("001.cbz"), names(File(shareDir, "Series")))
        assertEquals(listOf("002.cbz"), names(File(device, "Series")))
    }

    /** Another device puts a new version of a book in place once this one copied it. */
    @Test
    fun aMoveKeepsABookReplacedAtItsSourceOnceCopied() {
        write(File(shareDir, "Series/001.cbz"), 50_000)
        write(File(shareDir, "Series/002.cbz"), 60_000)
        var new = ByteArray(0)
        fake.step = { what, done -> if (what == "open Series/002.cbz" && !done && new.isEmpty()) new = write(File(shareDir, "Series/001.cbz"), 70_000) }
        val result = Transfer().run("/net/s1/Series", device.path, "Series", move = true, replace = false)
        assertTrue(result.sourceLeft)
        assertEquals(listOf("001.cbz"), result.changed)
        assertFalse(result.undeleted)
        assertEquals(listOf("/net/s1/Series/002.cbz"), result.gone)
        assertEquals(listOf("001.cbz"), names(File(shareDir, "Series")))
        assertArrayEquals(new, File(shareDir, "Series/001.cbz").readBytes())
        assertEquals(listOf("001.cbz", "002.cbz"), names(File(device, "Series")))
    }

    @Test
    fun aMoveTellsWhatItCouldNotDeleteFromWhatWent() {
        for (n in listOf("Series/001.cbz", "Series/002.cbz", "Series/Extras/003.cbz")) write(File(shareDir, n), 5_000)
        fake.step = { what, done -> if (what == "remove Series/001.cbz" && !done) throw ChangeRefused(ChangeRefused.Why.IN_USE) }
        val result = Transfer().run("/net/s1/Series", device.path, "Series", move = true, replace = false)
        assertTrue(result.sourceLeft && result.undeleted)
        assertEquals(emptyList<String>(), result.changed)
        assertEquals("a folder's alone for all in it", setOf("/net/s1/Series/002.cbz", "/net/s1/Series/Extras"), result.gone.toSet())
        assertEquals(listOf("001.cbz"), names(File(shareDir, "Series")))
    }

    /** The share's calls [what] starts with, each made and its answer lost, once. */
    private fun losingAnswer(what: String) {
        var lost = false
        fake.step = { made, done ->
            if (done && !lost && made.startsWith(what)) {
                lost = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
            }
        }
    }

    @Test
    fun aRenameWhoseAnswerIsLostIsDoneAllTheSame() {
        val book = write(File(shareDir, "A/book.cbz"), 5_000)
        File(shareDir, "B").mkdirs()
        losingAnswer("rename")
        assertEquals("/net/s1/B/book.cbz", Transfer().run("/net/s1/A/book.cbz", "/net/s1/B", "book.cbz", move = true, replace = false).path)
        assertEquals(emptyList<String>(), names(File(shareDir, "A")))
        assertArrayEquals(book, File(shareDir, "B/book.cbz").readBytes())
        losingAnswer("rename")
        Remotes.retry("s1")
        assertEquals("/net/s1/B/new.cbz", Transfer().rename("/net/s1/B/book.cbz", "new.cbz"))
        assertEquals(listOf("new.cbz"), names(File(shareDir, "B")))
        // From its side name.
        losingAnswer("rename B/.new.cbz")
        Remotes.retry("s1")
        assertEquals("/net/s1/B/New.cbz", Transfer().rename("/net/s1/B/new.cbz", "New.cbz"))
        assertEquals(listOf("New.cbz"), names(File(shareDir, "B")))
    }

    /** Setting the old one aside, or giving the new one its name. */
    @Test
    fun aReplaceWhoseAnswerIsLostIsDoneOrUndone() {
        for (move in listOf(false, true)) for (lost in listOf("rename book.cbz", "rename .book.cbz")) {
            val new = write(File(device, "book.cbz"), 30)
            val old = write(File(shareDir, "book.cbz"), 99)
            Remotes.retry("s1")
            losingAnswer(lost)
            val done = runCatching { Transfer(pause = {}).run(p("book.cbz"), "/net/s1", "book.cbz", move, replace = true) }.isSuccess
            assertArrayEquals(if (done) new else old, File(shareDir, "book.cbz").readBytes())
            assertEquals("$move $lost", !done || !move, File(device, "book.cbz").exists())
            assertEquals(listOf("book.cbz"), names(shareDir))
        }
    }

    @Test
    fun anOriginalDeletedThoughTheAnswerIsLostIsGone() {
        write(File(shareDir, "a.cbz"), 5_000)
        losingAnswer("remove a.cbz")
        val result = Transfer().run("/net/s1/a.cbz", device.path, "a.cbz", move = true, replace = false)
        assertFalse(result.sourceLeft)
        assertEquals(emptyList<String>(), names(shareDir))
    }

    /** Written over in place, by one of the same size too: what was read is part old, part new. */
    @Test
    fun aBookWrittenOverWhileAMoveReadsItFailsTheMove() {
        for (size in listOf(3_000_000, 3_500_000)) {
            val book = File(shareDir, "big.cbz")
            write(book, 3_000_000)
            book.setLastModified(1_600_000_000_000L)
            val new = Random(9).nextBytes(size)
            var written = false
            // Never shorter meanwhile.
            fun writeOver() = RandomAccessFile(book, "rw").use { it.write(new) }.also { written = true }
            val e = assertThrows("$size", FileProblem::class.java) {
                Transfer(progress = { done, _ -> if (done > 0 && !written) writeOver() })
                    .run("/net/s1/big.cbz", device.path, "big.cbz", move = true, replace = false)
            }
            assertEquals(FileProblem.Kind.CHANGED to "big.cbz", e.kind to e.name)
            assertArrayEquals(new, book.readBytes())
            assertEquals(emptyList<String>(), names(device))
        }
    }

    @Test
    fun linksAreLeftOutAndKeptWithWhatTheyPointTo() {
        write(File(device, "Series/001.cbz"), 100)
        val target = write(File(device, "Series/Elsewhere/other.cbz"), 200)
        val links = object : FileSpace by DeviceSpace {
            override fun list(path: String) = DeviceSpace.list(path).map { if (it.name == "Elsewhere") it.copy(isLink = true) else it }

            override fun listWhole(path: String, missing: ((String) -> Unit)?) = list(path)

            override fun stat(path: String) = DeviceSpace.stat(path)?.let { if (it.name == "Elsewhere") it.copy(isLink = true) else it }
        }
        val spaces = { path: String -> if (Remotes.isRemote(path)) ShareSpace("s1") else links }
        Transfer(spaceOf = spaces).run(p("Series"), "/net/s1", "Series", move = false, replace = false)
        assertEquals(listOf("001.cbz"), names(File(shareDir, "Series")))
        File(shareDir, "Series").deleteRecursively()

        val result = Transfer(spaceOf = spaces).run(p("Series"), "/net/s1", "Series", move = true, replace = false)
        assertTrue(result.sourceLeft)
        assertEquals(listOf("Elsewhere"), names(File(device, "Series")))
        assertArrayEquals(target, File(device, "Series/Elsewhere/other.cbz").readBytes())
        // A link itself is not copied.
        try {
            Transfer(spaceOf = spaces).run(p("Series/Elsewhere"), "/net/s1", "Elsewhere", move = false, replace = false)
            fail("no failure")
        } catch (e: IOException) {
            // Expected.
        }
    }

    @Test
    fun sweepingPutsRightWhatUnfinishedTransfersLeft() {
        val now = 10_000_000_000L
        val old = (now - Transfer.SWEEP_AGE_MS).toString(36)
        val young = (now - 1_000).toString(36)
        val dir = File(device, "Shelf").apply { mkdirs() }
        // A copy under way: deleted.
        write(File(dir, ".new.cbz.$old.emanata-new"), 10)
        File(dir, ".Series.$old.emanata-new/001.cbz").let { write(it, 10) }
        // Set aside, its name free: back. Two set aside: the newer comes back, the other goes.
        val series = write(File(dir, ".Kept.$old.emanata-old/001.cbz"), 20)
        write(File(dir, ".Kept.${(now - 2 * Transfer.SWEEP_AGE_MS).toString(36)}.emanata-old/001.cbz"), 30)
        // Set aside with its name taken again: the replacement finished, so it goes.
        write(File(dir, ".done.cbz.$old-1.emanata-old"), 5)
        val done = write(File(dir, "done.cbz"), 6)
        // Too young: another device may be copying it.
        write(File(dir, ".fresh.cbz.$young.emanata-new"), 7)
        write(File(dir, ".notes.txt"), 8)
        assertTrue(Transfer.sweep(DeviceSpace, dir.path, names(dir), now))
        assertEquals(listOf(".fresh.cbz.$young.emanata-new", ".notes.txt", "Kept", "done.cbz"), names(dir))
        assertArrayEquals(series, File(dir, "Kept/001.cbz").readBytes())
        assertArrayEquals(done, File(dir, "done.cbz").readBytes())
        assertFalse(Transfer.sweep(DeviceSpace, dir.path, names(dir), now))
    }

    @Test
    fun onAShareACopyUnderWayIsSweptOnlyAfterADayAndABookSetAsideGoesBackAtOnce() {
        val now = 10_000_000_000L
        val minute = (now - Transfer.SWEEP_AGE_MS).toString(36)
        val day = (now - Transfer.SHARE_COPY_AGE_MS).toString(36)
        write(File(shareDir, ".a.cbz.$minute.emanata-new"), 10)
        write(File(shareDir, ".b.cbz.$day.emanata-new"), 10)
        val set = write(File(shareDir, ".c.cbz.$minute.emanata-old"), 11)
        val kept = write(File(shareDir, ".d.cbz.$minute.emanata-kept"), 12)
        assertTrue(Transfer.sweep(ShareSpace("s1"), "/net/s1", names(shareDir), now))
        assertEquals(listOf(".a.cbz.$minute.emanata-new", "c.cbz", "d.cbz"), names(shareDir))
        assertArrayEquals(set, File(shareDir, "c.cbz").readBytes())
        assertArrayEquals(kept, File(shareDir, "d.cbz").readBytes())
    }

    @Test
    fun aBookSetAsideByAnUploadIsNeverSweptAway() {
        val now = 10_000_000_000L
        val minute = (now - Transfer.SWEEP_AGE_MS).toString(36)
        val book = write(File(shareDir, ".a.cbz.$minute.emanata-kept"), 10)
        write(File(shareDir, "a.cbz"), 11)
        // Its name taken: the device that set it aside deletes it.
        assertFalse(Transfer.sweep(ShareSpace("s1"), "/net/s1", names(shareDir), now))
        assertEquals(listOf(".a.cbz.$minute.emanata-kept", "a.cbz"), names(shareDir))
        // A day later that device is not coming back: shown beside the other.
        assertTrue(Transfer.sweep(ShareSpace("s1"), "/net/s1", names(shareDir), now + Transfer.SHARE_COPY_AGE_MS))
        assertEquals(listOf("a (2).cbz", "a.cbz"), names(shareDir))
        assertArrayEquals(book, File(shareDir, "a (2).cbz").readBytes())
    }

    @Test
    fun sweepingLeavesTheSideNamesOfTransfersUnderWay() {
        write(File(device, "big.cbz"), 3_000_000)
        val dir = File(device, "B").apply { mkdirs() }
        var swept = false
        // Made long ago, as far as its name tells.
        Transfer(stamp = { "1" }, alive = {
            if (!swept && dir.list()!!.isNotEmpty()) swept = !Transfer.sweep(DeviceSpace, dir.path, names(dir))
            true
        }).run(p("big.cbz"), dir.path, "big.cbz", move = false, replace = false)
        assertTrue(swept)
        assertEquals(listOf("big.cbz"), names(dir))
        // Once it ended, the same name is swept.
        write(File(dir, ".big.cbz.1.emanata-new"), 3)
        assertTrue(Transfer.sweep(DeviceSpace, dir.path, names(dir)))
    }

    /** Files in memory by `/` paths, where names differ in case only unless [ignoreCase]; each kept under the name [kept] makes of its own. */
    private class Memory(private val ignoreCase: Boolean, private val kept: (String) -> String = { it }) : FileSpace {
        val files = LinkedHashMap<String, String>()

        private fun key(path: String) = if (ignoreCase) path.lowercase() else path

        fun add(path: String) {
            files[key(path)] = path
        }

        fun paths() = files.values.sorted()

        override fun sameAs(other: FileSpace) = other === this

        override fun stat(path: String) = files[key(path)]?.let { Node(it.substringAfterLast('/'), false, 1) }

        override fun list(path: String) = files.values.filter { it.substringBeforeLast('/') == path }.map { stat(it)!! }

        override fun mkdir(path: String) = throw IOException("no folders")

        override fun open(path: String): InputStream = throw IOException("no reading")

        override fun peek(path: String, position: Long, count: Int) = throw IOException("no reading")

        override fun create(path: String, input: InputStream, length: Long, modified: Long) = throw IOException("no writing")

        override fun rename(from: String, to: String): Boolean {
            val stored = files.remove(key(from)) ?: throw FileNotFoundException(from)
            if (key(to) in files) {
                files[key(from)] = stored
                throw IOException("Already there: $to")
            }
            files[key(to)] = kept(to)
            return true
        }

        override fun delete(path: String) {
            files.remove(key(path))
        }

        override fun remove(path: String) = delete(path)
    }

    @Test
    fun renamingChangesCaseOnlyWhereCaseIsIgnored() {
        val blind = Memory(ignoreCase = true).apply { add("/net/s1/Shelf/Sample.cbz") }
        assertEquals("/net/s1/Shelf/sample.cbz", Transfer(spaceOf = { blind }).rename("/net/s1/Shelf/Sample.cbz", "sample.cbz"))
        assertEquals(listOf("/net/s1/Shelf/sample.cbz"), blind.paths())
        // Another item by that name is a clash.
        blind.add("/net/s1/Shelf/Other.cbz")
        try {
            Transfer(spaceOf = { blind }).rename("/net/s1/Shelf/sample.cbz", "OTHER.cbz")
            fail("no failure")
        } catch (e: FileWork.NameTaken) {
            // Expected.
        }
        assertEquals(listOf("/net/s1/Shelf/Other.cbz", "/net/s1/Shelf/sample.cbz"), blind.paths())

        // Where case tells names apart, an item differing in case only is another one.
        val strict = Memory(ignoreCase = false).apply {
            add("/net/s1/Shelf/Sample.cbz")
            add("/net/s1/Shelf/sample.cbz")
        }
        try {
            Transfer(spaceOf = { strict }).rename("/net/s1/Shelf/Sample.cbz", "sample.cbz")
            fail("no failure")
        } catch (e: FileWork.NameTaken) {
            // Expected.
        }
        assertEquals(listOf("/net/s1/Shelf/Sample.cbz", "/net/s1/Shelf/sample.cbz"), strict.paths())
        strict.files.remove("/net/s1/Shelf/sample.cbz")
        assertEquals("/net/s1/Shelf/SAMPLE.cbz", Transfer(spaceOf = { strict }).rename("/net/s1/Shelf/Sample.cbz", "SAMPLE.cbz"))
        assertEquals(listOf("/net/s1/Shelf/SAMPLE.cbz"), strict.paths())
        // A third case of the name is free beside another one, and still taken once there.
        strict.add("/net/s1/Shelf/Sample.cbz")
        assertEquals("/net/s1/Shelf/sample.cbz", Transfer(spaceOf = { strict }).rename("/net/s1/Shelf/SAMPLE.cbz", "sample.cbz"))
        assertEquals(listOf("/net/s1/Shelf/Sample.cbz", "/net/s1/Shelf/sample.cbz"), strict.paths())
        assertThrows(FileWork.NameTaken::class.java) { Transfer(spaceOf = { strict }).rename("/net/s1/Shelf/sample.cbz", "Sample.cbz") }
        assertEquals(listOf("/net/s1/Shelf/Sample.cbz", "/net/s1/Shelf/sample.cbz"), strict.paths())
    }

    /** An item cut off between the two renames of a change of case, its old name taken since, shows beside what took it. */
    @Test
    fun aChangeOfCaseCutOffIsNeverSweptAway() {
        val now = 10_000_000_000L
        val stamp = (now - Transfer.SWEEP_AGE_MS).toString(36)
        /** [DeviceSpace] or a share, the app stopped before the second rename. */
        class Stopping(private val inner: FileSpace) : FileSpace by inner {
            override fun renameByListing(from: String, to: String): Boolean = throw IOException("stopped")

            override fun insisting(): FileSpace = this
        }
        fun cutOff(space: FileSpace, path: String, name: String) {
            assertThrows(IOException::class.java) { Transfer(spaceOf = { Stopping(space) }, stamp = { stamp }).rename(path, name) }
        }
        val book = write(File(device, "Shelf/a.cbz"), 10)
        val inside = write(File(device, "Shelf/Vol. 1/001.cbz"), 11)
        cutOff(DeviceSpace, p("Shelf/a.cbz"), "A.cbz")
        cutOff(DeviceSpace, p("Shelf/Vol. 1"), "VOL. 1")
        val shelf = File(device, "Shelf")
        assertTrue("${names(shelf)}", names(shelf).size == 2 && names(shelf).all(Transfer::isSideName))
        val taking = write(File(shelf, "a.cbz"), 12)
        write(File(shelf, "Vol. 1/002.cbz"), 13)
        assertTrue(Transfer.sweep(DeviceSpace, shelf.path, names(shelf), now))
        assertEquals(listOf("Vol. 1", "Vol. 1 (2)", "a (2).cbz", "a.cbz"), names(shelf))
        assertArrayEquals(book, File(shelf, "a (2).cbz").readBytes())
        assertArrayEquals(inside, File(shelf, "Vol. 1 (2)/001.cbz").readBytes())
        assertArrayEquals(taking, File(shelf, "a.cbz").readBytes())

        // On a share another device may be renaming it: a day later.
        val shared = write(File(shareDir, "b.cbz"), 14)
        cutOff(ShareSpace("s1"), "/net/s1/b.cbz", "B.cbz")
        write(File(shareDir, "b.cbz"), 15)
        assertFalse(Transfer.sweep(ShareSpace("s1"), "/net/s1", names(shareDir), now))
        assertTrue(Transfer.sweep(ShareSpace("s1"), "/net/s1", names(shareDir), now + Transfer.SHARE_COPY_AGE_MS))
        assertEquals(listOf("b (2).cbz", "b.cbz"), names(shareDir))
        assertArrayEquals(shared, File(shareDir, "b (2).cbz").readBytes())
    }

    /**
     * [inner] as the device's shared storage answers: a name once looked up goes on finding the
     * item it found then, wherever that went, and renaming to such a name does nothing.
     */
    private class Remembering(private val inner: Memory) : FileSpace by inner {
        private val found = HashMap<String, Node>()

        override fun stat(path: String): Node? = inner.stat(path)?.also { found[path] = it } ?: found[path]

        override fun rename(from: String, to: String): Boolean {
            if (stat(to) != null) throw FileWork.NameTaken(to.substringAfterLast('/'))
            return inner.rename(from, to).also { found -= from }
        }

        override fun renameByListing(from: String, to: String): Boolean {
            if (to !in found) inner.rename(from, to)
            return inner.list(to.substringBeforeLast('/')).any { it.name == to.substringAfterLast('/') }
        }
    }

    @Test
    fun aChangeOfCaseGoesByTheListingWhereLookupsAnswerForWhatMovedAway() {
        val held = Memory(ignoreCase = true).apply { add("/net/s1/Shelf/Sample.cbz") }
        val storage = Remembering(held)
        val transfer = Transfer(spaceOf = { storage })
        // Looked up as it was chosen.
        storage.stat("/net/s1/Shelf/Sample.cbz")
        assertEquals("/net/s1/Shelf/sample.cbz", transfer.rename("/net/s1/Shelf/Sample.cbz", "sample.cbz"))
        assertEquals(listOf("/net/s1/Shelf/sample.cbz"), held.paths())
        // The new name looked up before: the storage does nothing and says it did. The old name comes back.
        storage.stat("/net/s1/Shelf/SAMPLE.cbz")
        val e = assertThrows(FileProblem::class.java) { transfer.rename("/net/s1/Shelf/sample.cbz", "SAMPLE.cbz") }
        assertEquals(FileProblem.Kind.NOT_RENAMED to "sample.cbz", e.kind to e.name)
        assertEquals(listOf("/net/s1/Shelf/sample.cbz"), held.paths())
        // Another name found is still another item.
        held.add("/net/s1/Shelf/Other.cbz")
        assertThrows(FileWork.NameTaken::class.java) { transfer.rename("/net/s1/Shelf/sample.cbz", "OTHER.cbz") }
        assertEquals(listOf("/net/s1/Shelf/Other.cbz", "/net/s1/Shelf/sample.cbz"), held.paths())
    }

    @Test
    fun aChangeOfCaseOnAShareGoesByItsListing() {
        write(File(shareDir, "Shelf/a.cbz"), 10)
        write(File(shareDir, "Series/001.cbz"), 10)
        val asked = ArrayList<String>()
        val heard = object : FileSpace by ShareSpace("s1") {
            override fun stat(path: String) = ShareSpace("s1").stat(path).also { asked += Transfer.nameOf(path) }
        }
        val transfer = Transfer(spaceOf = { heard })
        assertEquals("/net/s1/Shelf/A.cbz", transfer.rename("/net/s1/Shelf/a.cbz", "A.cbz"))
        assertEquals("/net/s1/SERIES", transfer.rename("/net/s1/Series", "SERIES"))
        assertEquals(listOf("A.cbz"), names(File(shareDir, "Shelf")))
        assertEquals(listOf("SERIES", "Shelf"), names(shareDir))
        assertEquals(listOf("001.cbz"), names(File(shareDir, "SERIES")))
        // Only side names are looked up.
        assertTrue("$asked", asked.isNotEmpty() && asked.all(Transfer::isSideName))
        // A server that keeps names in small letters: not renamed, and said.
        val small = Memory(ignoreCase = true, kept = { it.lowercase() }).apply { add("/net/s1/a.cbz") }
        val e = assertThrows(FileProblem::class.java) { Transfer(spaceOf = { small }).rename("/net/s1/a.cbz", "A.cbz") }
        assertEquals(FileProblem.Kind.NOT_RENAMED to "a.cbz", e.kind to e.name)
        assertEquals(listOf("/net/s1/a.cbz"), small.paths())
    }

    /** Some servers list a letter's accent as a character of its own. */
    @Test
    fun aChangeOfCaseHoldsWhereAccentsAreListedApart() {
        val apart = Memory(ignoreCase = true, kept = { Normalizer.normalize(it, Normalizer.Form.NFD) }).apply { add("/net/s1/caf\u00e9.cbz") }
        assertEquals("/net/s1/Caf\u00e9.cbz", Transfer(spaceOf = { apart }).rename("/net/s1/caf\u00e9.cbz", "Caf\u00e9.cbz"))
        assertEquals(listOf("/net/s1/Cafe\u0301.cbz"), apart.paths())
    }

    @Test
    fun aFolderOnTheDeviceChangesCaseWithWhatItHolds() {
        val book = write(File(device, "Shelf/Series/001.cbz"), 10)
        assertEquals(p("Shelf/SERIES"), Transfer().rename(p("Shelf/Series"), "SERIES"))
        assertEquals(p("Shelf/Series"), Transfer().rename(p("Shelf/SERIES"), "Series"))
        assertEquals(listOf("Series"), names(File(device, "Shelf")))
        assertArrayEquals(book, File(device, "Shelf/Series/001.cbz").readBytes())
    }

    @Test
    fun aBookSetAsideIsNotSweptAwayWhileItsNameIsOnlyRemembered() {
        val now = 10_000_000_000L
        val aside = ".Sample.cbz.${(now - Transfer.SWEEP_AGE_MS).toString(36)}.emanata-old"
        val held = Memory(ignoreCase = true).apply { add("/net/s1/Shelf/Sample.cbz") }
        val storage = Remembering(held)
        storage.stat("/net/s1/Shelf/sample.cbz")
        storage.stat("/net/s1/Shelf/Sample.cbz")
        held.rename("/net/s1/Shelf/Sample.cbz", "/net/s1/Shelf/$aside")
        assertFalse(Transfer.sweep(storage, "/net/s1/Shelf", listOf(aside), now))
        assertEquals(listOf("/net/s1/Shelf/$aside"), held.paths())
        // The storage forgot: back under its name.
        assertTrue(Transfer.sweep(Remembering(held), "/net/s1/Shelf", listOf(aside), now))
        assertEquals(listOf("/net/s1/Shelf/Sample.cbz"), held.paths())
    }

    @Test
    fun keepBothNumbersNamesOn() {
        val taken = setOf("Book (2).cbz", "Book (3).cbz", "Series (2)")
        assertEquals("Book (4).cbz", Transfer.keepBothName("Book.cbz", false) { it in taken })
        assertEquals("Book (4).cbz", Transfer.keepBothName("Book (3).cbz", false) { it in taken })
        assertEquals("Series (3)", Transfer.keepBothName("Series", true) { it in taken })
        assertEquals("Vol. 1 (2)", Transfer.keepBothName("Vol. 1", true) { false })
        // A year is no number of a copy.
        assertEquals("Book 01 (2016) (2).cbz", Transfer.keepBothName("Book 01 (2016).cbz", false) { it in taken })
        assertEquals("Series (2016) (2)", Transfer.keepBothName("Series (2016)", true) { it in taken })
        assertEquals("Series (2016) (3)", Transfer.keepBothName("Series (2016) (2)", true) { it in taken })
        assertEquals(".hidden (2)", Transfer.keepBothName(".hidden", false) { false })
        assertEquals("Book.tar (2).cbt", Transfer.keepBothName("Book.tar.cbt", false) { false })
    }

    /** Changes the 1000th byte read. */
    private class Flip(input: InputStream) : FilterInputStream(input) {
        private var at = 0L

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0 && at <= 1000 && at + n > 1000) b[off + (1000 - at).toInt()] = (b[off + (1000 - at).toInt()] + 1).toByte()
            if (n > 0) at += n
            return n
        }
    }

    /** One of the same size too, whose copy would pass every other check. */
    @Test
    fun aBookWrittenOverWhileACopyReadsItFailsTheCopy() {
        for (share in listOf(false, true)) for (size in listOf(5_000, 9_000_000)) {
            val dir = if (share) shareDir else File(device, "Shelf").apply { mkdirs() }
            val book = File(dir, "big.cbz")
            write(book, size)
            book.setLastModified(1_600_000_000_000L)
            val new = Random(9).nextBytes(size)
            var written = false
            fun writeOver() = RandomAccessFile(book, "rw").use { it.write(new) }.also { written = true }
            val e = assertThrows("share $share, $size", FileProblem::class.java) {
                Transfer(progress = { done, _ -> if (done > 0 && !written) writeOver() })
                    .run(if (share) "/net/s1/big.cbz" else book.path, File(device, "To").apply { mkdirs() }.path, "big.cbz", move = false, replace = false)
            }
            assertEquals(FileProblem.Kind.CHANGED to "big.cbz", e.kind to e.name)
            assertArrayEquals(new, book.readBytes())
            assertEquals(emptyList<String>(), names(File(device, "To")))
        }
    }

    @Test
    fun aBookWrittenOverWhileItsServerCopiesItFailsTheCopy() {
        fake.copies = true
        val book = File(shareDir, "big.cbz")
        write(book, 9_000_000)
        book.setLastModified(1_600_000_000_000L)
        File(shareDir, "To").mkdirs()
        val new = Random(9).nextBytes(9_000_000)
        var written = false
        fun writeOver() = RandomAccessFile(book, "rw").use { it.write(new) }.also { written = true }
        fun copy() = Transfer(progress = { done, _ -> if (done > 0 && !written) writeOver() })
            .run("/net/s1/big.cbz", "/net/s1/To", "big.cbz", move = false, replace = false)
        val e = assertThrows(FileProblem::class.java) { copy() }
        assertEquals(FileProblem.Kind.CHANGED to "big.cbz", e.kind to e.name)
        assertEquals(emptyList<String>(), names(File(shareDir, "To")))
        // Left alone, it is copied, never passing through the device.
        copy()
        assertArrayEquals(new, File(shareDir, "To/big.cbz").readBytes())
        assertEquals(0L, fake.bytesRead)
    }

    /** Of its size or another, also in a folder inside; told by its time and size, or by its size alone where the server tells no time. */
    @Test
    fun aSmallFileWrittenOverWhileItsFolderIsCopiedFailsTheCopy() {
        val untimed = object : FileSpace by ShareSpace("s1") {
            private fun bare(node: Node) = node.copy(modified = 0)
            override fun stat(path: String) = ShareSpace("s1").stat(path)?.let(::bare)
            override fun list(path: String) = ShareSpace("s1").list(path).map(::bare)
            override fun listWhole(path: String, missing: ((String) -> Unit)?) = ShareSpace("s1").listWhole(path, missing).map(::bare)
        }
        for (times in listOf(true, false)) for (serverCopies in listOf(false, true)) for (changed in listOf("Series/002.png", "Series/Extras/002.png")) for (size in listOf(5_000, 6_000)) {
            val case = "times $times, copied by the server $serverCopies, $changed, $size"
            shareDir.listFiles()!!.forEach { it.deleteRecursively() }
            for (dir in listOf("Series", "Series/Extras")) for (n in 1..3) {
                write(File(shareDir, "$dir/00$n.png"), 5_000)
                File(shareDir, "$dir/00$n.png").setLastModified(1_600_000_000_000L)
            }
            File(shareDir, "To").mkdirs()
            fake.copies = serverCopies
            // Once it was copied, before the last file of its folder.
            val next = changed.replace("002", "003")
            fake.step = { what, done -> if (!done && (what == "open $next" || what.startsWith("copy $next "))) write(File(shareDir, changed), size, seed = 7) }
            val to = if (serverCopies) "/net/s1/To" else device.path
            val spaces = { path: String -> if (!Remotes.isRemote(path)) DeviceSpace else if (times) ShareSpace("s1") else untimed }
            val copy = { Transfer(spaceOf = spaces).run("/net/s1/Series", to, "Series", move = false, replace = false) }
            if (times || size != 5_000) {
                val e = assertThrows(case, FileProblem::class.java) { copy() }
                assertEquals(case, FileProblem.Kind.CHANGED to "002.png", e.kind to e.name)
                assertEquals(case, emptyList<String>(), names(if (serverCopies) File(shareDir, "To") else device))
            } else {
                copy()
                File(device, "Series").deleteRecursively()
            }
            fake.step = { _, _ -> }
        }
    }

    /** What went since was copied whole, and a share gone since undoes no copy. */
    @Test
    fun aCopiedFolderIsNotUndoneByWhatWentSince() {
        for (gone in listOf(false, true)) {
            for (n in 1..2) write(File(shareDir, "Series/00$n.png"), 5_000)
            var opened = 0
            fake.step = { what, done ->
                if (!done && what.startsWith("open ")) opened++
                if (!done && what == "list Series" && opened == 2) if (gone) throw RemoteException(RemoteException.Reason.UNREACHABLE) else assertTrue(File(shareDir, "Series/001.png").delete())
            }
            Transfer().run("/net/s1/Series", device.path, "Series", move = false, replace = false)
            fake.step = { _, _ -> }
            Remotes.retry("s1")
            assertEquals(2, opened)
            assertEquals(listOf("001.png", "002.png"), names(File(device, "Series")))
            File(device, "Series").deleteRecursively()
        }
    }

    /** One listing for each folder instead. */
    @Test
    fun aCopyOfSmallFilesOfAShareAsksForNoneOfThemAgain() {
        fake.copies = true
        for (n in 1..3) write(File(shareDir, "Series/00$n.png"), 5_000)
        for (n in 1..3) write(File(shareDir, "Series/Extras/00$n.png"), 5_000)
        File(shareDir, "Series/Empty").mkdirs()
        File(shareDir, "To").mkdirs()
        val asked = ArrayList<String>()
        fake.step = { what, done -> if (!done) asked += what }
        for ((to, dir) in listOf(device.path to device, "/net/s1/To" to File(shareDir, "To"))) {
            asked.clear()
            Transfer().run("/net/s1/Series", to, "Series", move = false, replace = false)
            assertEquals(5, names(File(dir, "Series")).size)
            assertEquals(asked.toString(), emptyList<String>(), asked.filter { it.startsWith("stat Series/") })
            // Weighed, copied and looked at again; one without files is not.
            assertEquals(asked.toString(), listOf(3, 3, 2), listOf("Series", "Series/Extras", "Series/Empty").map { dir -> asked.count { it == "list $dir" } })
        }
    }
}
