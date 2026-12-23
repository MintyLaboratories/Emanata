package minty.emanata.compact

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.ai.AiQueue
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.files.FileWork
import minty.emanata.net.ChangeRefused
import minty.emanata.reader.Decoders
import minty.emanata.reader.SpreadSeams
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CancellationException

/** A page made for an upscaled book: found finished, made, kept as it is, waited for, or the end of its book's work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpscaleWorkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ai = FakeUpscaler()
    private val jxl = FakeJxl()
    private lateinit var pages: UpscaledPages
    private val model = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val chain = UpscaleChain(listOf(model))
    private var alive = true
    private val told = ArrayList<FileWork.Pause?>()
    private val downloading = HashSet<String>()
    private var now = 0L

    /** Runs as the work sleeps, on its clock. */
    private var asleep: () -> Unit = {}

    @Before
    fun setUp() {
        pages = UpscaledPages(tmp.newFolder())
    }

    private fun work(chain: UpscaleChain = this.chain, quality: Int = LossyJxl.QUALITY) = UpscaleWork(
        ai, jxl, pages, chain, quality, alive = { alive }, paused = { told += it }, downloading = { it in downloading }, clock = { now },
        sleep = {
            now += it
            asleep()
        }
    )

    private fun stops(work: UpscaleWork = work()): UpscaleStopped.Why =
        ((assertThrows(Compactor.Stop::class.java) { work.make(FakeUpscaler.png(1)) }.why) as UpscaleStopped).why

    private fun keeps(page: ByteArray) {
        val asked = ai.asked
        assertThrows(PageWork.Unconverted::class.java) { work().make(page) }
        assertEquals("kept from its header alone", asked, ai.asked)
    }

    @Test
    fun aPageBecomesALossyJpegXlOfItsWholeOutputAndIsNotMadeTwice() {
        val page = FakeUpscaler.png(1)
        val work = work(quality = 85)
        val made = work.make(page)
        assertEquals("jxl", made.ext)
        assertFalse("counted as enlarged, not as re-encoded", made.reencoded)
        assertEquals(listOf(24, 36), jxl.info(made.bytes)!!.let { listOf(it.width, it.height) })
        assertEquals(listOf(85), jxl.qualities)
        assertTrue(made.file!!.readBytes().contentEquals(made.bytes))
        // Again, as after a stop: found, by another run.
        val again = work(quality = 85)
        assertTrue(again.make(page).bytes.contentEquals(made.bytes))
        assertEquals(1, ai.made)
        assertEquals(work.keys, again.keys)
        // Another quality, or another page: made.
        work(quality = 80).make(page)
        work(quality = 85).make(FakeUpscaler.png(2))
        assertEquals(3, ai.made)
        assertEquals("no wait told", emptyList<FileWork.Pause?>(), told)
    }

    @Test
    fun aPagesSidesComeFromItsDecodeForTheModelsElseFromItsFile() {
        val told = SpreadSeams.sides(IntArray(16 * 200) { 0xFF000000.toInt() or it * 977 }, 16, 200)!!
        ai.sides = told
        val page = FakeUpscaler.png(1, 40, 300)
        val work = work()
        work.make(page)
        assertArrayEquals(told.left.outer, work.sides(page)()!!.left.outer, 0f)
        // Not enlarged, or its sides not told: read from the file.
        ai.sides = null
        ai.answer = { Upscaled.Kept(Fallback.TOO_LARGE) }
        val kept = FakeUpscaler.png(2, 40, 300)
        assertThrows(PageWork.Unconverted::class.java) { work.make(kept) }
        assertArrayEquals(Decoders.sides(kept)!!.right.outer, work.sides(kept)()!!.right.outer, 0f)
        assertEquals("both go with the book", 2, work.keys.size)
        assertNull("no image", work.sides(ByteArray(40) { 3 })())
    }

    @Test
    fun eachPageMadeTellsItsTimeWithoutTheWaits() {
        val times = ArrayList<Triple<Int, Int, Double>>()
        ai.takes = 4_000
        var hot = 3
        ai.waits = { if (hot-- > 0) FileWork.Pause.HEAT else null }
        val page = FakeUpscaler.png(1)
        fun work() = UpscaleWork(ai, jxl, pages, chain, made = { from, to, seconds -> times += Triple(from.size, to.size, seconds) }, clock = { now }, sleep = { now += it })
        val made = work().make(page)
        assertTrue("it waited", now >= AiQueue.BACKOFF_MS)
        assertEquals(listOf(Triple(page.size, made.bytes.size, 4.0)), times)
        // Found finished: nothing to learn from.
        work().make(page)
        assertEquals(1, times.size)
    }

    @Test
    fun animatedPagesAreKeptWithoutAskingTheModels() {
        val frame = byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 1, 0)
        val gif = "GIF89a".toByteArray() + byteArrayOf(1, 0, 1, 0, 0, 0, 0)
        val control = byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 0, 0, 0, 0)
        assertEquals(1, UpscaleWork.gifFrames(gif + control + frame + 0x3B))
        assertEquals(2, UpscaleWork.gifFrames(gif + control + frame + control + frame + 0x3B))
        assertEquals("cut short", 1, UpscaleWork.gifFrames(gif + frame.copyOf(6)))
        keeps(gif + frame + frame + 0x3B)
        // A PNG with an acTL chunk before its data.
        val png = FakeUpscaler.png(1)
        val head = 33
        keeps(png.copyOf(head) + byteArrayOf(0, 0, 0, 8) + "acTL".toByteArray() + ByteArray(12) + png.copyOfRange(head, png.size))
    }

    @Test
    fun aPageTheModelsLeaveOutIsKept() {
        for (why in listOf(Fallback.TOO_LARGE, Fallback.TRANSLUCENT, Fallback.UNREADABLE)) {
            ai.answer = { Upscaled.Kept(why) }
            assertThrows(PageWork.Unconverted::class.java) { work().make(FakeUpscaler.png(1)) }
        }
        assertTrue(pages.keys().isEmpty())
    }

    @Test
    fun aModelThatFailsIsOpenedAnewOnceThenEndsTheBooksWork() {
        ai.answer = { if (it == 0) Upscaled.Failed(Fallback.FAILED) else null }
        work().make(FakeUpscaler.png(1))
        assertEquals("opened anew", 1, ai.letGos)
        ai.answer = { Upscaled.Failed(Fallback.UNOPENED) }
        assertEquals(UpscaleStopped.Why.MODEL_FAILED, stops(work(quality = 50)))
    }

    /** [jxl], but [encode] in place of its lossy encoder for pages as large as [FakeUpscaler.png]'s. */
    private fun encoder(encode: () -> ByteArray?) = object : JxlCodec by jxl {
        override fun encodeLossy(page: Bitmap, gray: Boolean, quality: Int, effort: Int, tier: Int): ByteArray? =
            if (page.width == 24) encode() else jxl.encodeLossy(page, gray, quality, effort, tier)
    }

    @Test
    fun aPageThatAloneFailsIsKeptAndTheOthersAreMade() {
        val bad = FakeUpscaler.png(1)
        val told = ArrayList<Int>()
        fun gone(codec: JxlCodec = jxl, becomes: () -> Upscaled? = { null }) {
            ai.becomes = { if (it.contentEquals(bad)) becomes() else null }
            val work = UpscaleWork(ai, codec, pages, chain, made = { page, _, _ -> told += page.size }, clock = { now }, sleep = { now += it })
            assertTrue(assertThrows(PageWork.Unconverted::class.java) { work.make(bad) }.broken)
            assertTrue("nothing kept", pages.keys().isEmpty())
            val other = FakeUpscaler.png(2, 20, 30)
            assertEquals("jxl", work.make(other).ext)
            assertEquals("the page asked for, not the one tried for the models", listOf(other.size), told)
            told.clear()
            pages.forget(work.keys)
        }
        gone { Upscaled.Failed(Fallback.FAILED) }
        gone { Upscaled.Failed(Fallback.UNOPENED) }
        gone { Upscaled.Failed(Fallback.TOO_LARGE) }
        gone { throw OutOfMemoryError() }
        gone { throw IllegalArgumentException("odd page") }
        gone(encoder { null })
        gone(encoder { throw OutOfMemoryError() })
        gone(encoder { throw IllegalStateException("odd output") })
        // Left out by rule: no other try would make it.
        ai.becomes = { Upscaled.Kept(Fallback.TRANSLUCENT) }
        assertFalse(assertThrows(PageWork.Unconverted::class.java) { work().make(bad) }.broken)
    }

    @Test
    fun aPageOutOfMemoryIsTriedAgainOnceSomeMayBeFree() {
        for (failing in listOf<() -> Upscaled>({ Upscaled.Failed(Fallback.TOO_LARGE) }, { throw OutOfMemoryError() })) {
            told.clear()
            val from = now
            val first = ai.asked
            ai.answer = { if (it == first) failing() else null }
            work().make(FakeUpscaler.png(first + 1))
            assertEquals(listOf(FileWork.Pause.MEMORY, null), told)
            assertEquals(AiQueue.BACKOFF_MS, now - from)
        }
    }

    @Test
    fun aPageThatCannotBeKeptAndWhatFailsOnAnyPageEndTheBooksWork() {
        fun stop(work: UpscaleWork) = assertThrows(Compactor.Stop::class.java) { work.make(FakeUpscaler.png(1)) }.why
        pages = UpscaledPages(tmp.newFolder()) { 0 }
        assertEquals(ChangeRefused.Why.DEVICE_FULL, (stop(work()) as ChangeRefused).why)
        // No folder to write to.
        pages = UpscaledPages(tmp.newFile())
        assertTrue(stop(work()) is IOException)
        // Whatever the page: said as the models' failure, the reason kept for the log.
        val odd = IllegalStateException("odd")
        ai.answer = { throw odd }
        val why = stop(UpscaleWork(ai, jxl, UpscaledPages(tmp.newFolder()), chain, book = "Book.cbz")) as UpscaleStopped
        assertEquals(UpscaleStopped.Why.MODEL_FAILED, why.why)
        assertEquals("Book.cbz", why.book)
        assertSame(odd, why.cause)
        // Canceled: no reason to tell.
        ai.answer = { alive = false; throw CancellationException() }
        assertThrows(CancellationException::class.java) { work().make(FakeUpscaler.png(1)) }
    }

    @Test
    fun aPageWhoseSidesCannotBeKeptIsMadeAllTheSame() {
        ai.sides = SpreadSeams.sides(IntArray(16 * 200) { 0xFF000000.toInt() or it * 977 }, 16, 200)!!
        var puts = 0
        pages = UpscaledPages(tmp.newFolder()) { if (puts++ == 0) 0 else Long.MAX_VALUE / 2 }
        val work = work()
        assertTrue(work.make(FakeUpscaler.png(1)).file!!.exists())
        assertEquals("its sides, then the page", 2, puts)
        assertEquals(1, ai.made)
    }

    @Test
    fun anEncoderOutOfMemoryIsTriedOnceMoreWithoutTheModels() {
        var tries = 0
        val short = object : JxlCodec by jxl {
            override fun encodeLossy(page: Bitmap, gray: Boolean, quality: Int, effort: Int, tier: Int): ByteArray? =
                if (tries++ in failing) throw OutOfMemoryError() else jxl.encodeLossy(page, gray, quality, effort, tier)

            var failing = 0..0
        }
        val work = UpscaleWork(ai, short, pages, chain, clock = { now }, sleep = { now += it })
        work.make(FakeUpscaler.png(1))
        assertEquals(1, ai.letGos)
        assertEquals("once some may be free", AiQueue.BACKOFF_MS, now)
        tries = 0
        short.failing = 0..9
        assertEquals(UpscaleStopped.Why.NOT_ENCODED, (assertThrows(Compactor.Stop::class.java) { work.make(FakeUpscaler.png(2)) }.why as UpscaleStopped).why)
    }

    @Test
    fun aPageTheEncoderMakesNothingOfTwiceEndsTheBooksWork() {
        jxl.failsLossy = true
        assertEquals(UpscaleStopped.Why.NOT_ENCODED, stops())
        assertEquals("the page twice, then one known to be good", 4, ai.made)
        assertTrue(pages.keys().isEmpty())
    }

    @Test
    fun heatIsWaitedOutAndThePageStoppedByItIsMadeAgain() {
        var hot = false
        ai.waits = { FileWork.Pause.HEAT.takeIf { hot } }
        // Stopped midway by heat that lasts 40 s.
        ai.answer = { if (it == 0) Upscaled.Paused.also { hot = true } else null }
        asleep = { if (now >= 40_000) hot = false }
        work().make(FakeUpscaler.png(1))
        assertEquals(2, ai.asked)
        assertTrue("$now", now in 40_000..41_000)
        assertEquals(listOf(FileWork.Pause.HEAT, null), told)
        assertTrue("its models closed meanwhile", ai.letGos >= 1)
    }

    @Test
    fun heatThatKeepsStoppingAPageIsWaitedOutLongerEachTime() {
        // Cool again whenever asked, hot as soon as a page runs.
        ai.answer = { if (it < 6) Upscaled.Paused else null }
        val starts = ArrayList<Long>()
        val answer = ai.answer
        ai.answer = { starts += now; answer(it) }
        val work = work()
        work.make(FakeUpscaler.png(1))
        val waits = starts.zipWithNext { a, b -> b - a }
        val base = AiQueue.BACKOFF_MS
        assertEquals(listOf(base, 2 * base, 4 * base, 8 * base, 8 * base, 8 * base), waits)
        assertEquals(AiQueue.MAX_BACKOFF_MS, waits.max())
        // A page finished: from the start again.
        starts.clear()
        val from = ai.asked
        ai.answer = { starts += now; if (it == from) Upscaled.Paused else null }
        work.make(FakeUpscaler.png(2))
        assertEquals(base, starts[1] - starts[0])
    }

    @Test
    fun batterySaverAndTheReaderAreWaitedForAsLongAsTheyLast() {
        for (why in listOf(FileWork.Pause.SAVER, FileWork.Pause.READER)) {
            told.clear()
            val from = now
            ai.waits = { why.takeIf { now < from + 5_000 } }
            work().make(FakeUpscaler.png(why.ordinal + 10))
            assertEquals(listOf(why, null), told)
            assertEquals(5_000, now - from)
        }
        // One after the other: each told.
        told.clear()
        val from = now
        ai.waits = { if (now < from + 1_000) FileWork.Pause.READER else if (now < from + 2_000) FileWork.Pause.SAVER else null }
        work().make(FakeUpscaler.png(30))
        assertEquals(listOf(FileWork.Pause.READER, null, FileWork.Pause.SAVER, null), told)
    }

    @Test
    fun aCancelDuringAWaitEndsItAtOnce() {
        ai.waits = { FileWork.Pause.SAVER }
        asleep = { alive = false }
        assertThrows(CancellationException::class.java) { work().make(FakeUpscaler.png(1)) }
        assertEquals(UpscaleWork.POLL_MS, now)
        assertEquals(0, ai.asked)
        assertNull("no wait left told", told.last())
    }

    @Test
    fun aModelOnItsWayIsWaitedForAndOneThatIsNotEndsTheWork() {
        ai.answer = { if (downloading.isEmpty() && it > 0) null else Upscaled.Missing(listOf(model)) }
        downloading += model.id
        asleep = { if (now >= 3_000) downloading.clear() }
        work().make(FakeUpscaler.png(1))
        assertEquals(listOf(FileWork.Pause.MODEL, null), told)
        ai.answer = { Upscaled.Missing(listOf(model)) }
        assertEquals(UpscaleStopped.Why.MODEL_MISSING, stops(work(quality = 50)))
    }

    @Test
    fun aModelShortOfMemoryIsTriedAgainAfterAWhile() {
        ai.answer = { if (it == 0) Upscaled.NoMemory else null }
        work().make(FakeUpscaler.png(1))
        assertEquals(listOf(FileWork.Pause.MEMORY, null), told)
        assertEquals(AiQueue.BACKOFF_MS, now)
    }

    @Test
    fun memoryIsWaitedForAsLongAsItIsShort() {
        val asked = ArrayList<Pair<Long, Int>>()
        ai.answer = { n -> asked += now to ai.letGos; if (n < 40) Upscaled.NoMemory else null }
        assertEquals("jxl", work().make(FakeUpscaler.png(1)).ext)
        val waits = asked.zipWithNext { a, b -> b.first - a.first }
        val base = AiQueue.BACKOFF_MS
        assertEquals(listOf(base, 2 * base, 4 * base), waits.take(3))
        assertTrue(waits.drop(3).all { it == AiQueue.MAX_BACKOFF_MS })
        assertTrue("let go before each wait, to be asked afresh", asked.zipWithNext().all { (a, b) -> b.second > a.second })
    }

    @Test
    fun aPageCutShortIsKeptWithoutAskingTheModels() {
        val page = FakeUpscaler.png(1, 40, 300)
        keeps(page.copyOf(page.size * 2 / 3))
        work().make(page)
        keeps(javaClass.getResourceAsStream("/tiff/two-pages.tif")!!.use { it.readBytes() })
    }
}
