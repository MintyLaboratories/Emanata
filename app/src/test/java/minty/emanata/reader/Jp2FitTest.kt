package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.compact.AndroidImages
import minty.emanata.compact.PageWork
import minty.emanata.data.Thumbs
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.IccProfiles
import minty.emanata.testing.Jp2Streams
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.io.File

/** Which JPEG 2000 component layouts reach the library ([Jp2Fit]), at every way in, and what it gets of them; a stand-in decodes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Jp2FitTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val realOpenJpeg = Jp2.openJpeg
    private val realRegions = Decoders.openJp2Regions
    private val realHeap = Jp2.heapPixels

    /** One call to the library: the file, the levels skipped and the area. */
    private class Call(val bytes: ByteArray, val reduce: Int, val area: List<Int>?)

    private val calls = ArrayList<Call>()

    @Before
    fun standIn() {
        Decoders.openJp2Regions = { bytes, w, h -> Jp2.regions(bytes, w, h) }
        Jp2.openJpeg = { bytes, reduce, area, _ ->
            calls += Call(bytes, reduce, area?.toList())
            val header = Jp2.header(bytes)!!
            val a = area ?: intArrayOf(0, 0, header.width, header.height)
            val x = Jp2.reduced(a[0], reduce)
            val y = Jp2.reduced(a[1], reduce)
            val w = Jp2.reduced(a[2], reduce) - x
            val h = Jp2.reduced(a[3], reduce) - y
            // Each pixel says where it lies on the image at this resolution.
            Bitmap.createBitmap(IntArray(w * h) { at(x + it % w, y + it / w) }, w, h, Bitmap.Config.ARGB_8888)
        }
    }

    @After
    fun restore() {
        Jp2.openJpeg = realOpenJpeg
        Decoders.openJp2Regions = realRegions
        Jp2.heapPixels = realHeap
    }

    private fun at(x: Int, y: Int): Int = (0xFF shl 24) or ((x and 0xFF) shl 16) or (y and 0xFF)

    private val each = 1 to 1
    private val half = 2 to 2
    private val rgb = List(3) { each }

    private fun stream(steps: List<Pair<Int, Int>>, w: Int = 2001, h: Int = 3001, bits: List<Int> = steps.map { 8 }, left: Int = 0, top: Int = 0, reversible: Boolean = true) =
        Jp2Streams.codestream(w, h, bits, reversible, steps = steps, left = left, top = top)

    private fun named(space: Int, steps: List<Pair<Int, Int>>, vararg more: ByteArray) = Jp2Streams.boxed(stream(steps), listOf(Jp2Streams.space(space)), more = more.toList())

    /** Every way a page's bytes reach the library, by name. */
    private fun waysIn(page: ByteArray): Map<String, () -> Any?> {
        val file = File(temp.root, "page.jp2").apply { writeBytes(page) }
        val size = Jp2.size(page)!!
        return mapOf(
            "whole" to { Decoders.decode(page, Target.NATIVE) },
            "file" to { Decoders.decode(file, Target.NATIVE) },
            "reduced" to { Decoders.decode(page, Target(capPixels = 1_000_000)) },
            "cover" to { Decoders.decode(page, Thumbs.coverTarget(200, 300, Target(capPixels = 16_000_000L))) },
            "preview" to { Decoders.preview(page) },
            "part" to { Jp2.regions(page, size[0], size[1])!!.read(0, 0, 64, 64, 1) },
            "detail" to { Decoders.detail(page, Target(size[0], 0), Long.MAX_VALUE).release() },
            "conversion" to { AndroidImages.jp2Pixels(page, asStored = true)!! }
        )
    }

    /** What the library got of [page] at every way in; all the same bytes. */
    private fun handed(name: String, page: ByteArray): ByteArray {
        var got: ByteArray? = null
        for ((way, open) in waysIn(page)) {
            calls.clear()
            open()
            assertTrue("$name, $way: called", calls.isNotEmpty())
            for (call in calls) assertArrayEquals("$name, $way", got ?: call.bytes.also { got = it }, call.bytes)
        }
        return got!!
    }

    private fun assertRefused(name: String, page: ByteArray) {
        calls.clear()
        assertFalse(name, Jp2.header(page)!!.fits)
        for ((way, open) in waysIn(page)) {
            val e = assertThrows("$name, $way", Exception::class.java) { open() }
            if (e is DecodeException) assertEquals("$name, $way", DecodeException.Why.UNSUPPORTED, e.why)
        }
        val size = Jp2.size(page)!!
        assertNull(name, Jp2.regions(page, size[0], size[1]))
        for (images in listOf(AndroidImages, FakeImages())) assertThrows(name, PageWork.Unconverted::class.java) { PageWork(FakeJxl(), images).compatible(page) }
        assertEquals("$name: never called", 0, calls.size)
    }

    @Test
    fun layoutsTheLibraryReadsRightReachItAsTheyAre() {
        val pages = mapOf(
            "gray" to stream(listOf(each)),
            "gray and alpha" to stream(List(2) { each }),
            "color" to stream(rgb),
            "color and alpha" to stream(List(4) { each }),
            "4:2:0" to stream(listOf(each, half, half)),
            "4:2:2" to stream(listOf(each, 2 to 1, 2 to 1)),
            "4:2:0, named" to named(18, listOf(each, half, half)),
            "4:2:0 and alpha, named" to named(18, listOf(each, half, half, each)),
            "4:2:0 as sRGB" to named(16, listOf(each, half, half)),
            "color, alpha and a small fifth" to stream(rgb + each + half),
            "CMYK" to named(12, List(4) { each }),
            "CMYK and alpha" to named(12, List(5) { each }),
            "4:2:0, its colors told apart" to named(18, listOf(each, half, half), Jp2Streams.channels(Triple(0, 0, 1), Triple(1, 0, 3), Triple(2, 0, 2))),
            "4:2:0, brightness last" to named(18, listOf(half, half, each), Jp2Streams.channels(Triple(2, 0, 1), Triple(1, 0, 2), Triple(0, 0, 3)))
        )
        for ((name, page) in pages) {
            assertTrue(name, Jp2.header(page)!!.fits)
            assertFalse(name, Jp2.header(page)!!.opaqued)
            assertArrayEquals(name, page, handed(name, page))
        }
        // Not copied either.
        val page = pages.getValue("4:2:0")
        calls.clear()
        Decoders.decode(page, Target.NATIVE)
        assertSame(page, calls.single().bytes)
    }

    /** What a file made for the library says it shows: its components' numbers, and the header boxes there are. */
    private fun mapped(file: ByteArray): Pair<List<Int>, List<String>> {
        val text = String(file, Charsets.ISO_8859_1)
        val cmap = text.indexOf("cmap") + 4
        val count = ((file[cmap - 6].toInt() and 0xFF) shl 8 or (file[cmap - 5].toInt() and 0xFF)) / 4 - 2
        for (i in 0 until count) assertEquals("as they are", listOf<Byte>(0, 0), listOf(file[cmap + 4 * i + 2], file[cmap + 4 * i + 3]))
        return List(count) { file[cmap + 4 * it + 1].toInt() } to listOf("ihdr", "bpcc", "colr", "pclr", "cmap", "cdef").filter { text.substring(0, text.indexOf("jp2c")).contains(it) }
    }

    @Test
    fun transparencyOfAnotherResolutionIsLeftOut() {
        val boxes = listOf("ihdr", "pclr", "cmap")
        val pages = mapOf(
            "color" to Triple(stream(rgb + half), listOf(0, 1, 2), boxes),
            "color, alpha half as wide" to Triple(stream(rgb + (2 to 1)), listOf(0, 1, 2), boxes),
            "gray" to Triple(stream(listOf(each, half)), listOf(0), boxes),
            "gray, larger alpha" to Triple(stream(listOf(half, each)), listOf(0), boxes),
            "4:2:0" to Triple(stream(listOf(each, half, half, half)), listOf(0, 1, 2), boxes),
            "4:2:0 not named, whole alpha" to Triple(stream(listOf(each, half, half, each)), listOf(0, 1, 2), boxes),
            "sRGB" to Triple(named(16, rgb + half), listOf(0, 1, 2), listOf("ihdr", "colr", "pclr", "cmap")),
            "CMYK" to Triple(named(12, List(4) { each } + half), listOf(0, 1, 2, 3), listOf("ihdr", "colr", "pclr", "cmap")),
            "alpha first" to Triple(
                named(16, listOf(half) + rgb, Jp2Streams.channels(Triple(0, 1, 0), Triple(1, 0, 1), Triple(2, 0, 2), Triple(3, 0, 3))),
                listOf(1, 2, 3), listOf("ihdr", "colr", "pclr", "cmap")
            )
        )
        for ((name, wanted) in pages) {
            val (page, kept, header) = wanted
            // Half-size gray has no parts to read, as its samples are not the image's pixels.
            val whole = name != "gray, larger alpha"
            val got = if (whole) handed(name, page) else {
                assertNull(Jp2.regions(page, 2001, 3001))
                Decoders.decode(page, Target.NATIVE).let { calls.last().bytes }
            }
            assertEquals(name, kept to header, mapped(got))
            val start = Jp2Streams.codestreamOf(page)
            assertArrayEquals("$name: the image itself as it is", page.copyOfRange(start, page.size), got.copyOfRange(Jp2Streams.codestreamOf(got), got.size))
            assertArrayEquals(name, Jp2.size(page), Jp2.size(got))
            assertTrue(name, Jp2.header(page)!!.opaqued)
            assertEquals(name, kept.size, Jp2.header(page)!!.bits.size)
            // A conversion would lose the transparency.
            for (images in listOf(AndroidImages, FakeImages())) assertThrows(name, PageWork.Unconverted::class.java) { PageWork(FakeJxl(), images).compatible(page) }
        }
    }

    @Test
    fun depthsGoWithTheComponentsKept() {
        val page = stream(rgb + half, bits = listOf(12, 12, 12, 16))
        Decoders.decode(page, Target.NATIVE)
        val got = calls.single().bytes
        val pclr = String(got, Charsets.ISO_8859_1).indexOf("pclr") + 4
        // One entry of three channels, each of 12 bits, in two bytes.
        assertEquals(listOf<Byte>(0, 1, 3, 11, 11, 11, 0, 0, 0, 0, 0, 0), got.slice(pclr until pclr + 12))
        assertEquals("cmap", String(got, pclr + 16, 4))
    }

    @Test
    fun otherLayoutsAreRefusedAtEveryWayIn() {
        val pages = mapOf(
            "third small" to stream(listOf(each, each, half)),
            "second small" to stream(listOf(each, half, each)),
            "4:4:0" to stream(listOf(each, 1 to 2, 1 to 2)),
            "4:1:1" to stream(listOf(each, 4 to 1, 4 to 1)),
            "4:1:0" to stream(listOf(each, 4 to 4, 4 to 4)),
            "small first" to stream(listOf(half, each, each)),
            "third small, and alpha" to stream(listOf(each, each, half, each)),
            "CMYK, small black" to named(12, rgb + half),
            "YCCK, small black" to named(13, rgb + half),
            "small black by a profile" to Jp2Streams.file(stream(rgb + half), IccProfiles.table("CMYK")),
            "small fourth with an unreadable profile" to Jp2Streams.file(stream(rgb + half), ByteArray(10)),
            "CMYK, 4:2:0" to named(12, listOf(each, half, half, half)),
            "small fourth color" to named(16, rgb + half, Jp2Streams.channels(Triple(0, 0, 1), Triple(1, 0, 2), Triple(2, 0, 3), Triple(3, 0, 4))),
            "palette, small alpha" to Jp2Streams.boxed(stream(listOf(each, half)), listOf(Jp2Streams.space(16)), more = listOf(Jp2Streams.palette(8, 8, 8))),
            "a sample every 0 pixels" to stream(rgb + (0 to 1)),
            "a sample every 0 rows" to stream(List(3) { 1 to 0 }),
            "4:2:0, its header ending within a box" to named(18, listOf(each, half, half), ByteArray(4)),
            "small alpha, its header ending within a box" to named(16, rgb + half, ByteArray(4)),
            "4:2:0, a box past the header's end" to named(18, listOf(each, half, half), byteArrayOf(0, 0, 0, 99) + "xml ".toByteArray()),
            "definitions cut short" to named(18, listOf(each, half, half), Jp2Streams.box("cdef", byteArrayOf(0, 3, 0, 0))),
            "definitions not of all" to named(18, listOf(each, half, half), Jp2Streams.channels(Triple(0, 0, 1))),
            "definitions of no component" to named(18, listOf(each, half, half), Jp2Streams.channels(Triple(0, 0, 1), Triple(1, 0, 2), Triple(2, 0, 3), Triple(3, 1, 0)))
        )
        for ((name, page) in pages) assertRefused(name, page)
    }

    @Test
    fun boxesOutsideTheHeaderAreNotTrusted() {
        val uneven = stream(rgb + half)
        fun page(stream: ByteArray, after: ByteArray) = Jp2Streams.boxed(stream, listOf(Jp2Streams.space(16)), after = after)
        // The library reads these too, once it has the header.
        for (after in listOf(Jp2Streams.space(12), Jp2Streams.channels(Triple(0, 0, 1)), Jp2Streams.palette(8), Jp2Streams.box("jp2h", ByteArray(0)))) assertRefused("uneven", page(uneven, after))
        assertRefused("a palette", page(stream(rgb), Jp2Streams.palette(4, 8, 8)))
        assertRefused("a second header", page(stream(rgb), Jp2Streams.box("jp2h", Jp2Streams.palette(4))))
        // Others, or for components alike, change nothing.
        for (page in listOf(page(uneven, Jp2Streams.box("xml ", ByteArray(5))), page(stream(rgb), Jp2Streams.space(12)))) assertTrue(Jp2.header(page)!!.fits)
    }

    @Test
    fun aPaletteOfFewerThan8BitsIsRefused() {
        fun page(vararg bits: Int) = Jp2Streams.boxed(stream(listOf(each)), listOf(Jp2Streams.space(16)), more = listOf(Jp2Streams.palette(*bits)))
        Decoders.decode(page(8, 8, 8), Target.NATIVE)
        assertEquals(1, calls.size)
        for (page in listOf(page(5, 6, 5), page(8, 8, 1))) {
            assertEquals(DecodeException.Why.UNSUPPORTED, assertThrows(DecodeException::class.java) { Decoders.decode(page, Target.NATIVE) }.why)
            assertThrows(DecodeException::class.java) { Decoders.preview(page) }
            assertNull(Jp2.regions(page, 2001, 3001))
        }
        assertEquals(1, calls.size)
    }

    @Test
    fun imagesOffTheOriginStartAtASampleOfTheirColors() {
        val chroma = listOf(each, half, half)
        // 8 across and 24 down start at a color sample with up to two levels skipped, at three no longer.
        val page = stream(chroma, left = 8, top = 24)
        assertEquals(2, Jp2.header(page)!!.levels)
        Decoders.decode(page, Target(capPixels = 1))
        assertEquals(2, calls.last().reduce)
        assertEquals(0, Jp2.header(stream(chroma, left = 2))!!.levels)
        for ((x, y) in listOf(1 to 0, 0 to 3, 4 to 1)) assertRefused("$x, $y", stream(chroma, left = x, top = y))
        // 4:2:2 has colors for every row.
        assertEquals(5, Jp2.header(stream(listOf(each, 2 to 1, 2 to 1), top = 3))!!.levels)
        // Components alike start anywhere, without the transparency too.
        for (steps in listOf(rgb, rgb + half)) {
            val header = Jp2.header(stream(steps, left = 5, top = 3))!!
            assertTrue(header.fits)
            assertEquals(5, header.levels)
        }
        val moved = stream(rgb + half, left = 5, top = 3)
        Decoders.decode(moved, Target.NATIVE)
        assertArrayEquals(Jp2.size(moved), Jp2.size(calls.last().bytes))
    }

    @Test
    fun partsStartAtASampleOfEveryComponent() {
        val area = intArrayOf(101, 203, 341, 503)
        for ((steps, start) in mapOf(
            listOf(each, half, half) to listOf(100 to 202, 100 to 200, 96 to 200),
            listOf(each, 2 to 1, 2 to 1) to listOf(100 to 203, 100 to 203, 96 to 203),
            // Transparency left out is still decoded, as is a component past it.
            listOf(each, half) to listOf(100 to 202, 100 to 200, 96 to 200),
            rgb + (8 to 4) to listOf(96 to 200, 96 to 200, 96 to 192),
            rgb + each + half to listOf(100 to 202, 100 to 200, 96 to 200),
            listOf(each, half, half, 3 to 3) to listOf(96 to 198, 96 to 192, 96 to 192),
            rgb + (255 to 254) + (253 to 251) + (247 to 241) + (239 to 233) + (229 to 227) to List(3) { 0 to 0 },
            rgb to List(3) { 101 to 203 }
        )) {
            val regions = Jp2.regions(stream(steps), 2001, 3001)!!
            for (reduce in 0..2) {
                val part = regions.read(area[0], area[1], area[2], area[3], 1 shl reduce)
                assertEquals("$steps $reduce", listOf(start[reduce].first, start[reduce].second, 341, 503), calls.last().area)
                // The rectangle asked for all the same, from its own first pixel to its last.
                val x = Jp2.reduced(101, reduce)
                val y = Jp2.reduced(203, reduce)
                val w = Jp2.reduced(341, reduce) - x
                val h = Jp2.reduced(503, reduce) - y
                assertEquals(w to h, part.width to part.height)
                assertEquals(at(x, y), part.getPixel(0, 0))
                assertEquals(at(x + w - 1, y + h - 1), part.getPixel(w - 1, h - 1))
            }
        }
        // Already at one: nothing more.
        Jp2.regions(stream(listOf(each, half, half)), 2001, 3001)!!.read(8, 16, 100, 100, 4)
        assertEquals(listOf(8, 16, 100, 100), calls.last().area)
    }

    @Test
    fun theHeapHoldsTheRectangleDecoded() {
        val regions = Jp2.regions(stream(listOf(each, half, half)), 2001, 3001)!!
        // 240 x 300 asked for, 241 x 301 decoded.
        for ((heap, reduce) in listOf(241L * 301 to 0, 240L * 300 to 1)) {
            Jp2.heapPixels = { heap }
            regions.read(101, 203, 341, 503, 1)
            assertEquals(reduce, calls.last().reduce)
        }
        // A single pixel has no level to skip, and takes four.
        calls.clear()
        Jp2.heapPixels = { 3 }
        assertThrows(DecodeException::class.java) { regions.read(101, 203, 102, 204, 1) }
        assertEquals(0, calls.size)
        Jp2.heapPixels = { 4 }
        regions.read(101, 203, 102, 204, 1)
        assertEquals(listOf(100, 202, 102, 204), calls.single().area)
    }

    @Test
    fun sizesOfOneComponentAloneDoNotMatterWhereAllAreAlike() {
        // Every component of half the image's resolution: decoded, but no parts, whose areas are in the image's pixels.
        val page = stream(List(3) { half })
        assertTrue(Jp2.header(page)!!.fits)
        assertNull(Jp2.regions(page, 2001, 3001))
        Decoders.decode(page, Target.NATIVE)
        assertSame(page, calls.single().bytes)
    }

    @Test
    fun headersThatDoNotReadNeverReachTheLibrary() {
        val page = stream(rgb)
        val sizeMarker = page.copyOfRange(2, 2 + 2 + 38 + 9)
        val broken = mapOf(
            "cut in its components" to page.copyOf(46),
            "more components than given" to page.copyOf().also { it[41] = 9 },
            "a second size" to page.copyOf(2 + sizeMarker.size) + sizeMarker + page.copyOfRange(2 + sizeMarker.size, page.size),
            "no coding style" to page.copyOf(2 + sizeMarker.size) + byteArrayOf(-1, 0xD9.toByte())
        )
        for ((name, bytes) in broken) {
            assertNull(name, Jp2.header(bytes))
            assertEquals(name, DecodeException.Why.NOT_VALID, assertThrows(DecodeException::class.java) { Decoders.decode(bytes, Target.NATIVE) }.why)
            assertThrows(name, DecodeException::class.java) { Decoders.preview(bytes) }
            assertNull(name, Jp2.regions(bytes, 2001, 3001))
            assertNull(name, AndroidImages.jp2Pixels(bytes, asStored = true))
        }
        assertEquals(0, calls.size)
    }

    @Test
    fun filesOfAnEncoderFit() {
        // Written by tools/jp2-fixtures.py with OpenJPEG's opj_compress.
        fun fixture(name: String) = javaClass.getResourceAsStream("/jp2/$name")!!.use { it.readBytes() }
        val chroma = Jp2.header(fixture("chroma-420.j2k"))!!
        assertEquals(listOf(64, 48, 2), listOf(chroma.width, chroma.height, chroma.levels))
        assertTrue(chroma.fits && !chroma.opaqued)
        for (name in listOf("alpha-half.jp2", "gray-alpha-half.j2k")) {
            assertTrue(name, Jp2.header(fixture(name))!!.opaqued)
            assertNotNull(Decoders.preview(fixture(name)))
            assertNotNull(Jp2.header(calls.last().bytes))
        }
        for (name in listOf("rgb-lossy.jp2", "gray-lossless.j2k", "rgb.jpx", "odd-rgba.jp2", "gray16.jp2", "tiled.jp2", "levels0-gray.j2k")) assertFalse(name, Jp2.header(fixture(name))!!.run { !fits || opaqued })
    }
}
