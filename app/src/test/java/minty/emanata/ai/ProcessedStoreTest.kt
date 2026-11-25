package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.data.BookId
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.LeasedDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Target
import minty.emanata.util.CacheFiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executor
import kotlin.random.Random

/** Processed pages on disk: read back exactly, keyed by everything that shapes them, trimmed and forgotten like previews. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProcessedStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val now = Executor { it.run() }

    private fun page(w: Int, h: Int, seed: Int = 1): Bitmap {
        val r = Random(seed)
        val px = IntArray(w * h) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(px, 0, w, 0, 0, w, h)
            setHasAlpha(false)
        }
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private val a = BookId(0xa)
    private val b = BookId(0xb)
    private val target = Target(40, 60)
    private val chain = AiChain.signature(listOf(ModelCatalog.forStep(AiStep.UPSCALE).first()))

    private fun key(book: BookId = a, index: Int = 0, signature: String = chain, run: String = "r0") =
        ProcessedStore.keyOf("id:${book.hex}", index, "p$index.jpg", target, 40, 60, signature, run)

    @Test
    fun aPageIsReadBackExactly() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        val p = page(40, 60)
        assertFalse(store.has(key()))
        store.put(key(), p)
        assertTrue(store.has(key()))
        val got = store.get(key(), 40, 60)!!
        assertArrayEquals(pixels(p), pixels(got))
        assertFalse(got.hasAlpha())
        assertFalse("the page shown is never recycled", p.isRecycled)
    }

    @Test
    fun everythingShapingAPageKeysIt() {
        val base = key()
        assertNotEquals(base, key(index = 1))
        assertNotEquals(base, key(book = b))
        assertNotEquals(base, key(signature = AiChain.signature(listOf(ModelCatalog.forStep(AiStep.UPSCALE).last()))))
        assertNotEquals(base, key(run = "u50"))
        assertNotEquals(base, ProcessedStore.keyOf("id:${a.hex}", 0, "p0.jpg", target.copy(autoCrop = true), 40, 60, chain, "r0"))
        assertNotEquals(base, ProcessedStore.keyOf("id:${a.hex}", 0, "p0.jpg", target, 41, 60, chain, "r0"))
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(base, page(40, 60))
        assertNull(store.get(key(signature = "e0;"), 40, 60))
    }

    @Test
    fun aPageOfAnotherSizeIsNotTakenAndGoes() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        assertNull(store.get(key(), 40, 61))
        assertFalse(store.has(key()))
    }

    @Test
    fun aBooksPagesAreForgottenTogether() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(a, 0), page(40, 60))
        store.put(key(a, 1), page(40, 60))
        store.put(key(b, 0), page(40, 60))
        ProcessedStore.forget(tmp.root, a)
        assertFalse(store.has(key(a, 0)))
        assertFalse(store.has(key(a, 1)))
        assertTrue(store.has(key(b, 0)))
        ProcessedStore.clear(tmp.root)
        assertFalse(store.has(key(b, 0)))
    }

    @Test
    fun theStoreKeepsUnderItsSizeDroppingTheLeastRecentlyRead() {
        val dir = File(tmp.root, "pages")
        val store = ProcessedStore(dir, PngPageCodec, now, maxBytes = Long.MAX_VALUE)
        val keys = (0 until 3).map { key(index = it) }
        for ((i, k) in keys.withIndex()) {
            store.put(k, page(40, 60, seed = i))
            File(dir, CacheFiles.nameOf(k, k, ends = '|') + PngPageCodec.ext).setLastModified(1_000_000L + i * 1000)
        }
        // Reading the oldest makes it the most recent.
        assertTrue(store.get(keys[0], 40, 60) != null)
        val one = dir.listFiles()!!.maxOf { it.length() }
        ProcessedStore.trim(dir, maxBytes = 2 * ((one + CacheFiles.BLOCK - 1) / CacheFiles.BLOCK * CacheFiles.BLOCK))
        assertEquals(2, dir.listFiles()!!.size)
        assertTrue("the page read last stays", store.has(keys[0]))
        assertFalse("the least recently read goes", store.has(keys[1]))
    }

    @Test
    fun aPartialWriteIsNeverReadAndAStaleOneIsTrimmed() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        assertTrue(tmp.root.listFiles()!!.none { it.name.endsWith(".part") })
        val stale = File(tmp.root, "x.png.part").apply { writeBytes(ByteArray(10)) }
        stale.setLastModified(0)
        ProcessedStore.trim(tmp.root)
        assertFalse(stale.exists())
        assertTrue(store.has(key()))
    }

    @Test
    fun aFileThatDoesNotReadIsDropped() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        tmp.root.listFiles()!!.single().writeBytes(ByteArray(20))
        assertNull(store.get(key(), 40, 60))
        assertFalse(store.has(key()))
    }

    @Test
    fun theStoreTakesATenthOfTheFreeSpaceAtMost() {
        val gb = 1024L * 1024 * 1024
        assertEquals(ProcessedStore.MAX_BYTES, ProcessedStore.limit(held = 0, free = 100 * gb))
        assertEquals((0.1 * 3 * gb).toLong(), ProcessedStore.limit(held = gb, free = 2 * gb))
        val dir = tmp.newFolder("small")
        val store = ProcessedStore(dir, PngPageCodec, now)
        store.put(key(), page(40, 60))
        store.put(key(index = 1), page(40, 60, seed = 2))
        ProcessedStore.trim(dir, free = 100L * 1024 * 1024)
        assertEquals("room enough", 2, dir.list()!!.size)
        // With no space free, a tenth of the two pages holds neither.
        ProcessedStore.trim(dir, free = 0)
        assertEquals(0, dir.list()!!.size)
    }

    private val whole = Region(0.0, 0.0, 1.0, 1.0)

    /** Writes run when [run] is called, as the writer thread gets to them. */
    private class Queued : Executor {
        val tasks = ArrayList<Runnable>()
        override fun execute(command: Runnable) {
            tasks += command
        }

        fun run() {
            while (tasks.isNotEmpty()) tasks.removeAt(0).run()
        }
    }

    private fun detailFiles(dir: File) = dir.listFiles()!!.filter { it.name.contains(ProcessedStore.DETAIL_MARK + ".") }

    @Test
    fun aZoomDetailIsReadBackExactlyAtItsFirstRender() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        val p = page(80, 120)
        assertFalse(store.hasDetail(key()))
        assertNull(store.detail(key(), Long.MAX_VALUE))
        store.put(key(), page(40, 60))
        store.putDetail(key(), LeasedDetail(p))
        assertTrue(store.hasDetail(key()))
        assertFalse("a page's detail is not its page", store.hasDetail(key(index = 1)))
        val back = store.detail(key(), Long.MAX_VALUE)!!
        assertEquals(80L * 120 * 4, back.byteCount)
        assertArrayEquals(pixels(p), pixels(back.render(whole, 80, 120, false)))
        back.release()
    }

    @Test
    fun renderingAReadBackZoomDetailMakesItTheMostRecentlyRead() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        store.putDetail(key(), LeasedDetail(page(80, 120)))
        val file = detailFiles(tmp.root).single()
        file.setLastModified(1_000_000L)
        val back = store.detail(key(), Long.MAX_VALUE)!!
        assertEquals("reading its size alone does not count", 1_000_000L, file.lastModified())
        back.render(whole, 80, 120, false)
        assertTrue(file.lastModified() > 1_000_000L)
        back.release()
    }

    @Test
    fun aZoomDetailReadsLazilyAndOneThatDoesNotReadIsDropped() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        store.putDetail(key(), LeasedDetail(page(80, 120)))
        val file = detailFiles(tmp.root).single()
        val back = store.detail(key(), Long.MAX_VALUE)!!
        // Spoiled after its size was read: only the render reads the rest.
        file.writeBytes(file.readBytes().copyOf(40))
        val failed = runCatching { back.render(whole, 80, 120, false) }.exceptionOrNull()
        assertTrue(failed is java.io.IOException)
        assertFalse(store.hasDetail(key()))
        assertTrue("its page stays", store.has(key()))
        back.release()
    }

    @Test
    fun aZoomDetailLargerThanItsShareIsReducedEvenly() {
        val store = ProcessedStore(tmp.root, PngPageCodec, now)
        store.put(key(), page(40, 60))
        store.putDetail(key(), LeasedDetail(page(80, 120)))
        val back = store.detail(key(), 40L * 60 * 4)!!
        assertEquals("counted at its reduced size before it is read", 40L * 60 * 4, back.byteCount)
        // Held reduced: drawn at the output's own size it is the reduction enlarged, not the output.
        val full = page(80, 120)
        val expected = BitmapDetail(AiPages.reduced(full.copy(Bitmap.Config.ARGB_8888, false), 40L * 60 * 4)).render(whole, 80, 120, false)
        val r = back.render(whole, 80, 120, false)
        assertArrayEquals(pixels(expected), pixels(r))
        assertFalse(pixels(full).contentEquals(pixels(r)))
        back.release()
    }

    @Test
    fun aJxlWriteNeedsRoomOnTheJavaHeapForItsRgbCopy() {
        assertTrue(JxlPageCodec.roomFor(1))
        assertFalse(JxlPageCodec.roomFor(Runtime.getRuntime().maxMemory()))
    }

    @Test
    fun aDetailWriteHoldsItsBitmapUntilWrittenAndWritesWaitingAreCapped() {
        val writer = Queued()
        val store = ProcessedStore(tmp.root, PngPageCodec, writer)
        val details = (0..ProcessedStore.MAX_DETAIL_WRITES).map { LeasedDetail(page(80, 120, seed = it)) }
        for ((i, d) in details.withIndex()) {
            store.put(key(index = i), page(40, 60))
            store.putDetail(key(index = i), d)
            // Let go of by the reader at once, as a page far from the one read is.
            d.release()
        }
        assertTrue(details.take(ProcessedStore.MAX_DETAIL_WRITES).none { it.bitmap.isRecycled })
        assertTrue("one past the cap is skipped and freed", details.last().bitmap.isRecycled)
        assertFalse(store.hasDetail(key(index = ProcessedStore.MAX_DETAIL_WRITES)))
        writer.run()
        assertTrue(details.all { it.bitmap.isRecycled })
        assertEquals(ProcessedStore.MAX_DETAIL_WRITES, detailFiles(tmp.root).size)
        assertTrue((0 until ProcessedStore.MAX_DETAIL_WRITES).all { store.hasDetail(key(index = it)) })
    }

    @Test
    fun zoomDetailsTakeHalfTheStoreAtMostLeastRecentlyReadFirstAndGoWithTheirPage() {
        val dir = File(tmp.root, "pages")
        val store = ProcessedStore(dir, PngPageCodec, now, maxBytes = Long.MAX_VALUE)
        for (i in 0 until 3) {
            store.put(key(index = i), page(40, 60, seed = i))
            store.putDetail(key(index = i), LeasedDetail(page(80, 120, seed = i)))
        }
        // Detail 2 read last, detail 0 first, pages older than all.
        dir.listFiles()!!.forEach { it.setLastModified(1_000_000L) }
        val detail = { i: Int -> detailFiles(dir).single { it.name.startsWith(CacheFiles.nameOf(key(index = i), key(index = i), ends = '|')) } }
        for (i in 0 until 3) detail(i).setLastModified(2_000_000L + i * 1000)
        val held = dir.listFiles()!!.sumOf { CacheFiles.onDisk(it) }
        val oneDetail = CacheFiles.onDisk(detail(0))
        // Room for all, but details may take half: two of three do not fit in it.
        ProcessedStore.trim(dir, maxBytes = held, free = Long.MAX_VALUE / 4)
        val half = (held * ProcessedStore.DETAIL_SHARE).toLong()
        assertTrue(2 * oneDetail > half)
        assertTrue(detailFiles(dir).sumOf { CacheFiles.onDisk(it) } <= half)
        assertTrue("the detail read last stays", store.hasDetail(key(index = 2)))
        assertFalse("the least recently read goes", store.hasDetail(key(index = 0)))
        assertTrue("pages stay", (0 until 3).all { store.has(key(index = it)) })
        // A page gone takes its detail with it.
        File(dir, CacheFiles.nameOf(key(index = 2), key(index = 2), ends = '|') + PngPageCodec.ext).delete()
        ProcessedStore.trim(dir, maxBytes = held, free = Long.MAX_VALUE / 4)
        assertFalse(store.hasDetail(key(index = 2)))
        ProcessedStore.forget(dir, a)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test
    fun everyZoomDetailWrittenTrimsTheStore() {
        val probe = tmp.newFolder("probe")
        ProcessedStore(probe, PngPageCodec, now).apply {
            put(key(), page(40, 60))
            putDetail(key(), LeasedDetail(page(80, 120)))
        }
        val oneDetail = CacheFiles.onDisk(detailFiles(probe).single())
        // Details may take half: one and a half of them. Pages never trim the store.
        val maxBytes = 3 * oneDetail
        val half = (maxBytes * ProcessedStore.DETAIL_SHARE).toLong()
        val dir = tmp.newFolder("pages")
        val store = ProcessedStore(dir, PngPageCodec, now, maxBytes = maxBytes, trimEvery = Int.MAX_VALUE)
        for (i in 0 until 3) {
            // Files written before are older than the one written next.
            dir.listFiles()!!.forEach { it.setLastModified(1_000_000L + i * 1000) }
            store.put(key(index = i), page(40, 60, seed = i))
            store.putDetail(key(index = i), LeasedDetail(page(80, 120, seed = i)))
            assertTrue("details within their share after write $i", detailFiles(dir).sumOf { CacheFiles.onDisk(it) } <= half)
        }
        assertTrue("the detail written last stays", store.hasDetail(key(index = 2)))
        assertTrue("pages stay", (0 until 3).all { store.has(key(index = it)) })
    }

    @Test
    fun bothCodecsTellAPagesSizeFromItsFirstBytes() {
        assertArrayEquals(intArrayOf(70, 130), PngPageCodec.size(PngPageCodec.encode(page(70, 130))!!.copyOf(64)))
        // A JPEG XL codestream of 37 x 23.
        val jxl = "ff0ab00048e0271300130801".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(intArrayOf(37, 23), JxlPageCodec.size(jxl))
        assertNull(JxlPageCodec.size(ByteArray(12)))
    }

    @Test
    fun rgbIsReadFromThePageRowsAsTheyAre() {
        val p = page(70, 130)
        val rgb = JxlPageCodec.rgbOf(p)
        val px = pixels(p)
        assertEquals(70 * 130 * 3, rgb.size)
        for (i in px.indices step 37) {
            assertEquals((px[i] shr 16) and 0xFF, rgb[3 * i].toInt() and 0xFF)
            assertEquals((px[i] shr 8) and 0xFF, rgb[3 * i + 1].toInt() and 0xFF)
            assertEquals(px[i] and 0xFF, rgb[3 * i + 2].toInt() and 0xFF)
        }
    }
}
