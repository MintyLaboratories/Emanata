package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.compact.PageProbe
import minty.emanata.data.BookEntry
import minty.emanata.data.EntryType
import minty.emanata.data.Thumbs
import minty.emanata.data.FolderReads
import minty.emanata.files.BookUris
import minty.emanata.files.ConvertEstimate
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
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
        Jp2.openJpeg = { bytes, reduce, area, _ ->
            calls += bytes.size to reduce
            areas += area?.toList()
            val header = Jp2.header(bytes)!!
            // OpenJPEG's strict mode, its default, refuses a codestream cut before its end marker.
            val whole = bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()
            val a = area ?: intArrayOf(0, 0, header.width, header.height)
            // OpenJPEG's reduced area: each edge divided by the reduction, rounded up.
            val w = Jp2.reduced(a[2], reduce) - Jp2.reduced(a[0], reduce)
            val h = Jp2.reduced(a[3], reduce) - Jp2.reduced(a[1], reduce)
            if (!whole) null else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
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
        Jp2.openJpeg = { _, _, _, _ -> null }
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
        Jp2.openJpeg = { _, _, _, _ -> null }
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

    @Test
    fun quickPreviewDecodesTheCoarsestLevelCoveringIt() {
        // 2000 x 3000 makes a 171 x 256 preview: 3 levels leave 250 x 375, 4 would leave 125 x 188.
        val page = Jp2Streams.codestream(2000, 3000)
        assertTrue(QuickPreviews().worthReading("scans/0001.jp2"))
        assertTrue(QuickPreviews().worthReading("0001.J2K"))
        assertArrayEquals("read whole", page, Decoders.quickBytes(page.inputStream()))
        val preview = Decoders.preview(page)!!
        assertEquals(listOf(page.size to 3), calls)
        assertEquals(171 to 256, preview.width to preview.height)
    }

    @Test
    fun quickPreviewLevelsFollowTheImage() {
        fun levelFor(bytes: ByteArray): Int {
            Decoders.preview(bytes)!!.also { val size = Previews.sizeOf(Jp2.header(bytes)!!.width, Jp2.header(bytes)!!.height); assertEquals(size[0] to size[1], it.width to it.height) }
            return calls.last().second
        }
        // Fewer levels than would cover the preview: all of them.
        assertEquals(2, levelFor(Jp2Streams.codestream(2000, 3000, levels = 2)))
        // One resolution level: nothing to skip.
        assertEquals(0, levelFor(Jp2Streams.codestream(600, 900, levels = 0)))
        // Odd sides, rounded up as OpenJPEG does: 2041 / 8 = 255.1 makes 256, the preview's height.
        assertEquals(3, levelFor(Jp2Streams.codestream(1361, 2041)))
        // 2040 / 8 = 255, a pixel short.
        assertEquals(2, levelFor(Jp2Streams.codestream(1360, 2040)))
        // Larger pages skip more: 8000 x 12000 to 250 x 375 at 5 levels.
        assertEquals(5, levelFor(Jp2Streams.codestream(8000, 12000)))
        // Tall strips and large pages of few levels: many times the preview's pixels, but 1/64 of the page's or less.
        assertEquals(3, levelFor(Jp2Streams.codestream(1000, 10_000, levels = 3)))
        assertEquals(4, levelFor(Jp2Streams.codestream(800, 20_000, levels = 4)))
        assertEquals(5, levelFor(Jp2Streams.codestream(1000, 40_000)))
        assertEquals(3, levelFor(Jp2Streams.codestream(6000, 9000, levels = 3)))
        // Already within the preview: decoded whole, given as it is.
        val small = Jp2Streams.codestream(100, 150)
        assertEquals(0, levelFor(small))
        // 16 bits per sample go through (the library cuts them to 8).
        assertEquals(3, levelFor(Jp2Streams.codestream(2000, 3000, bits = listOf(16))))
    }

    @Test
    fun aPageOfTooFewLevelsHasNoQuickPreview() {
        // 2000 x 3000 with one level leaves 1000 x 1500: 34 times the preview's pixels.
        for (levels in 0..1) assertNull(Decoders.preview(Jp2Streams.codestream(2000, 3000, levels = levels)))
        assertNull(Decoders.preview(Jp2Streams.codestream(8000, 12000, levels = 2)))
        assertNull(Decoders.preview(Jp2Streams.codestream(1000, 10_000, levels = 2)))
        assertEquals("nothing decoded", 0, calls.size)
        // Such a cover leaves the other pages theirs; a book of such pages is not read for more after four.
        val flat = Jp2Streams.codestream(2000, 3000, levels = 0)
        val page = Jp2Streams.codestream(2000, 3000)
        val book = Fixtures.zip(File(temp.root, "flat.cbz"), *Array(5) { entry("00$it.jp2", if (it < 4) flat else page) })
        // A cache of its own each time: a preview the first leaves would be the second's.
        fun open(cache: String) = PageSources.open(book, "UTF-8", File(temp.root, cache))
        open("one").use { source ->
            assertNull(source.loadPreview(0))
            assertEquals(171 to 256, source.loadPreview(4)!!.let { it.width to it.height })
        }
        open("two").use { source -> for (i in 0..4) assertNull("$i", source.loadPreview(i)) }
        assertEquals(1, calls.size)
    }

    @Test
    fun coversOfPagesWithoutAQuickPreviewLeaveOne() {
        val page = Jp2Streams.codestream(2000, 3000, levels = 1)
        val pages = object : PageSource {
            override val pageCount get() = 1
            override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(page, target)
            override fun loadPreview(index: Int): Bitmap? = Decoders.preview(page)
            override fun pageName(index: Int) = "001.jp2"
            override fun close() = Unit
        }
        val store = PreviewStore(File(temp.root, "previews"), { it.run() })
        val source = PreviewingSource(pages, store, "book")
        assertNull(source.loadPreview(0))
        source.loadPage(0, Thumbs.coverTarget(200, 300, Target(capPixels = 16_000_000L))).also { assertEquals(1000 to 1500, it.width to it.height) }
        assertEquals(1, calls.last().second)
        assertEquals(171 to 256, source.keptPreview(0)!!.let { it.width to it.height })
    }

    @Test
    fun quickPreviewsOfEncoderFilesReadTheirHeaders() {
        // Fixtures written by tools/jp2-fixtures.py (Pillow's OpenJPEG).
        val levels0 = Jp2.header(fixture("levels0-gray.j2k"))!!
        assertEquals(listOf(33, 21, 0, 8), listOf(levels0.width, levels0.height, levels0.levels, levels0.depth))
        val rgba = Jp2.header(fixture("odd-rgba.jp2"))!!
        assertEquals(listOf(45, 29, 2, 8), listOf(rgba.width, rgba.height, rgba.levels, rgba.depth))
        assertTrue(rgba.lossy)
        val deep = Jp2.header(fixture("gray16.jp2"))!!
        assertEquals(listOf(31, 19, 3, 16, 16), listOf(deep.width, deep.height, deep.levels, deep.depth, deep.deepest))
        assertFalse(deep.lossy)
        val tiled = Jp2.header(fixture("tiled.jp2"))!!
        assertEquals(listOf(64, 48, 3), listOf(tiled.width, tiled.height, tiled.levels))
        for (name in listOf("levels0-gray.j2k", "odd-rgba.jp2", "gray16.jp2", "tiled.jp2")) {
            val bytes = fixture(name)
            val preview = Decoders.preview(bytes)!!
            val header = Jp2.header(bytes)!!
            assertEquals(name, header.width to header.height, preview.width to preview.height)
            assertEquals(name, 0, calls.last().second)
        }
    }

    @Test
    fun quickPreviewFailuresSaySo() {
        // Headers whole, data cut: OpenJPEG refuses it, whatever levels it would skip.
        val cut = fixture("tiled-cut.jp2")
        assertEquals(64, Jp2.header(cut)!!.width)
        assertEquals("Could not decode this JP2 image", decodeFailure { Decoders.preview(cut) }.message)
        // Cut inside the headers.
        assertEquals("Not a valid JP2 image", decodeFailure { Decoders.preview(jp2.copyOf(60)) }.message)
        assertEquals("JP2 images under 8 bits per sample are not supported", decodeFailure { Decoders.preview(withDepth(j2k, 0, 4)) }.message)
        Jp2.heapPixels = { 10 }
        assertTrue(decodeFailure { Decoders.preview(Jp2Streams.codestream(2000, 3000, levels = 3)) }.message!!.contains("too large"))
        // Past the heap budget at the covering level, more levels are skipped.
        Jp2.heapPixels = { 40_000 }
        Decoders.preview(Jp2Streams.codestream(2000, 3000))
        assertEquals(4, calls.last().second)
        Jp2.openJpeg = realOpenJpeg
        assertEquals("No JP2 decoder on this device", decodeFailure { Decoders.preview(jp2) }.message)
    }

    @Test
    fun levelWindowPutsTheImageWhereTheLevelSamplesIt() {
        // At k levels, sample n sits on image pixel n * 2^k: the image starts (2^k - 1) / 2^(k+1) level pixels in.
        assertEquals(Resampler.Window(0.4375, 0.4375, 250.0, 375.0), Jp2.window(2000, 3000, 250, 375))
        assertEquals(Resampler.Window(0.25, 0.25, 683.5, 1023.5), Jp2.window(1367, 2047, 684, 1024))
        assertEquals(Resampler.Window(0.0, 0.0, 37.0, 23.0), Jp2.window(37, 23, 37, 23))
        assertNull("no level of that size", Jp2.window(2000, 3000, 251, 375))
    }

    @Test
    fun pagesOfABookGiveQuickPreviews() {
        val page = Jp2Streams.codestream(2000, 3000)
        val book = Fixtures.zip(File(temp.root, "scans.cbz"), entry("001.jp2", page), entry("002.jp2", page))
        PageSources.open(book, "UTF-8", File(temp.root, "cache")).use { source ->
            val preview = source.loadPreview(1)!!
            assertEquals(171 to 256, preview.width to preview.height)
        }
        assertEquals(page.size to 3, calls.last())
    }

    @Test
    fun coversDecodeTheCoarsestLevelCoveringTheirBox() {
        assertEquals(3, Jp2.coverLevels(2000, 3000, 200, 300))
        // A box larger than the image, or none: whole.
        assertEquals(0, Jp2.coverLevels(2000, 3000, 2400, 300))
        assertEquals(0, Jp2.coverLevels(2000, 3000, 0, 0))
        // Wide enough to be a wraparound: whole, for its barcode and front.
        assertEquals(0, Jp2.coverLevels(3000, 2000, 200, 300))
        val full = Target(capPixels = 16_000_000L)
        val target = Thumbs.coverTarget(200, 300, full)
        assertEquals(full.copy(coverWidth = 200, coverHeight = 300), target)
        // A sized target, or no box: as it was.
        val sized = Target(400, 600, capPixels = 16_000_000L)
        assertEquals(sized, Thumbs.coverTarget(200, 300, sized))
        assertEquals(full, Thumbs.coverTarget(0, 0, full))
        // The level comes from the header the decode parses: no size probe beforehand.
        fun reduceOf(bytes: ByteArray, t: Target = target): Int {
            Decoders.decode(bytes, t)
            return calls.last().second
        }
        Decoders.decode(Jp2Streams.codestream(2000, 3000), target).also { assertEquals(250 to 375, it.width to it.height) }
        assertEquals(3, calls.last().second)
        assertEquals(0, reduceOf(Jp2Streams.codestream(3000, 2000)))
        // Fewer levels than the box allows: all of them.
        assertEquals(2, reduceOf(Jp2Streams.codestream(2000, 3000, levels = 2)))
        // A cap skipping more than the box would still rules.
        assertEquals(5, reduceOf(Jp2Streams.codestream(2000, 3000), target.copy(capPixels = 10_000L)))
        // Without a box, as before.
        assertEquals(0, reduceOf(Jp2Streams.codestream(2000, 3000), full))
    }

    @Test
    fun quickPreviewsResampleFromWhereTheLevelSitsOnTheImage() {
        // A stand-in level black left of its column 100, white from it: placement shows at the edge.
        fun edged(w: Int, h: Int) = Bitmap.createBitmap(IntArray(w * h) { if (it % w < 100) 0xFF000000.toInt() else -1 }, w, h, Bitmap.Config.ARGB_8888)
        Jp2.openJpeg = { bytes, reduce, _, _ ->
            calls += bytes.size to reduce
            val header = Jp2.header(bytes)!!
            edged(Jp2.reduced(header.width, reduce), Jp2.reduced(header.height, reduce))
        }
        val preview = Decoders.preview(Jp2Streams.codestream(2000, 3000))!!
        assertEquals(3, calls.last().second)
        val size = intArrayOf(171, 256)
        fun row(b: Bitmap) = IntArray(b.width).also { b.getPixels(it, 0, b.width, 0, 100, b.width, 1) }.toList()
        assertEquals("placed by the level's window", row(Previews.make(edged(250, 375), size, Jp2.window(2000, 3000, 250, 375))), row(preview))
        assertFalse("not resampled as a box average", row(Previews.make(edged(250, 375), size)) == row(preview))
    }

    @Test
    fun aLooseJp2CoverOnAShareIsReadOnce() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        Thumbs.clear(context)
        val share = temp.newFolder("share")
        val fake = FakeRemoteFs(share)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        try {
            val bytes = Jp2Streams.codestream(2000, 3000)
            File(share, "loose.jp2").writeBytes(bytes)
            val file = Remotes.file("/net/s1/loose.jp2")
            Thumbs.load(context, BookEntry(file, file.name, false, EntryType.IMAGE, bytes.size.toLong(), 0L), "UTF-8", 200, 300)!!
            assertEquals(3, calls.last().second)
            assertEquals(bytes.size.toLong(), fake.bytesRead)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun aJp2BookCoverDecodesReduced() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        Thumbs.clear(context)
        val book = Fixtures.zip(File(temp.root, "cover.cbz"), entry("001.jp2", Jp2Streams.codestream(2000, 3000)))
        val entry = BookEntry(book, book.name, false, EntryType.ARCHIVE, book.length(), book.lastModified())
        val cover = Thumbs.load(context, entry, "UTF-8", 200, 300)!!
        assertEquals(200 to 300, cover.width to cover.height)
        assertEquals(3, calls.last().second)
        val image = File(temp.root, "loose.jp2").apply { writeBytes(Jp2Streams.codestream(2000, 3000)) }
        Thumbs.load(context, BookEntry(image, image.name, false, EntryType.IMAGE, image.length(), image.lastModified()), "UTF-8", 200, 300)!!
        assertEquals(3, calls.last().second)
        // A solid archive's cover page too.
        val solid = Fixtures.solidSevenZip(File(temp.root, "solid.cb7"), entry("001.jp2", Jp2Streams.codestream(1000, 1500)))
        Thumbs.load(context, BookEntry(solid, solid.name, false, EntryType.ARCHIVE, solid.length(), solid.lastModified()), "UTF-8", 200, 300)!!
        assertEquals(2, calls.last().second)
    }

    @Test
    fun coversFromCoarserLevelsLeaveNoPreviewSoTheQuickOneMakesIt() {
        val page = Jp2Streams.codestream(2000, 3000)
        val pages = object : PageSource {
            override val pageCount get() = 1
            override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(page, target)
            override fun loadPreview(index: Int): Bitmap? = Decoders.preview(page)
            override fun pageName(index: Int) = "001.jp2"
            override fun close() = Unit
        }
        val inline = java.util.concurrent.Executor { it.run() }
        val store = PreviewStore(File(temp.root, "previews"), inline)
        val source = PreviewingSource(pages, store, "book")
        val key = PreviewStore.keyOf("book", 0, "001.jp2")
        val full = Target(capPixels = 16_000_000L)
        // A list-row cover's box: 4 levels, 125 x 188, under the 171 x 256 preview.
        source.loadPage(0, Thumbs.coverTarget(108, 144, full)).also { assertEquals(125 to 188, it.width to it.height) }
        assertNull(store.get(key))
        // A grid cover's box: 2 levels, 500 x 750, larger than the preview but off its place on the page.
        source.loadPage(0, Thumbs.coverTarget(400, 600, full)).also { assertEquals(500 to 750, it.width to it.height) }
        assertNull(store.get(key))
        // The quick preview, from the level's window, is stored.
        assertEquals(171 to 256, source.loadPreview(0)!!.let { it.width to it.height })
        assertEquals(171 to 256, store.get(key)!!.let { it.width to it.height })
        // A cover decoded whole (a box larger than the page) still leaves its preview.
        val whole = PreviewStore(File(temp.root, "whole"), inline)
        PreviewingSource(pages, whole, "book").loadPage(0, Thumbs.coverTarget(2400, 3600, full))
        assertEquals(0, calls.last().second)
        assertEquals(171 to 256, whole.get(key)!!.let { it.width to it.height })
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
