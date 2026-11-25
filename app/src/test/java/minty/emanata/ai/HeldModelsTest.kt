package minty.emanata.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/** Models a reader let go, held open a while for the next reader, longer while one waits for its book. */
class HeldModelsTest {
    private var now = 1_000L

    /** Tasks [HeldModels] asked to run later, with when they are due. */
    private val due = ArrayList<Pair<Long, Runnable>>()

    private val held = HeldModels(Executor { it.run() }, { ms, task -> due += (now + ms) to task }, { now })

    /** Moves the clock on by [ms], running the tasks due by then in order. */
    private fun pass(ms: Long) {
        now += ms
        while (true) {
            val next = due.filter { it.first <= now }.minByOrNull { it.first } ?: return
            due.remove(next)
            next.second.run()
        }
    }

    private val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val other = ModelCatalog.forStep(AiStep.DESCREEN).first()

    /** The runtime that opened the models held, as [ReaderAi] names it. */
    private val runtime = Any()

    private fun session() = FakeModel().let { Session(it, Geometry(2, 0, 3), 48) to it }

    @Test
    fun aModelLetGoClosesOnceItsTimeIsUp() {
        val (s, model) = session()
        held.hold(upscale, runtime, s)
        pass(HeldModels.HOLD_MS - 1)
        assertFalse(model.closed)
        pass(1)
        assertTrue(model.closed)
        assertNull("gone once closed", held.take(upscale, runtime))
    }

    @Test
    fun aModelTakenWithinItsTimeStaysOpen() {
        val (s, model) = session()
        held.hold(upscale, runtime, s)
        pass(HeldModels.HOLD_MS - 1)
        assertSame(s, held.take(upscale, runtime))
        assertNull("taken once", held.take(upscale, runtime))
        pass(HeldModels.HOLD_MS)
        assertFalse(model.closed)
    }

    @Test
    fun onlyTheSameFilesOpenedByTheSameRuntimeAreTaken() {
        val (s, _) = session()
        held.hold(upscale, runtime, s)
        val replaced = upscale.copy(bin = upscale.bin.copy(sha256 = "0".repeat(64)))
        assertNull("other files", held.take(replaced, runtime))
        assertNull("another runtime", held.take(upscale, Any()))
        assertNull("another model", held.take(other, runtime))
        assertSame(s, held.take(upscale, runtime))
    }

    @Test
    fun aSecondCopyOfAModelClosesTheFirst() {
        val (first, firstModel) = session()
        val (second, secondModel) = session()
        held.hold(upscale, runtime, first)
        held.hold(upscale, runtime, second)
        assertTrue(firstModel.closed)
        assertFalse(secondModel.closed)
        assertSame(second, held.take(upscale, runtime))
    }

    @Test
    fun aReaderWaitingForItsBookKeepsModelsPastTheirTimeThenClosesThoseItDoesNotRun() {
        val (s, model) = session()
        val (o, otherModel) = session()
        held.hold(upscale, runtime, s)
        held.hold(other, runtime, o)
        held.waitFor()
        pass(10 * HeldModels.HOLD_MS)
        assertFalse("its book still loading", model.closed)
        assertFalse(otherModel.closed)
        held.keepOnly(setOf(upscale.id))
        held.done()
        assertTrue("its book does not run it", otherModel.closed)
        assertFalse(model.closed)
        pass(HeldModels.HOLD_MS - 1)
        assertFalse("held another while for its first page", model.closed)
        pass(1)
        assertTrue(model.closed)
    }

    @Test
    fun aReaderShownClosesTheModelsHeldItsBooksDoNotRunAtOnce() {
        val (s, model) = session()
        val (o, otherModel) = session()
        held.hold(upscale, runtime, s)
        held.hold(other, runtime, o)
        held.keepOnly(setOf(upscale.id))
        assertTrue(otherModel.closed)
        assertFalse(model.closed)
        assertSame(s, held.take(upscale, runtime))
    }

    @Test
    fun aWaitingReaderLeavingBeforeItsBookLoadsLetsModelsPastTheirTimeClose() {
        val (s, model) = session()
        val (o, otherModel) = session()
        held.hold(upscale, runtime, s)
        held.waitFor()
        pass(HeldModels.HOLD_MS)
        held.hold(other, runtime, o)
        assertFalse(model.closed)
        held.done()
        assertTrue(model.closed)
        assertFalse("its time not up", otherModel.closed)
        pass(HeldModels.HOLD_MS)
        assertTrue(otherModel.closed)
    }

    @Test
    fun closingAllClosesAtOnce() {
        val (s, model) = session()
        held.hold(upscale, runtime, s)
        held.closeAll()
        assertTrue(model.closed)
        assertNull(held.take(upscale, runtime))
    }
}
