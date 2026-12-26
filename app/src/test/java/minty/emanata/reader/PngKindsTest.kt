package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.InflaterInputStream
import kotlin.random.Random

/**
 * Every kind of PNG there is, each color type, depth, transparency and interlacing: which decoder
 * [Decoders] gives it to, and that the page is the platform's whichever that is. Native code's place
 * is taken by [Reference], a plain decoder; native code itself is checked in `src/test/cpp/png_page_test.c`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PngKindsTest {
    private val native = Reference()
    private val random = Random(5)

    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun standIn() {
        PngPages.kernel = native
    }

    @After
    fun restore() {
        PngPages.kernel = null
        PngPages.use = PngPages.Use.FASTER
    }

    /** What decodes a kind: native code as the app has it, only when it gets every kind, or never. */
    private enum class By { NATIVE, NATIVE_WHEN_ALL, PLATFORM }

    private class Kind(val name: String, val color: Int, val depth: Int, val by: By)

    private val kinds = listOf(
        Kind("gray 1", 0, 1, By.NATIVE), Kind("gray 2", 0, 2, By.NATIVE), Kind("gray 4", 0, 4, By.NATIVE),
        Kind("gray 8", 0, 8, By.NATIVE), Kind("gray 16", 0, 16, By.NATIVE),
        Kind("palette 1", 3, 1, By.NATIVE), Kind("palette 2", 3, 2, By.NATIVE), Kind("palette 4", 3, 4, By.NATIVE),
        Kind("palette 8", 3, 8, By.NATIVE_WHEN_ALL),
        Kind("gray with alpha 8", 4, 8, By.NATIVE_WHEN_ALL), Kind("gray with alpha 16", 4, 16, By.NATIVE_WHEN_ALL),
        Kind("RGB 8", 2, 8, By.NATIVE), Kind("RGB 16", 2, 16, By.PLATFORM),
        Kind("RGBA 8", 6, 8, By.NATIVE), Kind("RGBA 16", 6, 16, By.PLATFORM)
    )

    /** A page of random samples; with [clear], a color key found in it, or a palette's alphas. */
    private fun page(kind: Kind, clear: Boolean, interlaced: Boolean): ByteArray {
        val n = channels(kind.color)
        val samples = Array(H) { IntArray(W * n) { random.nextInt(1 shl kind.depth) } }
        val rows = ByteArrayOutputStream()
        for (pass in passes(interlaced)) {
            for (y in pass.y until H step pass.dy) {
                val row = (pass.x until W step pass.dx).flatMap { x -> samples[y].slice(n * x until n * x + n) }
                val stored = ByteArray((row.size * kind.depth + 7) / 8)
                for ((i, v) in row.withIndex()) for (b in 0 until kind.depth) {
                    val bit = i * kind.depth + b
                    if (v shr (kind.depth - 1 - b) and 1 == 1) stored[bit / 8] = (stored[bit / 8].toInt() or (0x80 shr bit % 8)).toByte()
                }
                rows.write(0)
                rows.write(stored)
            }
        }
        val extra = ArrayList<Pair<String, ByteArray>>()
        if (kind.color == 3) extra += "PLTE" to random.nextBytes(3 shl kind.depth)
        if (clear) extra += "tRNS" to if (kind.color == 3) random.nextBytes(1 shl (kind.depth - 1)) else ByteArray(2 * n) { (samples[0][it / 2] shr (8 - it % 2 * 8)).toByte() }
        return TestImages.pngOf(W, H, kind.depth, kind.color, rows.toByteArray(), extra, interlaced)
    }

    private fun pixels(b: Bitmap) = ByteArray(b.byteCount).also { b.copyPixelsToBuffer(ByteBuffer.wrap(it)) }

    private fun facts(b: Bitmap) = listOf(b.width, b.height, b.config, b.hasAlpha(), b.isPremultiplied, b.colorSpace, b.density)

    @Test
    fun everyKindGoesToItsDecoderAndLooksTheSame() {
        for (kind in kinds) for (clear in if (kind.color >= 4) listOf(false) else listOf(false, true)) for (interlaced in listOf(false, true)) {
            val name = "${kind.name}${if (clear) ", see-through" else ""}${if (interlaced) ", interlaced" else ""}"
            val page = page(kind, clear, interlaced)
            val file = temp.newFile().apply { writeBytes(page) }
            PngPages.use = PngPages.Use.NONE
            native.count = 0
            val want = Decoders.decode(page, Target.NATIVE)
            assertEquals(name, 0, native.count)
            for (use in listOf(PngPages.Use.FASTER, PngPages.Use.ALL)) {
                PngPages.use = use
                for (decode in listOf({ Decoders.decode(page, Target.NATIVE) }, { Decoders.decode(file, Target.NATIVE) })) {
                    native.count = 0
                    native.decoded = 0
                    val got = decode()
                    val taken = kind.by == By.NATIVE || kind.by == By.NATIVE_WHEN_ALL && use == PngPages.Use.ALL
                    assertEquals("$name, $use: decoded natively", if (taken) 1 else 0, native.decoded)
                    // What the header tells is left without asking native code; of every kind, it refuses 16-bit color itself.
                    assertEquals("$name, $use: opened natively", if (taken || use == PngPages.Use.ALL) 1 else 0, native.count)
                    assertEquals("$name, $use", facts(want), facts(got))
                    assertArrayEquals("$name, $use", pixels(want), pixels(got))
                }
            }
        }
    }

    /** What `png_page.c` is to do, written plainly: unfiltered rows to premultiplied RGBA. */
    private class Reference : PngKernel {
        /** Where red, green, blue and alpha are in a pixel: a PC may hold blue first, unlike a device. */
        private val places: IntArray by lazy {
            val red = ByteArray(4)
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFFFF0000.toInt()) }.copyPixelsToBuffer(ByteBuffer.wrap(red))
            if (red[0] != 0.toByte()) intArrayOf(0, 1, 2, 3) else intArrayOf(2, 1, 0, 3)
        }

        /** How often a page was opened, and decoded. */
        var count = 0
        var decoded = 0

        override fun open(png: ByteArray, mostPixels: Long): PngHead {
            count++
            val color = png[25].toInt()
            if (png[24].toInt() == 16 && (color == 2 || color == 6)) return PngHead(0, PngKernel.DEEP)
            val (w, h) = ImageHeaders.pngSize(png)!!
            return PngHead(1, PngKernel.DONE, w, h, alpha = color >= 4 || chunk(png, "tRNS") != null)
        }

        override fun decode(handle: Long, png: ByteArray, out: Bitmap, colors: ByteArray?, stop: PixelKernels.Stop): Int {
            decoded++
            val depth = png[24].toInt()
            val color = png[25].toInt()
            val n = channels(color)
            val rows = InflaterInputStream(chunk(png, "IDAT")!!.inputStream()).use { it.readBytes() }
            val palette = chunk(png, "PLTE")
            val clear = chunk(png, "tRNS")
            val pixels = ByteArray(out.byteCount)
            var at = 0
            for (pass in passes(png[28].toInt() == 1)) {
                val xs = pass.x until out.width step pass.dx
                for (y in pass.y until out.height step pass.dy) {
                    check(rows[at++].toInt() == 0) { "a filtered row" }
                    for ((i, x) in xs.withIndex()) {
                        val v = IntArray(n) { c -> sample(rows, at, (i * n + c) * depth, depth) }
                        rgba(v, color, depth, palette, clear).forEachIndexed { c, s -> pixels[y * out.rowBytes + 4 * x + places[c]] = s.toByte() }
                    }
                    at += (xs.count() * n * depth + 7) / 8
                }
            }
            out.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
            return PngKernel.DONE
        }

        override fun close(handle: Long) = Unit

        private fun sample(rows: ByteArray, at: Int, bit: Int, depth: Int): Int =
            (0 until depth).fold(0) { v, b -> v shl 1 or (rows[at + (bit + b) / 8].toInt() shr (7 - (bit + b) % 8) and 1) }

        private fun rgba(v: IntArray, color: Int, depth: Int, palette: ByteArray?, clear: ByteArray?): IntArray {
            fun eight(s: Int) = if (depth == 16) s shr 8 else s * 255 / ((1 shl depth) - 1)
            if (color == 3) {
                val a = clear?.getOrNull(v[0])?.let { it.toInt() and 0xFF } ?: 255
                return premultiplied(IntArray(3) { palette!![3 * v[0] + it].toInt() and 0xFF }, a)
            }
            val keyed = clear != null && v.indices.all { v[it] == (clear[2 * it].toInt() and 0xFF shl 8 or (clear[2 * it + 1].toInt() and 0xFF)) }
            val a = if (color >= 4) eight(v.last()) else if (keyed) 0 else 255
            return premultiplied(IntArray(3) { eight(if (v.size < 3) v[0] else v[it]) }, a)
        }

        private fun premultiplied(rgb: IntArray, a: Int): IntArray = IntArray(4) { c -> if (c == 3) a else (rgb[c] * a + 128).let { (it + (it shr 8)) shr 8 } }

        private fun chunk(png: ByteArray, type: String): ByteArray? {
            val source = ByteBuffer.wrap(png)
            var at = 8
            while (at < png.size) {
                val size = source.getInt(at)
                if (String(png, at + 4, 4, Charsets.ISO_8859_1) == type) return png.copyOfRange(at + 8, at + 8 + size)
                at += 12 + size
            }
            return null
        }
    }

    private class Pass(val x: Int, val y: Int, val dx: Int, val dy: Int)

    private companion object {
        // No multiple of 8 either way, so rows end within a byte.
        const val W = 21
        const val H = 13

        fun channels(color: Int) = when (color) {
            2 -> 3
            4 -> 2
            6 -> 4
            else -> 1
        }

        /** The passes of a page: one, or Adam7's seven. */
        fun passes(interlaced: Boolean): List<Pass> =
            if (!interlaced) listOf(Pass(0, 0, 1, 1))
            else listOf(Pass(0, 0, 8, 8), Pass(4, 0, 8, 8), Pass(0, 4, 4, 8), Pass(2, 0, 4, 4), Pass(0, 2, 2, 4), Pass(1, 0, 2, 2), Pass(0, 1, 1, 2))
    }
}
