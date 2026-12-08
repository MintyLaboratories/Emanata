package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.compact.PageProbe
import minty.emanata.data.FolderReads
import minty.emanata.files.BookUris
import minty.emanata.files.ConvertEstimate
import minty.emanata.testing.Jp2Streams
import minty.emanata.reader.Fixtures.entry
import minty.emanata.ui.PageInfoText
import minty.emanata.util.Formats
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** JPEG 2000 pages: detection, sizes from headers, and decodes routed to OpenJPEG ([Jp2]), which tests stand in for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Jp2Test {

    @get:Rule
    val temp = TemporaryFolder()

    private val realOpenJpeg = Jp2.openJpeg
    private val realHeap = Jp2.heapPixels
    private val realRegions = Decoders.openJp2Regions

    /** Each call to the stand-in OpenJPEG: the bytes' size and the levels skipped. */
    private val calls = ArrayList<Pair<Int, Int>>()

    /** The decode area of each call, null for the whole image. */
    private val areas = ArrayList<List<Int>?>()

    @Before
    fun standIn() {
        Jp2.openJpeg = { bytes, reduce, area ->
            calls += bytes.size to reduce
            areas += area?.toList()
            val header = Jp2.header(bytes)!!
            val a = area ?: intArrayOf(0, 0, header.width, header.height)
            // OpenJPEG's reduced area: each edge divided by the reduction, rounded up.
            val w = Jp2.reduced(a[2], reduce) - Jp2.reduced(a[0], reduce)
            val h = Jp2.reduced(a[3], reduce) - Jp2.reduced(a[1], reduce)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
        }
    }

    @After
    fun restore() {
        Jp2.openJpeg = realOpenJpeg
        Jp2.heapPixels = realHeap
        Decoders.openJp2Regions = realRegions
    }

    private fun fixture(name: String): ByteArray =
        javaClass.getResourceAsStream("/jp2/$name")?.use { it.readBytes() } ?: error("missing fixture $name")

    private val jp2 get() = fixture("rgb-lossy.jp2")
    private val j2k get() = fixture("gray-lossless.j2k")
    private val jpx get() = fixture("rgb.jpx")

    @Test
    fun sniffedByTheirBytes() {
        for (bytes in listOf(jp2, j2k, jpx)) assertEquals(ImageKind.JP2, ImageKind.sniff(bytes))
        assertNull(ImageKind.sniff(j2k.copyOf(3)))
        assertEquals(ImageKind.JP2, ImageKind.sniff(jp2.copyOf(ImageKind.HEADER_BYTES)))
        // JPEG XL's container differs from JP2's in its signature box type alone.
        assertEquals(ImageKind.JXL, ImageKind.sniff(jp2.copyOf().also { "JXL ".toByteArray().copyInto(it, 4) }))
    }

    @Test
    fun listedByExtension() {
        for (name in listOf("p.jp2", "P.J2K", "p.jpx")) assertTrue(name, Formats.isImageName(name))
        assertEquals("image/jp2", BookUris.mimeOf("p.jp2"))
        assertEquals("image/j2c", BookUris.mimeOf("p.j2k"))
        assertEquals("image/jpx", BookUris.mimeOf("p.jpx"))
        assertEquals(ImageKind.JP2, ConvertEstimate.formatOf("p.jpx"))
    }

    @Test
    fun sizedFromHeaders() {
        for (bytes in listOf(jp2, j2k, jpx)) {
            assertArrayEquals(intArrayOf(37, 23), Decoders.size(bytes))
            assertArrayEquals(intArrayOf(37, 23), Decoders.headerSize(bytes.inputStream()))
            assertArrayEquals(intArrayOf(37, 23), PageProbe.sizeOf(bytes))
        }
        val file = temp.newFile("page.jp2").apply { writeBytes(jp2) }
        assertArrayEquals(intArrayOf(37, 23), Decoders.size(file))
        assertNull(Jp2.size(jp2.copyOf(40)))
    }

    @Test
    fun codestreamSizeLeavesOutTheImageOffset() {
        // Only the header is read: the image moved 5 right and 3 down keeps its size.
        val moved = j2k.copyOf()
        fun put(at: Int, v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()).copyInto(moved, at)
        put(8, 42)
        put(12, 26)
        put(16, 5)
        put(20, 3)
        assertArrayEquals(intArrayOf(37, 23), Jp2.size(moved))
        assertEquals(37, Jp2.header(moved)!!.width)
    }

    /** [jp2] with a [length]-byte XML box after its file type box, ahead of its header. */
    private fun withLeadingXml(length: Int): ByteArray {
        val ftypEnd = 12 + 20
        val box = ByteArray(length).also {
            byteArrayOf((length shr 24).toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte()).copyInto(it)
            "xml ".toByteArray().copyInto(it, 4)
        }
        return ByteArrayOutputStream().apply {
            write(jp2, 0, ftypEnd)
            write(box)
            write(jp2, ftypEnd, jp2.size - ftypEnd)
        }.toByteArray()
    }

    @Test
    fun headerPastThePrefixIsReadWhole() {
        val bytes = withLeadingXml(ImageHeaders.PREFIX_BYTES + 100)
        assertNull(Decoders.headerSize(bytes.inputStream()))
        val file = temp.newFile("late.jp2").apply { writeBytes(bytes) }
        assertArrayEquals(intArrayOf(37, 23), Decoders.size(file))
    }

    @Test
    fun headerTellsLevelsAndWavelet() {
        val lossy = Jp2.header(jp2)!!
        assertEquals(3, lossy.levels)
        assertTrue(lossy.lossy)
        val reversible = Jp2.header(j2k)!!
        assertEquals(2, reversible.levels)
        assertFalse(reversible.lossy)
        assertEquals(false, PageFormat.of(jp2).lossless)
        assertNull(PageFormat.of(j2k).lossless)
        assertEquals("JPEG 2000", PageInfoText.name(ImageKind.JP2))
    }

    @Test
    fun theCodTransformByteTellsReversibleFromLossy() {
        val reversible = Jp2.header(Jp2Streams.codestream(30, 20))!!
        assertFalse(reversible.lossy)
        assertEquals(5, reversible.levels)
        assertTrue(Jp2.header(Jp2Streams.codestream(30, 20, reversible = false))!!.lossy)
        // A COC giving one component the 9/7 wavelet makes the image lossy.
        assertTrue(Jp2.header(Jp2Streams.codestream(30, 20, cocLossy = 1))!!.lossy)
        // Fewest and most bits of any component.
        val deep = Jp2.header(Jp2Streams.codestream(30, 20, bits = listOf(8, 12, 8)))!!
        assertEquals(8, deep.depth)
        assertEquals(12, deep.deepest)
        assertEquals(ImageKind.JP2, ImageKind.sniff(Jp2Streams.codestream(30, 20)))
    }

    @Test
    fun decodesThroughOpenJpegAndResamples() {
        val page = Decoders.decode(jp2, Target(20, 0))
        assertEquals(listOf(jp2.size to 0), calls)
        assertEquals(20, page.width)
        assertEquals(12, page.height)
        val file = temp.newFile("page.jpx").apply { writeBytes(jpx) }
        val whole = Decoders.decode(file, Target.NATIVE)
        assertEquals(37 to 23, whole.width to whole.height)
        assertEquals(jpx.size to 0, calls.last())
    }

    @Test
    fun capSkipsResolutionLevels() {
        // 37 x 23 = 851 pixels over a cap of 300: one level skipped, 19 x 12.
        val half = Decoders.decode(jp2, Target(capPixels = 300))
        assertEquals(1, calls.last().second)
        assertEquals(19 to 12, half.width to half.height)
        // No more levels than the image has.
        Decoders.decode(jp2, Target(capPixels = 1))
        assertEquals(3, calls.last().second)
        Decoders.decode(j2k, Target(capPixels = 1))
        assertEquals(2, calls.last().second)
    }

    @Test
    fun heapBudgetSkipsLevelsAndRefusesWhatStillExceedsIt() {
        Jp2.heapPixels = { 300 }
        Decoders.decode(jp2, Target.NATIVE)
        assertEquals(1, calls.last().second)
        // Three levels skipped leave 5 x 3 = 15 pixels.
        Jp2.heapPixels = { 14 }
        val e = decodeFailure { Decoders.decode(jp2, Target.NATIVE) }
        assertTrue(e.message, e.message!!.contains("too large"))
        assertEquals("refused before decoding", 1, calls.size)
    }

    @Test
    fun failedDecodeSaysSo() {
        Jp2.openJpeg = { _, _, _ -> null }
        val e = decodeFailure { Decoders.decode(jp2, Target.NATIVE) }
        assertEquals("Could not decode this JP2 image", e.message)
        assertFalse(e.transient)
    }

    /** [bytes] with component [component] of its codestream's SIZ marker set to [bits] per sample. */
    private fun withDepth(bytes: ByteArray, component: Int, bits: Int): ByteArray {
        val siz = (0 until bytes.size - 3).first { bytes[it] == 0xFF.toByte() && bytes[it + 1] == 0x4F.toByte() && bytes[it + 2] == 0xFF.toByte() && bytes[it + 3] == 0x51.toByte() } + 2
        return bytes.copyOf().also { it[siz + 40 + 3 * component] = (bits - 1).toByte() }
    }

    @Test
    fun samplesUnder8BitsAreRefusedBeforeOpenJpeg() {
        assertEquals(8, Jp2.header(jp2)!!.depth)
        for ((bytes, bits) in listOf(withDepth(j2k, 0, 1) to 1, withDepth(j2k, 0, 7) to 7, withDepth(jp2, 2, 4) to 4)) {
            assertEquals(bits, Jp2.header(bytes)!!.depth)
            val e = decodeFailure { Decoders.decode(bytes, Target.NATIVE) }
            assertEquals("JP2 images under 8 bits per sample are not supported", e.message)
        }
        assertEquals("OpenJPEG never called", emptyList<Pair<Int, Int>>(), calls)
        // Deeper samples still go through.
        Decoders.decode(withDepth(j2k, 0, 12), Target.NATIVE)
        assertEquals(1, calls.size)
    }

    @Test
    fun missingLibraryIsReportedNotThrown() {
        // The JVM has no OpenJPEG: the real decoder fails to load.
        Jp2.openJpeg = realOpenJpeg
        val e = decodeFailure { Decoders.decode(jp2, Target.NATIVE) }
        assertEquals("No JP2 decoder on this device", e.message)
    }

    @Test
    fun pagesInBooksAndFoldersDecodeAsJp2() {
        val book = Fixtures.zip(File(temp.root, "scans.cbz"), entry("001.jp2", jp2), entry("002.j2k", j2k), entry("003.jpx", jpx), entry("notes.txt"))
        PageSources.open(book, "UTF-8", File(temp.root, "cache")).use { source ->
            assertEquals(3, source.pageCount)
            for (i in 0 until 3) {
                val page = source.loadPage(i, Target.NATIVE)
                assertEquals(37 to 23, page.width to page.height)
            }
            assertArrayEquals(intArrayOf(37, 23), source.pageSize(1))
        }
        assertEquals(listOf(jp2.size, j2k.size, jpx.size), calls.map { it.first })

        val folder = temp.newFolder("loose")
        File(folder, "a.jp2").writeBytes(jp2)
        File(folder, "b.jpx").writeBytes(jpx)
        File(folder, "c.j2k").writeBytes(j2k)
        assertEquals(listOf("a.jp2", "b.jpx", "c.j2k"), FolderReads.images(folder)!!.map { it.name }.sorted())
        PageSources.open(File(folder, "c.j2k"), "UTF-8", File(temp.root, "cache")).use { source ->
            assertEquals(1, source.pageCount)
            assertEquals(37, source.loadPage(0, Target.NATIVE).width)
        }
        assertEquals(j2k.size, calls.last().first)
    }

    @Test
    fun regionsDecodeOnlyTheAreaRead() {
        val regions = Jp2.regions(jp2, 37, 23)!!
        assertEquals(37 to 23, regions.width to regions.height)
        val part = regions.read(4, 2, 30, 20, 1)
        assertEquals(listOf(4, 2, 30, 20), areas.last())
        assertEquals(jp2.size to 0, calls.last())
        assertEquals(26 to 18, part.width to part.height)
    }

    @Test
    fun regionSamplesSkipLevelsWithinTheImageAndTheArea() {
        val regions = Jp2.regions(jp2, 37, 23)!!
        // Sampled by 4: two levels, OpenJPEG's area rounded up at each edge (8 - 1 by 5 - 1).
        val quarter = regions.read(4, 2, 30, 20, 4)
        assertEquals(2, calls.last().second)
        assertEquals(7 to 4, quarter.width to quarter.height)
        // No more levels than the image has (3), nor than leave the area a pixel wide.
        regions.read(0, 0, 37, 23, 16)
        assertEquals(3, calls.last().second)
        regions.read(0, 0, 3, 20, 4)
        assertEquals(1, calls.last().second)
    }

    @Test
    fun regionHeapBudgetSkipsLevelsAndRefusesWhatStillExceedsIt() {
        val regions = Jp2.regions(jp2, 37, 23)!!
        // 37 x 23 over 100 pixels: two levels skipped leave 10 x 6.
        Jp2.heapPixels = { 100 }
        val part = regions.read(0, 0, 37, 23, 1)
        assertEquals(2, calls.last().second)
        assertEquals(10 to 6, part.width to part.height)
        Jp2.heapPixels = { 14 }
        val e = decodeFailure { regions.read(0, 0, 37, 23, 1) }
        assertTrue(e.message, e.message!!.contains("too large"))
        assertEquals("refused before decoding", 1, calls.size)
    }

    @Test
    fun regionsAreNotOfferedWhereAreasCannotBeTrusted() {
        assertNull("another size", Jp2.regions(jp2, 36, 23))
        assertNull("under 8 bits", Jp2.regions(withDepth(j2k, 0, 7), 37, 23))
        // The image off the reference grid's origin: decode areas would be on the grid, not the image.
        val moved = j2k.copyOf()
        fun put(at: Int, v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()).copyInto(moved, at)
        put(8, 42)
        put(12, 26)
        put(16, 5)
        put(20, 3)
        assertFalse(Jp2.header(moved)!!.atOrigin)
        assertTrue(Jp2.header(j2k)!!.atOrigin)
        assertNull("off the origin", Jp2.regions(moved, 37, 23))
    }

    @Test
    fun failedOrMissingRegionDecodesSaySo() {
        Jp2.openJpeg = { _, _, _ -> null }
        assertEquals("Could not decode part of this JP2 image", decodeFailure { Jp2.regions(jp2, 37, 23)!!.read(0, 0, 37, 23, 1) }.message)
        // The JVM has no OpenJPEG: the real decoder fails to load.
        Jp2.openJpeg = realOpenJpeg
        assertEquals("No JP2 decoder on this device", decodeFailure { Jp2.regions(jp2, 37, 23)!!.read(0, 0, 37, 23, 1) }.message)
    }

    @Test
    fun zoomDetailOfATallPageReadsRegions() {
        val tall = Jp2Streams.codestream(100, 20_000)
        val banded = Target(100, 0, banded = true)
        Decoders.openJp2Regions = { bytes, w, h -> Jp2.regions(bytes, w, h) }
        val detail = Decoders.detail(tall, banded, Long.MAX_VALUE)
        assertTrue(detail is RegionDetail)
        val band = detail.render(Region(0.0, 0.5, 1.0, 0.01), 100, 200, false)
        assertEquals(100 to 200, band.width to band.height)
        val area = areas.last()!!
        assertTrue("a band, not the page: $area", area[1] > 9_000 && area[3] < 11_000)
        detail.release()
        // Where OpenJPEG does not load (the JVM), the page decodes whole instead.
        Decoders.openJp2Regions = realRegions
        assertFalse(Decoders.detail(tall, banded, Long.MAX_VALUE) is RegionDetail)
        assertNull(areas.last())
    }

    private fun decodeFailure(block: () -> Unit): DecodeException {
        try {
            block()
        } catch (e: DecodeException) {
            return e
        }
        fail("decoded")
        throw AssertionError()
    }
}
