package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import minty.emanata.reader.Decoders
import minty.emanata.reader.Target
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.random.Random

/** The light de-JPEG filter on JPEGs the test makes: tables read from the file, the grid found in the pixels, the page cleaner after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeJpegTest {

    @Test
    fun readsTheLumaTableInNaturalOrderAndTheChromaSubsampling() {
        val t = JpegTables.parse(jpeg(art(), 50))!!
        assertArrayEquals(IJG_LUMA, t.luma, 0f)
        assertEquals(3, t.components)
        assertTrue(t.subsampled)
        assertEquals(W, t.width)
        assertEquals(H, t.height)
        val gray = JpegTables.parse(java.util.Base64.getDecoder().decode(DecodedGrayPagesTest.GRAY_JPEG))!!
        assertEquals(1, gray.components)
        assertEquals(24, gray.width)
        assertEquals(16, gray.height)
    }

    @Test
    fun noTablesForOtherFilesOrABrokenHeader() {
        val png = ByteArrayOutputStream().also { art().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        assertNull(JpegTables.parse(png))
        val j = jpeg(art(), 50)
        assertNull("cut before its first scan", JpegTables.parse(j.copyOf(200)))
        assertNull(JpegTables.parse(ByteArray(0)))
    }

    @Test
    fun theDctIsJpegsAndItsInverseUndoesIt() {
        val r = Random(3)
        val x = FloatArray(64) { r.nextFloat() * 255 - 128 }
        val f = FloatArray(64)
        val tmp = FloatArray(64)
        DeJpeg.fdct(x, f, tmp)
        fun a(u: Int) = if (u == 0) sqrt(1.0 / 8) else 0.5
        for (u in 0 until 8) for (v in 0 until 8) {
            var s = 0.0
            for (y in 0 until 8) for (n in 0 until 8) s += a(u) * a(v) * cos((2 * y + 1) * u * PI / 16) * cos((2 * n + 1) * v * PI / 16) * x[y * 8 + n]
            assertEquals("($u, $v)", s, f[u * 8 + v].toDouble(), 1e-2)
        }
        val back = FloatArray(64)
        DeJpeg.idct(f, back, tmp)
        assertArrayEquals(x, back, 1e-2f)
        val flat = FloatArray(64).also { it[0] = 80f }
        DeJpeg.idct(flat, back, tmp)
        assertArrayEquals(FloatArray(64) { 10f }, back, 1e-4f)
    }

    @Test
    fun cleansAPageAtEachQuality() {
        val clean = art()
        for (quality in intArrayOf(50, 70, 85)) {
            val bytes = jpeg(clean, quality)
            val page = Decoders.decode(bytes, Target())
            val out = DeJpeg.filter(page, JpegTables.parse(bytes)!!, gray = false, threads = 2)!!
            val before = psnr(clean, page)
            val after = psnr(clean, out)
            assertTrue("q$quality: $before -> $after dB", after > before + MIN_GAIN)
        }
    }

    @Test
    fun findsTheGridOfACroppedPageAndCleansIt() {
        val clean = art()
        val bytes = jpeg(clean, 50)
        val page = Decoders.decode(bytes, Target())
        val crop = Bitmap.createBitmap(page, 3, 5, W - 10, H - 9)
        val q = JpegTables.parse(bytes)!!
        val grid = DeJpeg.grid(crop, q.luma)!!
        assertEquals(3, grid.y)
        assertEquals(5, grid.x)
        val out = DeJpeg.filter(crop, q, gray = false)!!
        val cleanCrop = Bitmap.createBitmap(clean, 3, 5, W - 10, H - 9)
        assertTrue(psnr(cleanCrop, out) > psnr(cleanCrop, crop) + MIN_GAIN)
    }

    @Test
    fun findsTheGridOfAPageTurnedAQuarterWithTheTableTurned() {
        val clean = art()
        val bytes = jpeg(clean, 50)
        val q = JpegTables.parse(bytes)!!
        val turn = Matrix().apply { postRotate(90f) }
        val page = Decoders.decode(bytes, Target()).let { Bitmap.createBitmap(it, 0, 0, it.width, it.height, turn, false) }
        val grid = DeJpeg.grid(page, q.luma)!!
        assertEquals(q.luma[1], grid.q[8], 0f)
        assertEquals(q.luma[8], grid.q[1], 0f)
        val cleanTurned = Bitmap.createBitmap(clean, 0, 0, W, H, turn, false)
        assertTrue(psnr(cleanTurned, DeJpeg.filter(page, q, gray = false)!!) > psnr(cleanTurned, page) + MIN_GAIN)
    }

    @Test
    fun leavesAPageNotAtItsFileSizeOrOfAnotherFileAlone() {
        val clean = art()
        val bytes = jpeg(clean, 50)
        val q = JpegTables.parse(bytes)!!
        val reduced = Decoders.decode(bytes, Target(W * 3 / 4, 0))
        assertNull(DeJpeg.filter(reduced, q, gray = false))
        val enlarged = Decoders.decode(bytes, Target(W * 3 / 2, 0))
        assertNull(DeJpeg.filter(enlarged, q, gray = false))
        assertNull("the clean drawing itself", DeJpeg.filter(clean, q, gray = false))
    }

    @Test
    fun aGrayPageStaysGrayAndIsCleaned() {
        val clean = gray(art())
        val bytes = jpeg(clean, 50)
        val page = Decoders.decode(bytes, Target())
        val out = DeJpeg.filter(page, JpegTables.parse(bytes)!!, gray = true)!!
        assertEquals(0, GrayPages.spread(out))
        assertTrue(psnr(clean, out) > psnr(clean, page) + MIN_GAIN)
    }

    @Test
    fun cleansBlackInkOnWhitePaperClippedAtBothEnds() {
        val clean = ink()
        for (quality in intArrayOf(50, 70, 85)) {
            val bytes = jpeg(clean, quality)
            val page = Decoders.decode(bytes, Target())
            val out = DeJpeg.filter(page, JpegTables.parse(bytes)!!, gray = GrayPages.isGray(page), threads = 2)
            assertNotNull("q$quality: grid found", out)
            val before = psnr(clean, page)
            val after = psnr(clean, out!!)
            assertTrue("q$quality: $before -> $after dB", after > before + MIN_GAIN)
        }
    }

    @Test
    fun theSameOnOneThreadAsOnMany() {
        val bytes = jpeg(tall(), 70)
        val page = Decoders.decode(bytes, Target())
        val q = JpegTables.parse(bytes)!!
        assertArrayEquals(pixels(DeJpeg.filter(page, q, gray = false, threads = 1)!!), pixels(DeJpeg.filter(page, q, gray = false, threads = 3)!!))
    }

    companion object {
        const val W = 203
        const val H = 157

        /** Least gain in luma PSNR, in dB: the PC trials gained 0.9 to 1.7 dB on line art. */
        const val MIN_GAIN = 0.4

        /** The IJG example luma table (quality 50), natural order. */
        val IJG_LUMA = floatArrayOf(
            16f, 11f, 10f, 16f, 24f, 40f, 51f, 61f,
            12f, 12f, 14f, 19f, 26f, 58f, 60f, 55f,
            14f, 13f, 16f, 24f, 40f, 57f, 69f, 56f,
            14f, 17f, 22f, 29f, 51f, 87f, 80f, 62f,
            18f, 22f, 37f, 56f, 68f, 109f, 103f, 77f,
            24f, 35f, 55f, 64f, 81f, 104f, 113f, 92f,
            49f, 64f, 78f, 87f, 103f, 121f, 120f, 101f,
            72f, 92f, 95f, 98f, 112f, 100f, 103f, 99f
        )

        /** Line art as comics draw it: ink lines and lettering over flat fills and a soft gradient on white. */
        fun art(w: Int = W, h: Int = H): Bitmap {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(Color.WHITE)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            fill.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), Color.rgb(250, 214, 165), Color.rgb(120, 170, 220), Shader.TileMode.CLAMP)
            c.drawRect(w * 0.05f, h * 0.55f, w * 0.6f, h * 0.95f, fill)
            fill.shader = null
            fill.color = Color.rgb(222, 60, 60)
            c.drawCircle(w * 0.75f, h * 0.3f, h * 0.2f, fill)
            fill.color = Color.rgb(70, 140, 90)
            c.drawRect(w * 0.65f, h * 0.6f, w * 0.95f, h * 0.9f, fill)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(20, 20, 24)
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            c.drawCircle(w * 0.75f, h * 0.3f, h * 0.2f, ink)
            c.drawRect(w * 0.65f, h * 0.6f, w * 0.95f, h * 0.9f, ink)
            val path = Path().apply {
                moveTo(w * 0.05f, h * 0.1f)
                cubicTo(w * 0.3f, h * 0.0f, w * 0.2f, h * 0.5f, w * 0.55f, h * 0.45f)
            }
            c.drawPath(path, ink)
            ink.strokeWidth = 1.2f
            for (i in 0 until 6) c.drawLine(w * 0.08f + i * 6, h * 0.6f, w * 0.3f + i * 9, h * 0.9f, ink)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = h * 0.09f
            }
            c.drawText("WHAT A NIGHT!", w * 0.06f, h * 0.35f, text)
            return b
        }

        /** Manga-like ink: pure black lines, lettering and a dot screen on pure white. */
        fun ink(w: Int = W, h: Int = H): Bitmap {
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(Color.WHITE)
            val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
            var y = h * 0.55f
            while (y < h * 0.95f) {
                var x = w * 0.5f
                while (x < w * 0.95f) {
                    c.drawCircle(x, y, 1.3f, dots)
                    x += 5f
                }
                y += 5f
            }
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            c.drawCircle(w * 0.3f, h * 0.35f, h * 0.22f, ink)
            c.drawLine(w * 0.05f, h * 0.95f, w * 0.45f, h * 0.55f, ink)
            val path = Path().apply {
                moveTo(w * 0.55f, h * 0.1f)
                cubicTo(w * 0.9f, h * 0.0f, w * 0.6f, h * 0.4f, w * 0.95f, h * 0.45f)
            }
            c.drawPath(path, ink)
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = h * 0.1f
            }
            c.drawText("DON'T!", w * 0.15f, h * 0.38f, text)
            return b
        }

        /** [art] tall enough for several strips. */
        fun tall(): Bitmap = art(97, DeJpeg.STRIP * 2 + 41)

        fun gray(b: Bitmap): Bitmap {
            val px = pixels(b)
            for (i in px.indices) px[i] = GrayPages.luma(px[i])
            return Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, b.width, 0, 0, b.width, b.height) }
        }

        fun jpeg(b: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

        fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

        /** Luma PSNR of [b] against [ref], in dB. */
        fun psnr(ref: Bitmap, b: Bitmap): Double {
            val p = pixels(ref)
            val q = pixels(b)
            var se = 0.0
            for (i in p.indices) {
                val d = luma(p[i]) - luma(q[i])
                se += d * d
            }
            return 10 * log10(255.0 * 255.0 / (se / p.size))
        }

        private fun luma(p: Int): Double = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
    }
}
