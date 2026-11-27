package minty.emanata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether AI keeps up with the reader: what an item read counts as, and when the window calls for an alert. */
class AiKeepUpTest {
    private var now = 0L

    /** The last alert, as kept across restarts. */
    private var alert: AiAlert? = null
    private val keepUp = keepUp()

    /** A window kept as the reader's is, as made again after a restart. */
    private fun keepUp() = AiKeepUp({ alert }, { alert = it }, { now })

    /** Takes [count] samples of [chain], [finished] or not; the last answer. */
    private fun take(chain: String, finished: Boolean, count: Int): Int? {
        var due: Int? = null
        repeat(count) { due = keepUp.sample(chain, finished) }
        return due
    }

    @Test
    fun fewerThanSevenFinishedOfTenIsDue() {
        assertNull(take("a", true, 6))
        assertNull("nine samples are no window", take("a", false, 3))
        assertEquals("6 of 10 finished", 6, keepUp.sample("a", false))
    }

    @Test
    fun sevenFinishedOfTenIsNotDue() {
        take("a", false, 3)
        assertNull(take("a", true, 7))
        // The window slides: the oldest unfinished sample drops out.
        assertNull(keepUp.sample("a", false))
        assertNull(keepUp.sample("a", true))
    }

    @Test
    fun theWindowIsTheLastTenSamples() {
        take("a", true, 7)
        // 7 finished then 3 not: 7 of 10.
        assertNull(take("a", false, 3))
        // The 4th unfinished pushes the first finished out: 6 of 10.
        assertEquals(6, keepUp.sample("a", false))
    }

    @Test
    fun anAlertDueStartsTheWindowOver() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        now += AiKeepUp.QUIET_MS
        assertNull("a fresh window", take("a", false, 9))
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun aChainIsAlertedAtMostOnceAnHour() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        assertEquals(AiAlert("a", 0), alert)
        now += AiKeepUp.QUIET_MS - 1
        assertNull("within the hour", take("a", false, 20))
        now += 1
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun theHourHoldsAcrossARestartWithTheSameChain() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        now += 60_000
        val restarted = keepUp()
        repeat(20) { assertNull("within the hour", restarted.sample("a", false)) }
        assertEquals(AiAlert("a", 0), alert)
    }

    @Test
    fun aRestartWithAnotherChainStartsTheHourOver() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        val restarted = keepUp()
        assertNull(restarted.sample("b", false))
        assertNull(alert)
        repeat(8) { restarted.sample("b", false) }
        assertEquals(0, restarted.sample("b", false))
    }

    @Test
    fun anotherChainStartsTheHourOverEvenBackToTheFirst() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        assertEquals("another chain is not quieted", 0, take("b", false, 10))
        keepUp.shown("b")
        now += 60_000
        assertEquals("back to the first: a plain reset", 0, take("a", false, 10))
    }

    @Test
    fun aChainReadWithoutAnAlertStillClearsTheHour() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        keepUp.sample("b", true)
        assertNull(alert)
        assertEquals(0, take("a", false, 10))
    }

    @Test
    fun anotherChainReadWithoutASampleStartsTheWindowAndTheHourOver() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        take("a", false, 9)
        keepUp.reading("b")
        assertNull("the hour started over", alert)
        keepUp.reading("a")
        assertNull("the window started over", take("a", false, 9))
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun theSameChainReadAgainKeepsTheWindowAndTheHour() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        now += AiKeepUp.QUIET_MS
        take("a", false, 9)
        keepUp.reading("a")
        assertEquals(AiAlert("a", 0), alert)
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun aRestartReadingAnotherChainStartsTheHourOverButNotTheAlertsOwn() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        keepUp().reading("a")
        assertEquals(AiAlert("a", 0), alert)
        keepUp().reading("b")
        assertNull(alert)
    }

    @Test
    fun aDueAlertNotShownSpendsNoHour() {
        assertEquals(0, take("a", false, 10))
        assertEquals("dropped, so not quieted", 0, take("a", false, 10))
    }

    @Test
    fun aSampleOfAnotherChainStartsTheWindowOver() {
        take("a", false, 9)
        assertNull(keepUp.sample("b", false))
        assertNull("the window started over", take("a", false, 9))
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun aResetStartsTheWindowAndTheHourOver() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        take("a", false, 9)
        keepUp.reset()
        assertNull(alert)
        assertNull(take("a", false, 9))
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun aClearStartsTheWindowOverButKeepsTheHour() {
        assertEquals(0, take("a", false, 10))
        keepUp.shown("a")
        take("a", false, 9)
        keepUp.clear()
        assertEquals(AiAlert("a", 0), alert)
        now += AiKeepUp.QUIET_MS
        assertNull("the window started over", take("a", false, 9))
        assertEquals(0, keepUp.sample("a", false))
    }

    @Test
    fun aClockSetBackIsNotWithinTheHour() {
        now = 5_000
        alert = AiAlert("a", 10_000)
        assertEquals(0, take("a", false, 10))
    }

    @Test
    fun anItemFinishesWhenEachPageNeedingARunShowedProcessedForOverThreeSeconds() {
        val sample = AiSample("a", 1_000, follows = true)
        assertEquals(false, sample.end(10_000, listOf(7_000)))
        assertEquals(true, sample.end(10_001, listOf(7_000)))
        assertEquals("both pages", false, sample.end(10_001, listOf(7_000, 7_500)))
        assertEquals(false, sample.end(10_001, listOf(7_000, null)))
    }

    @Test
    fun anItemWhosePagesAllShowedProcessedWhenItCameUpFinishesAtOnce() {
        val sample = AiSample("a", 1_000, follows = true)
        assertEquals(true, sample.end(2_500, listOf(500, 1_000)))
        // One showed later: it must show for over 3 s, and the other too.
        assertEquals(false, sample.end(2_500, listOf(500, 1_200)))
        assertEquals(false, sample.end(4_000, listOf(500, 900, 1_000, 1_001)))
        assertEquals(true, sample.end(4_002, listOf(500, 1_001)))
    }

    @Test
    fun quickFlipsAreNoSamples() {
        val sample = AiSample("a", 1_000, follows = true)
        assertNull(sample.end(1_000 + AiHold.FLIP_MS - 1, listOf(0)))
        assertEquals(true, sample.end(1_000 + AiHold.FLIP_MS, listOf(0)))
    }

    @Test
    fun anItemNotFollowingTheOneBeforeIsNoSample() {
        assertNull(AiSample("a", 0, follows = false).end(10_000, listOf(null)))
        assertEquals(false, AiSample("a", 0, follows = true).end(10_000, listOf(null)))
    }

    @Test
    fun anItemWithAiHeldBackIsNoSample() {
        val sample = AiSample("a", 0, follows = true)
        sample.excluded = true
        assertNull(sample.end(10_000, listOf(null)))
    }

    @Test
    fun anItemNeedingNoRunIsNoSample() {
        assertNull(AiSample("a", 0, follows = true).end(10_000, emptyList()))
    }

    @Test
    fun aTurnToTheNextItemFollowsOneButAJumpOrTurnBackDoesNot() {
        var at = 0L
        val pace = TurnPace { at }
        pace.turned(3)
        assertFalse("opened", pace.follows)
        pace.turned(4)
        assertTrue(pace.follows)
        pace.turned(4)
        assertTrue("the same item", pace.follows)
        pace.turned(3)
        assertFalse("back", pace.follows)
        pace.turned(4)
        assertTrue(pace.follows)
        pace.turned(9)
        assertFalse("a jump", pace.follows)
    }
}
