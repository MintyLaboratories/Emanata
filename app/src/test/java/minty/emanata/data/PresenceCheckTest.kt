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
        val denied = HashSet<String>()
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
            clock++
            if (failing) throw IOException("down")
            if (path in denied) throw RemoteException(RemoteException.Reason.DENIED)
            return path in onShare
        }
        /** Folders listed when asked: what each lists, null for a listing that left something out. */
        val lists = HashMap<String, Set<String>?>()
        var listed = 0
        var gone = false

        var tells = false

        override fun lists(path: String) = path in lists
        override fun listingTells(path: String) = tells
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

        /** Files whose names show, though the app may not read them. */
        val closed = HashSet<String>()
        var sees = true
        var accessChecks = 0

        override fun readable(path: String) = path !in closed
        override fun seesFiles(): Boolean {
            accessChecks++
            return sees
        }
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

    /** Without all files access Android still tells that a book is there, not what is in it. */
    @Test
    fun withoutAccessABookIsThereOnlyWhenItCanBeRead() {
        val closed = "/storage/emulated/0/Comics/a.cbz"
        val own = "/data/user/0/app/files/own.cbz"
        world.files += listOf(closed, own)
        world.closed += closed
        world.sees = false
        assertEquals(found(Presence.UNREACHABLE, true), check.quick(closed))
        assertEquals(found(Presence.PRESENT, true), check.quick(own))
        assertEquals(found(Presence.UNREACHABLE, true), check.quick("/storage/emulated/0/Comics/b.cbz"))
        world.sees = true
        assertEquals(found(Presence.PRESENT, true), check.quick(closed))
    }

    @Test
    fun oneListAsksForTheAccessOnce() {
        world.files += "/storage/emulated/0/Comics/1.cbz"
        val seen = PresenceCheck.Seen()
        for (i in 1..5) check.quick("/storage/emulated/0/Comics/$i.cbz", seen)
        assertEquals(1, world.accessChecks)
    }

    private fun askAll(paths: List<String>): Map<String, PresenceCheck.Found> =
        HashMap<String, PresenceCheck.Found>().also { all ->
            check.questions(paths).forEach { all += check.ask(it) }
            (paths - all.keys).forEach { all += check.ask(listOf(it)) }
        }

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
        assertEquals("those not listed are asked for", 1 to few.size + 100, world.listed to world.asked)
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

    /** As folders other apps serve, where asking for one item lists its folder too. */
    @Test
    fun aListingThatTellsAllSettlesWhatItLeavesOut() {
        val two = listOf("/net/s1/Many/a.cbz", "/net/s1/Many/b.cbz")
        world.tells = true
        world.lists["/net/s1/Many"] = setOf("a.cbz") + (1..1_000).map { "$it" }
        assertEquals(mapOf(two[0] to found(Presence.PRESENT, true), two[1] to found(Presence.MISSING, true)), askAll(two))
        assertEquals(1 to 0, world.listed to world.asked)
        assertTrue(two.none { check.asks(it, check.quick(it)) })
        // One left out of a listing not whole is asked for.
        world.clock += PresenceCheck.MEMO_MS
        world.lists["/net/s1/Many"] = null
        assertTrue(askAll(two).getValue(two[1]).missing)
        assertEquals(2, world.asked)
    }

    @Test
    fun aFolderLargeForTheItemsAskedForOrJustListedIsNotListedForThem() {
        val some = (1..PresenceCheck.LIST_FROM).map { "/net/s1/Many/$it.cbz" }
        world.lists["/net/s1/Many"] = emptySet()
        fun kept(entries: Int) {
            world.listings["/net/s1/Many"] = (1..entries).mapTo(HashSet()) { "$it" }
        }
        kept(some.size * PresenceCheck.ENTRIES_PER_ITEM)
        assertEquals(listOf(some), check.questions(some))
        world.listedAt["/net/s1/Many"] = world.clock
        assertEquals(some.map(::listOf), check.questions(some))
        world.clock += PresenceCheck.MEMO_MS
        assertEquals(listOf(some), check.questions(some))
        kept(some.size * PresenceCheck.ENTRIES_PER_ITEM + 1)
        assertEquals(some.map(::listOf), check.questions(some))
        // More of them make it worth it.
        val more = some + (100..120).map { "/net/s1/Many/$it.cbz" }
        assertEquals(listOf(more), check.questions(more))
    }

    /** As Windows with access-based enumeration: what the user may not read is not listed. */
    @Test
    fun itemsAShareLeavesOutOfItsListingButWillNotTellOfAreNotMissing() {
        val locked = (1..10).map { "/net/s1/Many/$it.cbz" }
        world.lists["/net/s1/Many"] = setOf("other.cbz")
        world.denied += locked
        repeat(2) {
            assertEquals(setOf(found(Presence.UNREACHABLE, true)), askAll(locked).values.toSet())
            assertEquals("just listed", emptyList<String>(), locked.filter { check.quick(it).missing })
        }
        world.denied.clear()
        assertTrue(askAll(locked).values.all { it.missing })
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
        check.stat(paths[0])
        world.clock += PresenceCheck.MEMO_MS - 2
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
    fun aFolderJustListedSettlesTheItemsInItUntilTimePasses() {
        world.statsKept += "/net/s1/Comics/gone.cbz"
        world.listings["/net/s1/Comics"] = setOf("a.cbz")
        world.listedAt["/net/s1/Comics"] = world.clock
        assertEquals(found(Presence.PRESENT, true), check.quick("/net/s1/Comics/a.cbz"))
        assertEquals("until the share says", found(Presence.MISSING, false), check.quick("/net/s1/Comics/gone.cbz"))
        assertEquals(0, world.asked)
        check.stat("/net/s1/Comics/gone.cbz")
        assertTrue(check.quick("/net/s1/Comics/gone.cbz").missing)
        world.clock += PresenceCheck.MEMO_MS
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/Comics/a.cbz"))
        assertEquals(found(Presence.PRESENT, false), check.quick("/net/s1/Comics/gone.cbz"))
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
