package minty.emanata.data

import minty.emanata.net.RemoteException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Presence comes from the device at once, from what is kept for shares, then from asking them. */
class PresenceCheckTest {

    private class FakeWorld : PresenceCheck.World {
        val files = HashSet<String>()
        val mountedRoots = HashSet<String>()
        val shares = hashSetOf("s1")
        val unreachable = HashSet<String>()
        val statsKept = HashSet<String>()
        val listings = HashMap<String, Set<String>>()
        val listedAt = HashMap<String, Long>()
        val onShare = HashSet<String>()
        var failing = false
        var asked = 0
        var mountChecks = 0
        var changes = 0L
        var clock = 1_000L

        override fun shareOf(path: String): String? =
            if (path.startsWith("/net/")) path.removePrefix("/net/").substringBefore('/') else null

        override fun shareKnown(id: String) = id in shares
        override fun shareUnreachable(id: String) = id in unreachable
        override fun statKept(path: String) = path in statsKept
        override fun namesKept(path: String) = listings[path]
        override fun listedAt(path: String) = listedAt[path]
        override fun stat(path: String): Boolean {
            asked++
            if (failing) throw IOException("down")
            return path in onShare
        }
        /** Folders listed when asked: what each lists, null for a listing that left something out. */
        val lists = HashMap<String, Set<String>?>()
        var listed = 0
        var gone = false

        override fun lists(path: String) = path in lists
        override fun list(path: String) {
            listed++
            if (failing) throw IOException("down")
            if (gone) throw RemoteException(RemoteException.Reason.MISSING)
            val names = lists.getValue(path)
            if (names == null) listedAt -= path else {
                listings[path] = names
                listedAt[path] = clock
            }
        }
        override fun exists(path: String) = path in files
        override fun mounted(root: String): Boolean {
            mountChecks++
            return root in mountedRoots
        }
        override fun changes() = changes
        override fun now() = clock
    }

    private val world = FakeWorld()
    private val check = PresenceCheck(world, PresenceCheck.Memo())

    private fun found(p: Presence, settled: Boolean) = PresenceCheck.Found(p, settled)

    @Test
    fun deviceItemsAreSettledAtOnce() {
        world.files += "/storage/emulated/0/Comics/a.cbz"
        assertEquals(found(Presence.PRESENT, true), check.quick("/storage/emulated/0/Comics/a.cbz"))
        assertEquals(found(Presence.MISSING, true), check.quick("/storage/emulated/0/Comics/b.cbz"))
        assertTrue(check.quick("/storage/emulated/0/Comics/b.cbz").missing)
    }

    private fun askAll(paths: List<String>): Map<String, PresenceCheck.Found> =
        HashMap<String, PresenceCheck.Found>().also { all -> check.questions(paths).forEach { all += check.ask(it) } }

    @Test
    fun aFolderHoldingManyIsListedOnceInsteadOfAskingForEach() {
        val many = (1..500).map { "/net/s1/Many/$it.cbz" }
        val few = (1 until PresenceCheck.LIST_FROM).map { "/net/s1/Few/$it.cbz" }
        world.lists["/net/s1/Many"] = (1..400).mapTo(HashSet()) { "$it.cbz" }
        world.lists["/net/s1/Few"] = emptySet()
        world.onShare += few
        // Nearest the rows in view first.
        val paths = listOf(few[0], many[7]) + few.drop(1) + (many - many[7])
        assertEquals(listOf(few[0], many[7], few[1]), check.questions(paths).take(3).map { it.first() })
        val found = askAll(paths)
        assertEquals(paths.toSet(), found.keys)
        assertEquals(1 to few.size, world.listed to world.asked)
        assertEquals(few.toSet() + many.take(400), found.filterValues { it == found(Presence.PRESENT, true) }.keys)
        assertEquals(many.drop(400).toSet(), found.filterValues { it.missing }.keys)
        // Not asked again while the answer stands.
        assertTrue(paths.none { check.asks(it, check.quick(it)) })
    }

    @Test
    fun aListingThatDoesNotTellLeavesEachToBeAskedFor() {
        val many = (1..20).map { "/net/s1/Many/$it.cbz" }
        world.onShare += many
        world.lists["/net/s1/Many"] = null
        assertTrue(askAll(many).values.all { it.presence == Presence.PRESENT })
        assertEquals(20, world.asked)
        world.failing = true
        assertTrue(askAll(many).values.all { it.presence == Presence.UNREACHABLE })
        world.failing = false
        world.gone = true
        world.asked = 0
        assertTrue(askAll(many).values.all { it.missing })
        assertEquals("nothing is in a folder gone", 0, world.asked)
    }

    /** A share that ignores case finds one by the other's name. */
    @Test
    fun anItemListedInAnotherSpellingIsAskedFor() {
        val many = (1..9).map { "/net/s1/Many/Tale $it.cbz" } + "/net/s1/Many/Caf\u00e9.cbz"
        world.lists["/net/s1/Many"] = (1..8).mapTo(HashSet()) { "Tale $it.cbz" } + "TALE 9.cbz" + "Cafe\u0301.cbz"
        world.onShare += many.last()
        val found = askAll(many)
        assertEquals(2, world.asked)
        assertTrue(found.getValue(many[8]).missing)
        assertEquals(Presence.PRESENT, found.getValue(many.last()).presence)
    }

    @Test
    fun aVolumeNotMountedIsUnreachableNotMissing() {
        val path = "/storage/1234-ABCD/Comics/a.cbz"
        val gone = check.quick(path)
        assertEquals(Presence.UNREACHABLE, gone.presence)
        assertFalse(gone.missing)
        world.mountedRoots += "/storage/1234-ABCD"
        assertEquals(Presence.MISSING, check.quick(path).presence)
        world.files += path
        assertEquals(Presence.PRESENT, check.quick(path).presence)
    }

    @Test
    fun oneListLooksAtEachVolumeAndFolderOnce() {
        world.mountedRoots += "/storage/1234-ABCD"
        world.listings["/net/s1/Comics"] = setOf("a.cbz")
        val seen = PresenceCheck.Seen()
        for (i in 1..5) {
            check.quick("/storage/1234-ABCD/Comics/$i.cbz", seen)
            check.quick("/net/s1/Comics/$i.cbz", seen)
        }
        assertEquals(1, world.mountChecks)
        assertEquals(setOf("/net/s1/Comics"), seen.names.keys)
    }

    @Test
    fun aShareRemovedFromTheAppMakesItsBooksMissingAtOnce() {
        val f = check.quick("/net/gone/Comics/a.cbz")
        assertTrue(f.missing)
        assertFalse(check.asks("/net/gone/Comics/a.cbz", f))
    }

    @Test
    fun anUnreachableShareIsNeverAsked() {
        world.unreachable += "s1"
        world.statsKept += "/net/s1/a.cbz"
        val f = check.quick("/net/s1/a.cbz")
        assertEquals(found(Presence.UNREACHABLE, true), f)
        assertFalse(check.asks("/net/s1/a.cbz", f))
    }

    @Test
    fun keptStatsAndListingsShowFirstThenTheShareSettles() {
        world.statsKept += "/net/s1/a.cbz"
        world.listings["/net/s1/Comics"] = setOf("b.cbz")
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/a.cbz"))
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/Comics/b.cbz"))
        // Left out of its folder's kept listing: missing, until the share says.
        val c = check.quick("/net/s1/Comics/c.cbz")
        assertEquals(found(Presence.MISSING, false), c)
        assertFalse(c.missing)
        assertTrue(check.asks("/net/s1/Comics/c.cbz", c))
        assertEquals(found(Presence.UNKNOWN, false), check.quick("/net/s1/Other/d.cbz"))

        world.onShare += "/net/s1/Comics/c.cbz"
        assertEquals(found(Presence.PRESENT, true), check.stat("/net/s1/Comics/c.cbz"))
        assertEquals(found(Presence.MISSING, true), check.stat("/net/s1/a.cbz"))
    }

    @Test
    fun answersStandUntilTheAppChangesASharesOrTimePasses() {
        assertEquals(Presence.MISSING, check.stat("/net/s1/a.cbz").presence)
        assertEquals(found(Presence.MISSING, true), check.quick("/net/s1/a.cbz"))
        world.changes++
        assertEquals(found(Presence.UNKNOWN, false), check.quick("/net/s1/a.cbz"))

        check.stat("/net/s1/a.cbz")
        world.clock += PresenceCheck.MEMO_MS
        assertEquals(found(Presence.UNKNOWN, false), check.quick("/net/s1/a.cbz"))
    }

    @Test
    fun everyAnswerIsKeptUntilItsTimePasses() {
        val memo = PresenceCheck.Memo()
        val check = PresenceCheck(world, memo)
        val paths = (1..5_000).map { "/net/s1/$it.cbz" }
        paths.forEach { check.stat(it) }
        assertEquals(emptyList<String>(), paths.filter { check.asks(it, check.quick(it)) })
        // The first asked again, only its new answer is still good when the others' time is up.
        world.clock += 1
        check.stat(paths[0])
        world.clock += PresenceCheck.MEMO_MS - 1
        check.stat("/net/s1/new.cbz")
        assertEquals(listOf(paths[0]), paths.filter { memo.get(it) != null })
    }

    @Test
    fun aFolderListedSinceAnAnswerOutranksIt() {
        assertTrue(check.stat("/net/s1/Comics/a.cbz").missing)
        world.clock += 1
        // Put back from elsewhere, then seen as its folder is browsed.
        world.listings["/net/s1/Comics"] = setOf("a.cbz")
        world.listedAt["/net/s1/Comics"] = world.clock
        val f = check.quick("/net/s1/Comics/a.cbz")
        assertEquals(found(Presence.PRESENT, true), f)
        assertFalse(check.asks("/net/s1/Comics/a.cbz", f))
        // A folder listed before the answer leaves it standing.
        world.listedAt["/net/s1/Comics"] = world.clock - 2
        assertTrue(check.quick("/net/s1/Comics/a.cbz").missing)
    }

    @Test
    fun aFolderJustListedSettlesItsItemsUntilTimePasses() {
        world.statsKept += "/net/s1/Comics/gone.cbz"
        world.listings["/net/s1/Comics"] = setOf("a.cbz")
        world.listedAt["/net/s1/Comics"] = world.clock
        assertEquals(found(Presence.PRESENT, true), check.quick("/net/s1/Comics/a.cbz"))
        assertTrue(check.quick("/net/s1/Comics/gone.cbz").missing)
        world.clock += PresenceCheck.MEMO_MS
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/Comics/a.cbz"))
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/Comics/gone.cbz"))
        assertEquals(0, world.asked)
    }

    @Test
    fun aFailingShareIsUnreachableAndNothingIsKept() {
        world.failing = true
        assertEquals(found(Presence.UNREACHABLE, true), check.stat("/net/s1/a.cbz"))
        assertEquals(found(Presence.UNKNOWN, false), check.quick("/net/s1/a.cbz"))
    }

    @Test
    fun volumeRootsAreTheirTopFolders() {
        assertEquals("/storage/1234-ABCD", BookLocation.volumeRoot("/storage/1234-ABCD/x/y.cbz"))
        assertEquals("/mnt/media_rw/1234-ABCD", BookLocation.volumeRoot("/mnt/media_rw/1234-ABCD/y.cbz"))
        assertNull(BookLocation.volumeRoot("/storage/emulated/0/y.cbz"))
        assertNull(BookLocation.volumeRoot("/net/s1/y.cbz"))
        assertEquals("volume:1234-ABCD", BookLocation.of("/storage/1234-ABCD/x/y.cbz"))
    }
}
