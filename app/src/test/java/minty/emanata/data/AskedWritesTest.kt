package minty.emanata.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import minty.emanata.testing.awaitJob
import minty.emanata.testing.awaitUntil
import minty.emanata.util.AppDispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** Writes asked for with a tap: made though their screen closes, and in the order asked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AskedWritesTest {

    private val done: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val screen = CoroutineScope(SupervisorJob() + AppDispatchers.io)
    private val read = AskedWrites.Kind.READ
    private val holds = ArrayList<CompletableDeferred<Unit>>()

    /** No write of a failed test holds up the next. */
    @After
    fun release() = holds.forEach { it.complete(Unit) }

    private fun hold() = CompletableDeferred<Unit>().also { holds += it }

    /** Asks for write [name] about [paths], what it reads first held by [hold]; returns once it reads. */
    private fun ask(name: String, vararg paths: String, kind: AskedWrites.Kind = read, hold: CompletableDeferred<Unit> = CompletableDeferred(Unit)): Job {
        val reading = CompletableDeferred<Unit>()
        val job = screen.launch {
            AskedWrites.make(kind.at(paths.toList()), name, read = {
                reading.complete(Unit)
                hold.await()
            }) { done += name }
            done += "$name told"
        }
        runBlocking { reading.await() }
        return job
    }

    @Test
    fun aWriteIsMadeThoughItsScreenClosesAndNothingRunsThereAfter() {
        val hold = hold()
        val job = ask("one", "/books/one.cbz", hold = hold)
        screen.cancel()
        hold.complete(Unit)
        awaitJob("the write", job)
        assertEquals(listOf("one"), done)
        assertEquals("one", AskedWrites.made.value!!.by)
        assertFalse(AskedWrites.busy)
    }

    @Test
    fun aLaterWriteAboutTheSameWaitsForTheEarlierOne() {
        val hold = hold()
        val first = ask("first", "/net/s1/a.cbz", "/books/b.cbz", hold = hold)
        val second = ask("second", "/net/s1/Series")
        assertNull("made before the one asked for earlier", runBlocking { withTimeoutOrNull(300) { second.join() } })
        assertTrue(AskedWrites.pending(read.at(listOf("/net/s1/c.cbz"))))
        hold.complete(Unit)
        awaitJob("the first", first)
        awaitJob("the second", second)
        assertEquals(listOf("first", "second"), done.filter { !it.endsWith("told") })
        assertFalse(AskedWrites.pending(read.at(listOf("/net/s1/c.cbz"))))
    }

    @Test
    fun writesAboutOtherThingsDoNotWait() {
        val hold = hold()
        val slow = ask("slow", "/net/s1/a.cbz", hold = hold)
        awaitJob("another share", ask("share", "/net/s2/a.cbz"))
        awaitJob("the device", ask("device", "/books/a.cbz"))
        awaitJob("another kind", ask("favorite", "/net/s1/a.cbz", kind = AskedWrites.Kind.FAVORITES))
        assertFalse(slow.isCompleted)
        hold.complete(Unit)
        awaitJob("the slow one", slow)
    }

    @Test
    fun aReadThatFailsHoldsUpNothingAfterIt() {
        val told = CompletableDeferred<Throwable?>()
        screen.launch {
            told.complete(runCatching { AskedWrites.make(read.at(listOf("/books/a.cbz")), read = { error("gone") }) {} }.exceptionOrNull())
        }
        assertEquals("gone", runBlocking { told.await() }!!.message)
        awaitJob("the next", ask("next", "/books/a.cbz"))
        awaitUntil("none left") { !AskedWrites.busy }
    }

    @Test
    fun aWriteAfterOneWhoseReadFailedStillWaitsForTheFirst() {
        val hold = hold()
        val first = ask("first", "/books/a.cbz", hold = hold)
        val failing = CompletableDeferred<Unit>()
        val failed = screen.launch {
            runCatching {
                AskedWrites.make(read.at(listOf("/books/a.cbz")), read = {
                    failing.complete(Unit)
                    error("gone")
                }) {}
            }
        }
        runBlocking { failing.await() }
        val third = ask("third", "/books/a.cbz")
        assertNull("made before the first", runBlocking { withTimeoutOrNull(300) { third.join() } })
        hold.complete(Unit)
        for (job in listOf(first, failed, third)) awaitJob("each", job)
        assertEquals(listOf("first", "third"), done.filter { !it.endsWith("told") })
    }

    @Test
    fun aWriteAboutEverythingComesAfterAllBeforeItAndBeforeAllAfterIt() {
        val holds = listOf(hold(), hold())
        val first = ask("read", "/net/s1/a.cbz", hold = holds[0])
        val second = ask("favorite", "/books/b.cbz", kind = AskedWrites.Kind.FAVORITES, hold = holds[1])
        val all = screen.launch { AskedWrites.make(AskedWrites.EVERYTHING, "all") { done += "all" } }
        awaitUntil("it asked for") { AskedWrites.pending(read.at(listOf("/net/s2/c.cbz"))) }
        val after = ask("after", "/net/s2/c.cbz")
        holds[0].complete(Unit)
        awaitJob("the first", first)
        assertNull("made before an earlier one", runBlocking { withTimeoutOrNull(300) { all.join() } })
        assertFalse(after.isCompleted)
        holds[1].complete(Unit)
        for (job in listOf(second, all, after)) awaitJob("each", job)
        assertEquals(listOf("read", "favorite", "all", "after"), done.filter { !it.endsWith("told") })
        assertFalse(AskedWrites.pending(read.at(listOf("/net/s2/c.cbz"))))
    }

    @Test
    fun aWriteAboutTwoPlacesHoldsUpLaterOnesAboutEither() {
        val hold = hold()
        val mixed = ask("mixed", "/net/s1/a.cbz", "/books/b.cbz", hold = hold)
        val device = ask("device", "/books/other.cbz")
        assertNull("made before the one asked for earlier", runBlocking { withTimeoutOrNull(300) { device.join() } })
        hold.complete(Unit)
        for (job in listOf(mixed, device)) awaitJob("each", job)
        assertEquals(listOf("mixed", "device"), done.filter { !it.endsWith("told") })
    }

    @Test
    fun aWriteOfAKindEverywhereWaitsForThatKindAloneAndHoldsUpLaterOnesOfIt() {
        val holds = listOf(hold(), hold(), hold())
        val favorites = AskedWrites.Kind.FAVORITES
        val share = ask("share", "/net/s1/a.cbz", kind = favorites, hold = holds[0])
        val device = ask("device", "/books/b.cbz", kind = favorites, hold = holds[1])
        val other = ask("read", "/net/s1/a.cbz", hold = holds[2])
        assertTrue(AskedWrites.pending(favorites.everywhere))
        assertFalse(AskedWrites.pending(AskedWrites.Kind.DROPPED.everywhere))
        val all = screen.launch { AskedWrites.make(favorites.everywhere, "all") { done += "all" } }
        awaitUntil("it asked for") { AskedWrites.pending(favorites.at(listOf("/net/s2/c.cbz"))) }
        val after = ask("after", "/net/s2/c.cbz", kind = favorites)
        holds[0].complete(Unit)
        awaitJob("the share's", share)
        assertNull("made before an earlier one", runBlocking { withTimeoutOrNull(300) { all.join() } })
        assertFalse(after.isCompleted)
        holds[1].complete(Unit)
        for (job in listOf(device, all, after)) awaitJob("each", job)
        assertFalse("another kind is not waited for", other.isCompleted)
        holds[2].complete(Unit)
        awaitJob("the read mark", other)
        assertEquals(listOf("share", "device", "all", "after", "read"), done.filter { !it.endsWith("told") })
        assertFalse(AskedWrites.pending(AskedWrites.EVERYTHING))
    }
}
