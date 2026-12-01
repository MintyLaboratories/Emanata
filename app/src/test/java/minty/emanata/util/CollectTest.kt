package minty.emanata.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** A garbage collection asked for: once, [Collect.DELAY_MS] after the last ask. */
class CollectTest {
    private val gc = Collect.gc
    private val later = Collect.later
    private val tasks = ArrayList<Pair<Long, Runnable>>()
    private var collections = 0

    @Before
    fun setUp() {
        Collect.gc = { collections++ }
        Collect.later = { ms, task -> tasks += ms to task }
    }

    @After
    fun tearDown() {
        Collect.gc = gc
        Collect.later = later
    }

    @Test
    fun collectsOnceTheDelayIsUp() {
        Collect.soon()
        assertEquals(0, collections)
        assertEquals(listOf(Collect.DELAY_MS), tasks.map { it.first })
        tasks.single().second.run()
        assertEquals(1, collections)
    }

    @Test
    fun asksCloseTogetherCollectOnceAfterTheLast() {
        Collect.soon()
        Collect.soon()
        tasks[0].second.run()
        assertEquals("the first ask's time is up, a later one waits", 0, collections)
        tasks[1].second.run()
        assertEquals(1, collections)
    }

    @Test
    fun asksApartCollectEachTime() {
        Collect.soon()
        tasks.removeAt(0).second.run()
        Collect.soon()
        tasks.removeAt(0).second.run()
        assertEquals(2, collections)
    }
}
