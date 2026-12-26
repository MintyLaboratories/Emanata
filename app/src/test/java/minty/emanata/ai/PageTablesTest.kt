package minty.emanata.ai

import android.app.Application
import minty.emanata.compact.PageProbe
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageHeaders
import minty.emanata.testing.CompactedPage
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.awaitUntil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The tables of JPEG pages and of the JPEGs that JPEG XL pages hold. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageTablesTest {
    @get:Rule
    internal val page = CompactedPage()

    @Test
    fun aCompactedPageHasItsJpegsTables() {
        assertTrue("told by the page's start", PageProbe.jxlHoldsJpeg(page.jxl.copyOf(600)))
        val own = JpegTables.parse(page.jpeg)!!
        val held = PageTables.of(page.jxl)!!
        assertArrayEquals(own.luma, held.luma, 0f)
        assertEquals(50, JpegQuality.of(held.luma))
        assertTrue(held.subsampled)
        assertEquals(own.components, held.components)
        assertEquals(1, page.rebuilds.get())
    }

    @Test
    fun aJpegIsReadAsItIs() {
        assertArrayEquals(JpegTables.parse(page.jpeg)!!.luma, PageTables.of(page.jpeg)!!.luma, 0f)
        assertEquals(0, page.rebuilds.get())
    }

    @Test
    fun aJpegXlWithoutAJpegHasNoneAndNothingIsRebuilt() {
        assertArrayEquals("still a page of its size", intArrayOf(CompactedPage.W, CompactedPage.H), Decoders.size(page.without))
        val jxl = FakeJxl()
        val lossless = jxl.encode(ByteArray(6), 2, 1, 3, 8, null, 7)
        for (p in listOf(page.without, lossless, ByteArray(0), page.jxl.copyOf(20))) assertNull(PageTables.of(p))
        assertEquals(0, page.rebuilds.get())
    }

    @Test
    fun aPageWhoseJpegCannotBeRebuiltHasNone() {
        for (made in listOf(null, ByteArray(0), page.jpeg.copyOf(200), page.jxl)) {
            page.rebuild = { made }
            assertNull(PageTables.of(page.jxl))
        }
        assertEquals(4, page.rebuilds.get())
        page.rebuild = page::held
        assertNotNull("the next one is", PageTables.of(page.jxl))
    }

    /** A JPEG XL container saying it holds a JPEG, of [width] x [height] by its codestream. */
    private fun holding(width: Int, height: Int): ByteArray {
        fun box(type: String, body: ByteArray) = ByteBuffer.allocate(4).putInt(8 + body.size).array() + type.toByteArray() + body
        return FakeJxl.CONTAINER + box("ftyp", "jxl ".toByteArray() + ByteArray(4) + "jxl ".toByteArray()) + box("jbrd", ByteArray(8)) +
            box("jxlc", FakeJxl().encode(ByteArray(6), width, height, 3, 8, null, 7))
    }

    @Test
    fun oneTooLargeToShowIsNotRebuilt() {
        page.rebuild = { page.jpeg }
        assertArrayEquals(intArrayOf(8000, 5001), ImageHeaders.jxlSize(holding(8000, 5001)))
        assertNull(PageTables.of(holding(8000, 5001)))
        assertEquals(0, page.rebuilds.get())
        assertNotNull(PageTables.of(holding(8000, 5000)))
    }

    @Test
    fun aCanceledPageIsNotRebuiltOrStopsRightAfter() {
        assertThrows(CancellationException::class.java) { PageTables.of(page.jxl) { true } }
        assertEquals(0, page.rebuilds.get())
        var canceled = false
        page.rebuild = { p -> page.held(p).also { canceled = true } }
        assertThrows(CancellationException::class.java) { PageTables.of(page.jxl) { canceled } }
        assertEquals(1, page.rebuilds.get())
    }

    @Test
    fun oneJpegIsRebuiltAtATimeAndAPageWaitingForItCanBeCanceled() {
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        val running = AtomicInteger()
        val most = AtomicInteger()
        page.rebuild = { p ->
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            entered.countDown()
            go.await()
            running.decrementAndGet()
            page.held(p)
        }
        val read = AtomicInteger()
        fun reads(canceled: () -> Boolean = { false }) = thread { if (PageTables.of(page.jxl, canceled) != null) read.incrementAndGet() }
        val first = reads()
        awaitUntil("the first rebuild") { entered.count == 0L || !first.isAlive }
        assertEquals("under way", 1, page.rebuilds.get())
        val asked = AtomicInteger()
        val second = reads { asked.incrementAndGet() < 0 }
        var past = false
        val left = AtomicInteger()
        val third = thread {
            try {
                PageTables.of(page.jxl) { past }
            } catch (e: CancellationException) {
                left.incrementAndGet()
            }
        }
        try {
            // Asked again and again while it waits; once at most where it goes ahead.
            awaitUntil("the second to wait") { asked.get() > 2 || !second.isAlive || running.get() > 1 }
            assertEquals("it went ahead", 1, page.rebuilds.get())
            past = true
            awaitUntil("the canceled one to leave") { !third.isAlive }
            assertEquals(1, left.get())
            assertEquals("while the first is still rebuilt", 1, running.get())
        } finally {
            go.countDown()
        }
        for (t in listOf(first, second, third)) t.join()
        assertEquals(1, most.get())
        assertEquals(2, read.get())
    }
}
