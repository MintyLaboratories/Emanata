package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import minty.emanata.reader.PageDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Scaling
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DetailStoreTest {

    private class FakeDetail(val name: String, override val byteCount: Long = 0L) : PageDetail {
        @Volatile var released = false
        override fun render(region: Region, width: Int, height: Int, linear: Boolean, scaling: Scaling): Bitmap = throw UnsupportedOperationException()
        override fun release() {
            released = true
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = DetailStore<String>(scope, Dispatchers.IO)
    private val loads = AtomicInteger()
    private val made = HashMap<String, FakeDetail>()

    private fun loader(key: String): () -> PageDetail = {
        loads.incrementAndGet()
        FakeDetail(key).also { synchronized(made) { made[key] = it } }
    }

    private fun detail(key: String) = synchronized(made) { made.getValue(key) }

    /** Gates loads and renders wait at until the test opens them; all opened after it. */
    private val gates = ArrayList<CountDownLatch>()

    private fun gate() = CountDownLatch(1).also { gates += it }

    @After
    fun tearDown() {
        gates.forEach { it.countDown() }
        scope.cancel()
    }

    @Test
    fun pageLoadsOnceForEveryRender() {
        val results = ArrayList<String>()
        store.render("a", listOf("a"), loader("a"), { (it as FakeDetail).name + 1 }) { results += it }
        store.render("a", listOf("a"), loader("a"), { (it as FakeDetail).name + 2 }) { results += it }
        idleUntil("both renders delivered") { results.size == 2 }
        assertEquals(listOf("a1", "a2"), results.sorted())
        assertEquals(1, loads.get())
    }

    @Test
    fun anotherItemDropsAndFreesThePages() {
        var done = 0
        store.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        store.render("b", listOf("b"), loader("b"), { it }) { done++ }
        idleUntil("b rendered") { done == 2 }
        assertTrue(detail("a").released)
        assertFalse(detail("b").released)
        assertEquals(setOf("b"), store.keys)
    }

    @Test
    fun spreadHalvesAreKeptTogether() {
        var done = 0
        store.render("left", listOf("left", "right"), loader("left"), { it }) { done++ }
        store.prepare("right", listOf("left", "right"), loader("right"))
        store.render("right", listOf("left", "right"), loader("right"), { it }) { done++ }
        idleUntil("both halves rendered") { done == 2 }
        assertEquals(setOf("left", "right"), store.keys)
        assertEquals(2, loads.get())
        assertFalse(detail("left").released)
        assertFalse(detail("right").released)
    }

    @Test
    fun aPageZoomedWithNothingToLoadLetsGoOfItsLoadedDetailButNotItsPartners() {
        var done = 0
        for (key in listOf("left", "right")) store.render(key, listOf("left", "right"), loader(key), { it }) { done++ }
        idleUntil("both halves rendered") { done == 2 }
        store.zoom("left", listOf("left", "left", "right"))
        assertTrue(detail("left").released)
        assertFalse(detail("right").released)
        assertEquals("left", store.focus)
        store.zoom("other", listOf("other"))
        assertTrue(detail("right").released)
        assertEquals("nothing loaded", 2, loads.get())
        assertTrue(store.keys.isEmpty())
    }

    @Test
    fun aPageLetGoWhileItLoadsForARenderServesItAndIsFreed() {
        val proceed = gate()
        var done = 0
        var failed = 0
        store.render("a", listOf("a"), {
            proceed.await()
            loader("a")()
        }, { it }, failed = { failed++ }) { done++ }
        store.letGo()
        proceed.countDown()
        idleUntil("the render over") { done + failed == 1 }
        assertEquals(1, done)
        idleUntil("the page freed") { detail("a").released }
        assertTrue(store.keys.isEmpty())
        // One no render waits for goes at once.
        store.render("b", listOf("b"), loader("b"), { it }) { done++ }
        idleUntil("b rendered") { done == 2 }
        store.letGo()
        assertTrue(detail("b").released)
        assertTrue(store.keys.isEmpty())
    }

    @Test
    fun pageDroppedMidRenderIsFreedOnceTheRenderEnds() {
        val started = CountDownLatch(1)
        val proceed = gate()
        var done = 0
        store.render("a", listOf("a"), loader("a"), {
            started.countDown()
            proceed.await()
            it
        }) { done++ }
        idleUntil("the render started") { started.count == 0L }
        store.clear()
        assertFalse(detail("a").released)
        proceed.countDown()
        idleUntil("the page freed") { detail("a").released }
        assertTrue(detail("a").released)
        assertTrue(store.keys.isEmpty())
    }

    @Test
    fun canceledRenderDeliversNothing() {
        val started = CountDownLatch(1)
        val proceed = gate()
        var done = 0
        val job = store.render("a", listOf("a"), loader("a"), {
            started.countDown()
            proceed.await()
            it
        }) { done++ }
        idleUntil("the render started") { started.count == 0L }
        job.cancel()
        proceed.countDown()
        idleUntil("the canceled render ended") { job.isCompleted }
        assertEquals(0, done)
        // The page stays for the next render.
        store.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        assertEquals(1, loads.get())
    }

    @Test
    fun failedLoadGivesNothingAndIsTriedAgain() {
        var done = 0
        val job = store.render("a", listOf("a"), { throw OutOfMemoryError("synthetic") }, { it }) { done++ }
        idleUntil("the failed render ended") { job.isCompleted }
        assertEquals(0, done)
        idleUntil("the failed page forgotten") { store.keys.isEmpty() }
        assertTrue(store.keys.isEmpty())

        store.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        assertEquals(1, done)
        assertEquals(1, loads.get())
    }

    @Test
    fun aLoadFailingBeforeTheStoreHoldsItIsStillForgotten() {
        // Loads run in the caller's thread: the load fails, and its completion is heard, before the store's call returns.
        val now = DetailStore<String>(scope, Dispatchers.Unconfined)
        var failed = 0
        now.render("a", listOf("a"), { throw OutOfMemoryError("synthetic") }, { it }, failed = { failed++ }) { }
        idleUntil("a's load failed") { failed == 1 }
        assertTrue(now.keys.isEmpty())
    }

    @Test
    fun failedLoadOrRenderCallsFailedInstead() {
        var failed = 0
        var done = 0
        store.render("a", listOf("a"), { throw IllegalStateException("synthetic") }, { it }, failed = { failed++ }) { done++ }
        idleUntil("a's load failed") { failed == 1 }
        store.render("b", listOf("b"), loader("b"), { throw OutOfMemoryError("synthetic") }, failed = { failed++ }) { done++ }
        idleUntil("b's render failed") { failed == 2 }
        assertEquals(2, failed)
        assertEquals(0, done)
    }

    @Test
    fun pageDroppedBeforeItsRenderStartsCallsFailed() {
        val proceed = gate()
        var failed = 0
        var done = 0
        store.render("a", listOf("a"), {
            proceed.await()
            FakeDetail("a")
        }, { it }, failed = { failed++ }) { done++ }
        store.clear()
        proceed.countDown()
        idleUntil("the dropped render failed") { failed == 1 }
        assertEquals(1, failed)
        assertEquals(0, done)
    }

    @Test
    fun pageDroppedBeforeItsRenderStartsCallsDroppedWhenGiven() {
        val proceed = gate()
        var failed = 0
        var dropped = 0
        store.render("a", listOf("a"), {
            proceed.await()
            FakeDetail("a")
        }, { it }, failed = { failed++ }, dropped = { dropped++ }) { }
        // Another page's render keeping only its own.
        store.render("b", listOf("b"), loader("b"), { it }) { }
        proceed.countDown()
        idleUntil("the render told it was dropped") { dropped == 1 }
        assertEquals(1, dropped)
        assertEquals(0, failed)
        // A failed load still fails.
        store.render("c", listOf("c"), { throw IllegalStateException("synthetic") }, { it }, failed = { failed++ }, dropped = { dropped++ }) { }
        idleUntil("c's load failed") { failed == 1 }
        assertEquals(1, dropped)
    }

    @Test
    fun canceledRenderCallsNeitherCallback() {
        val proceed = gate()
        var calls = 0
        val job = store.render("a", listOf("a"), {
            proceed.await()
            FakeDetail("a")
        }, { it }, failed = { calls++ }) { calls++ }
        job.cancel()
        store.clear()
        proceed.countDown()
        // The callbacks run within the render's job: none can come once it ended.
        idleUntil("the canceled render ended") { job.isCompleted }
        assertEquals(0, calls)
    }

    /** How near each page is, as [DetailStore.rank] reads it; pages not named are too far. */
    private val ranks = HashMap<String, Int>()

    private fun madeStore(budget: Long) = DetailStore<String>(scope, Dispatchers.IO).also { s ->
        s.budget = budget
        s.rank = { ranks[it] }
    }

    /** Says [key]'s detail, of [bytes], is being made from now. */
    private fun DetailStore<String>.make(key: String, bytes: Long) {
        coming = { DetailStore.Coming(key, bytes) }
        trim()
    }

    @Test
    fun aMadeDetailServesRendersWithoutALoad() {
        ranks["a"] = 0
        val s = madeStore(1_000)
        s.offer("a", FakeDetail("model"))
        assertTrue(s.made("a"))
        assertTrue(s.loaded("a"))
        var got: String? = null
        s.render("a", listOf("a"), loader("a"), { (it as FakeDetail).name }) { got = it }
        idleUntil("a rendered") { got != null }
        assertEquals("model", got)
        assertEquals(0, loads.get())
    }

    @Test
    fun aMadeDetailThatFailsToRenderIsLetGoOfAndTheNextRenderLoadsThePage() {
        ranks["a"] = 0
        val s = madeStore(1_000)
        val broken = FakeDetail("model")
        s.offer("a", broken)
        var failed = 0
        s.render("a", listOf("a"), loader("a"), { d -> if (d === broken) throw IllegalStateException("synthetic") else (d as FakeDetail).name }, failed = { failed++ }) { }
        idleUntil("the made detail's render failed") { failed == 1 }
        assertFalse(s.made("a"))
        assertTrue("freed once its render ended", broken.released)
        var got: String? = null
        s.render("a", listOf("a"), loader("a"), { (it as FakeDetail).name }) { got = it }
        idleUntil("a rendered from its page") { got != null }
        assertEquals("a", got)
        assertEquals(1, loads.get())
    }

    @Test
    fun aMadeDetailTakesTheLoadedOnesPlaceAndFreesIt() {
        ranks["a"] = 0
        val s = madeStore(1_000)
        var done = 0
        s.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        val model = FakeDetail("model")
        s.offer("a", model)
        assertTrue(detail("a").released)
        assertFalse(model.released)
        assertTrue(s.made("a"))
    }

    @Test
    fun madeDetailsFillTheBudgetNearestFirstAndNoFurther() {
        val s = madeStore(100)
        val made = (0 until 5).map { FakeDetail("p$it", 40) }
        made.forEachIndexed { i, d ->
            ranks["p$i"] = i
            s.offer("p$i", d)
            assertTrue("within the budget after page $i", s.heldBytes <= 100)
        }
        assertEquals(setOf("p0", "p1"), s.keys)
        assertEquals(80L, s.heldBytes)
        assertEquals(listOf(false, false, true, true, true), made.map { it.released })
        // A nearer page coming in sends the farthest out.
        ranks["q"] = 0
        ranks["p0"] = 1
        ranks["p1"] = 2
        val q = FakeDetail("q", 40)
        s.offer("q", q)
        assertEquals(setOf("q", "p0"), s.keys)
        assertTrue(made[1].released)
        assertFalse(q.released)
    }

    @Test
    fun roomForADetailToComeIsMadeOfTheOnesOfferingItWouldLetGoOf() {
        val s = madeStore(100)
        ranks["before"] = 2
        ranks["read"] = 0
        ranks["next"] = 1
        val before = FakeDetail("before", 45)
        val read = FakeDetail("read", 45)
        s.offer("before", before)
        s.offer("read", read)
        // Small enough beside them, or for a page too far to keep its own: nothing goes.
        s.make("next", 10)
        s.make("far", 45)
        assertEquals(setOf("before", "read"), s.keys)
        s.make("next", 45)
        assertTrue(before.released)
        assertFalse(read.released)
        s.offer("next", FakeDetail("next", 45))
        assertEquals(setOf("read", "next"), s.keys)
        // One farther than those held would go itself: they stay.
        ranks["later"] = 3
        s.make("later", 45)
        assertEquals(setOf("read", "next"), s.keys)
    }

    @Test
    fun aDetailToComeTakesItsRoomAtTheTurnThatBringsItNearer() {
        val s = madeStore(100)
        ranks += mapOf("read" to 0, "next" to 1, "later" to 3)
        val read = FakeDetail("read", 45)
        s.offer("read", read)
        s.offer("next", FakeDetail("next", 45))
        s.make("later", 45)
        assertEquals("the farthest itself", setOf("read", "next"), s.keys)
        ranks += mapOf("read" to 2, "next" to 0, "later" to 1)
        s.trim()
        assertTrue(read.released)
        assertEquals(setOf("next"), s.keys)
        // Stopped: it counts no more.
        s.coming = { null }
        s.offer("read", FakeDetail("read", 45))
        assertEquals(setOf("read", "next"), s.keys)
    }

    @Test
    fun aDetailToComeCountsInPlaceOfTheOneHeldForItsPage() {
        val s = madeStore(100)
        ranks += mapOf("read" to 0, "next" to 1)
        s.offer("read", FakeDetail("read", 45))
        val old = FakeDetail("next", 45)
        s.offer("next", old)
        s.make("next", 50)
        assertFalse(old.released)
    }

    @Test
    fun aPlainDetailShownStaysWhileItsPagesMadeOneIsToCome() {
        val s = madeStore(100)
        ranks += mapOf("zoomed" to 0, "mate" to 0)
        val both = listOf("zoomed", "mate")
        s.prepare("mate", both) { FakeDetail("mate", 45) }
        s.prepare("zoomed", both) { FakeDetail("zoomed", 45) }
        idleUntil("both loaded") { both.all(s::loaded) }
        s.make("mate", 60)
        assertEquals(both.toSet(), s.keys)
    }

    @Test
    fun roomForADetailToComeIsNeverMadeOfThePageZoomed() {
        val s = madeStore(100)
        ranks["zoomed"] = 2
        ranks["next"] = 1
        val zoomed = FakeDetail("zoomed", 60)
        s.offer("zoomed", zoomed)
        s.prepare("zoomed", listOf("zoomed"), loader("zoomed"))
        s.make("next", 60)
        assertFalse(zoomed.released)
    }

    @Test
    fun madeDetailsCountBesideTheLoadedOnesOfTheItemZoomed() {
        val s = madeStore(100)
        ranks["next"] = 1
        s.offer("next", FakeDetail("next", 40))
        var done = 0
        s.render("shown", listOf("shown"), { FakeDetail("shown", 80) }, { it }) { done++ }
        idleUntil("shown rendered") { done == 1 }
        // The zoomed page's own detail stays; the next page's goes to keep within the budget.
        idleUntil("within the budget") { s.keys == setOf("shown") }
        assertTrue(s.heldBytes <= 100)
    }

    @Test
    fun thePageZoomedKeepsItsMadeDetailOverTheBudgetItsPartnersGoesFirst() {
        val s = madeStore(100)
        // A spread whose zoomed page is the farther, as a column may show it.
        ranks["zoomed"] = 1
        ranks["partner"] = 0
        var done = 0
        s.render("zoomed", listOf("zoomed", "partner"), loader("zoomed"), { it }, zoom = true) { done++ }
        idleUntil("zoomed rendered") { done == 1 }
        val partner = FakeDetail("partner", 60)
        s.offer("partner", partner)
        // The zoomed page's own detail made again: over the budget, the partner's goes.
        val zoomed = FakeDetail("zoomed", 60)
        s.offer("zoomed", zoomed)
        assertFalse(zoomed.released)
        assertTrue(partner.released)
        assertEquals(setOf("zoomed"), s.keys)
        // A smaller budget lets go of it neither.
        s.budget = 10
        s.trim()
        assertFalse(zoomed.released)
        // Its view gone, it is a page like any other.
        s.drop(listOf("zoomed"))
        assertTrue(zoomed.released)
    }

    @Test
    fun aRenderNotForAZoomLeavesThePageZoomedAsItWas() {
        val s = madeStore(100)
        s.prepare("zoomed", listOf("zoomed"), loader("zoomed"))
        var done = 0
        s.render("band", listOf("zoomed", "band"), loader("band"), { it }) { done++ }
        idleUntil("band rendered") { done == 1 }
        assertEquals("zoomed", s.focus)
    }

    @Test
    fun madeDetailsOfPagesNoLongerNearAreLetGoOf() {
        val s = madeStore(1_000)
        ranks["a"] = 0
        ranks["b"] = 1
        val a = FakeDetail("a")
        val b = FakeDetail("b")
        s.offer("a", a)
        s.offer("b", b)
        // The reader turned on: a is behind, out of reach.
        ranks.remove("a")
        ranks["b"] = 0
        s.trim()
        assertTrue(a.released)
        assertFalse(b.released)
        assertEquals(setOf("b"), s.keys)
    }

    @Test
    fun aMadeDetailOfTheItemZoomedStaysThoughFar() {
        val s = madeStore(1_000)
        val a = FakeDetail("a")
        ranks["a"] = 0
        s.offer("a", a)
        var done = 0
        s.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        ranks.remove("a")
        s.trim()
        assertFalse(a.released)
        assertEquals(0, loads.get())
        // Its view gone, it is a far page like any other.
        s.drop(listOf("a"))
        assertTrue(a.released)
    }

    @Test
    fun anotherItemOrADetachedViewKeepsMadeDetailsWhileChangedOnesAndClearFreeThem() {
        val s = madeStore(1_000)
        ranks["next"] = 1
        val next = FakeDetail("next")
        s.offer("next", next)
        var done = 0
        s.render("a", listOf("a"), loader("a"), { it }) { done++ }
        idleUntil("a rendered") { done == 1 }
        assertEquals(setOf("a", "next"), s.keys)
        s.drop(listOf("a", "next"))
        assertTrue(detail("a").released)
        assertFalse(next.released)
        s.dropMade()
        assertTrue(next.released)
        assertTrue(s.keys.isEmpty())
        val again = FakeDetail("again")
        s.offer("next", again)
        s.clear()
        assertTrue(again.released)
    }

    @Test
    fun madeDetailsNamedAreLetGoOfAloneLoadedOnesStay() {
        val s = madeStore(1_000)
        ranks["a"] = 0
        ranks["b"] = 1
        val a = FakeDetail("a")
        val b = FakeDetail("b")
        s.offer("a", a)
        s.offer("b", b)
        var done = 0
        s.render("shown", listOf("shown"), loader("shown"), { it }) { done++ }
        idleUntil("shown rendered") { done == 1 }
        s.dropMade(listOf("a", "shown"))
        assertTrue(a.released)
        assertFalse(b.released)
        assertFalse(detail("shown").released)
        assertEquals(setOf("b", "shown"), s.keys)
    }

    @Test
    fun budgetIsASixteenthOfRamWithinBounds() {
        val gib = 1024L * 1024 * 1024
        assertEquals(DetailStore.MAX_BUDGET, DetailStore.budget(8 * gib))
        assertEquals(gib / 16, DetailStore.budget(gib))
        assertEquals(32L * 1024 * 1024, DetailStore.budget(gib / 64))
    }
}
