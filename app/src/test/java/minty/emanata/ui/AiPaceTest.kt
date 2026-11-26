package minty.emanata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reader's pace of turns, how far ahead AI work starts to keep up with it, and when it holds off. */
class AiPaceTest {
    private var now = 0L
    private val pace = TurnPace { now }

    private fun turnEvery(ms: Long, vararg items: Int) {
        for (item in items) {
            pace.turned(item)
            now += ms
        }
    }

    @Test
    fun aPaceIsKnownAfterTwoTurnsInARowAndIsTheirMedian() {
        pace.turned(0)
        now += 3_000
        pace.turned(1)
        assertNull(pace.paceMs)
        now += 5_000
        pace.turned(2)
        now += 4_000
        pace.turned(3)
        assertEquals(4_000L, pace.paceMs)
        now += 1_000
        pace.turned(4)
        assertEquals("the last three", 4_000L, pace.paceMs)
        assertEquals(0L, pace.dwellMs)
    }

    @Test
    fun aJumpOrATurnBackStartsOver() {
        turnEvery(3_000, 0, 1, 2)
        assertEquals(3_000L, pace.paceMs)
        pace.turned(10)
        assertNull(pace.paceMs)
        turnEvery(3_000, 10, 11, 12)
        assertEquals(3_000L, pace.paceMs)
        pace.turned(11)
        assertNull(pace.paceMs)
    }

    @Test
    fun noLeadWhilePagesAreDoneBeforeTheReaderMovesOn() {
        assertEquals(0, AiLead.of(5_000, null, 0))
        assertEquals(0, AiLead.of(5_000, 8_000, 0))
        assertEquals(0, AiLead.of(5_000, 8_000, 3_000))
        assertEquals("a reader staying past its pace reads slower now", 0, AiLead.of(5_000, 3_000, 3_000))
        assertEquals(0, AiLead.of(0, 3_000, 0))
    }

    @Test
    fun turningFasterThanPagesAreDoneStartsAtThePageReachedOnceOneIsDone() {
        // 5 s a page, a turn every 3 s: the next page would show processed for its last second only; the one after, all of it.
        assertEquals(2, AiLead.of(5_000, 3_000, 0))
        // 2 s into this page: the next comes at 1 s, the one after at 4 s, shown processed for 2 of its 3 s.
        assertEquals(2, AiLead.of(5_000, 3_000, 2_000))
        // 3.4 s a page, a turn every 3 s: the next shows processed for 2.6 of its 3 s.
        assertEquals(1, AiLead.of(3_400, 3_000, 0))
        assertEquals(1, AiLead.of(5_000, 8_000, 4_000))
        assertEquals("at most so far ahead", AiLead.MAX, AiLead.of(60_000, 1_000, 0))
    }

    @Test
    fun theGapsAreTheLastTurnsInARowOldestFirst() {
        turnEvery(1_000, 0)
        turnEvery(2_000, 1)
        turnEvery(3_000, 2)
        turnEvery(4_000, 3, 4)
        assertEquals(listOf(2_000L, 3_000L, 4_000L), pace.gapsMs)
        pace.turned(3)
        assertEquals("a turn back starts over", emptyList<Long>(), pace.gapsMs)
    }

    @Test
    fun twoTurnsInARowFasterThanAPageHoldForTheLastTurnPlusAFifth() {
        assertEquals(1_200L, AiHold.of(5_000, listOf(1_000, 1_000), 0))
        assertEquals("the last turn's interval", 960L, AiHold.of(5_000, listOf(1_000, 800), 0))
        assertEquals("the oldest gap left out", 960L, AiHold.of(5_000, listOf(9_000, 1_000, 800), 0))
        assertEquals("less the time on the item", 200L, AiHold.of(5_000, listOf(1_000, 1_000), 1_000))
        assertEquals("the item dwelt on releases it", 0L, AiHold.of(5_000, listOf(1_000, 1_000), 1_200))
        assertEquals(0L, AiHold.of(5_000, listOf(1_000, 1_000), 9_000))
    }

    @Test
    fun theHoldIsAtMostTheFlippingPaceOrAPagesTime() {
        assertEquals(1_500L, AiHold.of(5_000, listOf(1_400, 1_400), 0))
        assertEquals("however slow the chain", 1_500L, AiHold.of(30_000, listOf(1_400, 1_400), 0))
        assertEquals(500L, AiHold.of(5_000, listOf(1_400, 1_400), 1_000))
        assertEquals("a page's time", 1_100L, AiHold.of(1_100, listOf(1_000, 1_000), 0))
    }

    @Test
    fun readingSlowerThanFlippingIsNeverHeld() {
        assertEquals(0L, AiHold.of(5_000, listOf(3_000, 3_000), 0))
        assertEquals("a chain slower than the reading pace", 0L, AiHold.of(27_000, listOf(20_000, 20_000), 0))
        assertEquals("at the flipping pace", 0L, AiHold.of(5_000, listOf(1_500, 1_500), 0))
        assertEquals("the last turn alone a flip", 0L, AiHold.of(5_000, listOf(3_000, 1_000), 0))
        assertEquals("the one before alone a flip", 0L, AiHold.of(5_000, listOf(1_000, 3_000), 0))
    }

    @Test
    fun flippingSteadilyTheNextTurnComesWhileHeld() {
        for (pageMs in listOf(600L, 5_000L, 30_000L)) {
            val flip = minOf(pageMs, AiHold.FLIP_MS)
            for (gap in listOf(100L, flip / 2, flip * 9 / 10, flip - 1)) {
                assertTrue("$gap ms turns, $pageMs ms a page", AiHold.of(pageMs, listOf(gap, gap), 0) > gap)
            }
        }
    }

    @Test
    fun noHoldUnlessBothLastTurnsAreFasterThanAPage() {
        assertEquals("one turn", 0L, AiHold.of(5_000, listOf(1_000), 0))
        assertEquals("none", 0L, AiHold.of(5_000, emptyList(), 0))
        assertEquals("the last one slower", 0L, AiHold.of(5_000, listOf(1_000, 5_000), 0))
        assertEquals("the one before slower", 0L, AiHold.of(5_000, listOf(6_000, 1_000), 0))
        assertEquals("the oldest of three faster alone", 0L, AiHold.of(5_000, listOf(1_000, 6_000, 1_000), 0))
        assertEquals("a page time not known", 0L, AiHold.of(0, listOf(1_000, 1_000), 0))
    }
}
