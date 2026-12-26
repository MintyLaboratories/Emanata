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
import org.junit.Assert.assertFalse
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
    fun colorFollowsTheDrawingAndFillsKeepTheirHue() {
        val clean = art()
        for (quality in intArrayOf(50, 85)) {
            val bytes = jpeg(clean, quality)
            val page = Decoders.decode(bytes, Target())
            val out = DeJpeg.filter(page, JpegTables.parse(bytes)!!, gray = false, threads = 2)!!
            val before = chromaPsnr(clean, page)
            val after = chromaPsnr(clean, out)
            assertTrue("q$quality chroma: $before -> $after dB", after > before + CHROMA_GAIN)
            for ((name, at) in FILLS) {
                val want = hue(clean, at)
                val got = hue(out, at)
                assertEquals("q$quality $name: hue", 0.0, angle(want, got), MAX_HUE_TURN)
                assertEquals("q$quality $name: saturation", 1.0, magnitude(got) / magnitude(want), MAX_SATURATION_CHANGE)
            }
        }
    }

    @Test
    fun eachBlockStaysWithinTheStepsTheFileStored() {
        // Gray, so the output's luma is the filter's own, rounded to a byte.
        val bytes = jpeg(gray(art()), 50)
        val page = Decoders.decode(bytes, Target())
        val q = JpegTables.parse(bytes)!!
        val out = DeJpeg.filter(page, q, gray = true)!!
        val decoded = pixels(page)
        val cleaned = pixels(out)
        val a = FloatArray(64)
        val b = FloatArray(64)
        val fa = FloatArray(64)
        val fb = FloatArray(64)
        val tmp = FloatArray(64)
        var checked = 0
        var outside = 0
        var moved = 0
        for (by in 0..H - 8 step 8) for (bx in 0..W - 8 step 8) {
            var clipped = false
            for (r in 0 until 8) for (c in 0 until 8) {
                val i = (by + r) * W + bx + c
                a[r * 8 + c] = luma(decoded[i]).toFloat() - 128f
                val v = cleaned[i] and 0xFF
                if (v == 0 || v == 255) clipped = true
                b[r * 8 + c] = v - 128f
            }
            // Black or white is cut off at the byte's limits, outside the filter.
            if (clipped) continue
            DeJpeg.fdct(a, fa, tmp)
            DeJpeg.fdct(b, fb, tmp)
            for (k in 0 until 64) {
                val s = q.luma[k]
                val m = Math.round(fa[k] / s) * s
                checked++
                if (kotlin.math.abs(fb[k] - m) > 0.5f * s + ROUNDING) outside++
                if (kotlin.math.abs(fb[k] - fa[k]) > 1f) moved++
            }
        }
        assertTrue("blocks checked: $checked", checked >= 64 * 100)
        assertTrue("coefficients changed: $moved", moved >= checked / 20)
        assertEquals("coefficients outside their step", 0, outside)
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
    fun aFileOfFineStepsIsToldFromItsTableAlone() {
        val clean = art()
        for ((quality, cleans) in listOf(50 to true, 90 to true, 97 to false)) {
            val bytes = jpeg(clean, quality)
            val q = JpegTables.parse(bytes)!!
            assertEquals("q$quality", cleans, DeJpeg.cleans(q.luma))
            assertEquals("q$quality", cleans, DeJpeg.filter(Decoders.decode(bytes, Target()), q, gray = false) != null)
        }
        // The mean of the four lowest-frequency steps: 2 is enough, whatever the others are.
        val q = FloatArray(64) { 99f }
        for ((i, s) in listOf(0 to 1f, 1 to 2f, 8 to 2f, 9 to 3f)) q[i] = s
        assertTrue(DeJpeg.cleans(q))
        q[9] = 2f
        assertFalse(DeJpeg.cleans(q))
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
    fun matchesTheReferenceImplementation() {
        // Written by tools/dejpeg/fixtures.py: a generated page, its decode and the numpy reference's output.
        fun fixture(name: String): ByteArray = javaClass.getResourceAsStream("/dejpeg/$name")!!.use { it.readBytes() }
        val tables = JpegTables.parse(fixture("page-q50.jpg"))!!
        val decoded = Decoders.decode(fixture("page-q50-decoded.png"), Target())
        val reference = Decoders.decode(fixture("page-q50-reference.png"), Target())
        val out = DeJpeg.filter(decoded, tables, gray = false, threads = 2)!!
        assertTrue("luma ${psnr(reference, out)} dB", psnr(reference, out) >= PARITY_LUMA)
        assertTrue("chroma ${chromaPsnr(reference, out)} dB", chromaPsnr(reference, out) >= PARITY_CHROMA)
        assertTrue("the reference differs from its input", psnr(decoded, reference) < PARITY_LUMA - 10)
    }

    @Test
    fun eachShippedVariantMatchesTheReferenceImplementation() {
        // Written by tools/dejpeg/fixtures.py, one reference per variant.
        fun fixture(name: String): ByteArray = javaClass.getResourceAsStream("/dejpeg/$name")!!.use { it.readBytes() }
        val tables = JpegTables.parse(fixture("page-q50.jpg"))!!
        val decoded = Decoders.decode(fixture("page-q50-decoded.png"), Target())
        val keep = Decoders.decode(fixture("page-q50-reference.png"), Target())
        for ((variant, name) in listOf(DeJpeg.Variant.HALF to "half", DeJpeg.Variant.MANGA to "manga", DeJpeg.Variant.SMOOTH to "smooth")) {
            val reference = Decoders.decode(fixture("page-q50-$name.png"), Target())
            val out = DeJpeg.filter(decoded, tables, gray = false, threads = 2, variant = variant)!!
            assertTrue("$name luma ${psnr(reference, out)} dB", psnr(reference, out) >= PARITY_LUMA)
            assertTrue("$name chroma ${chromaPsnr(reference, out)} dB", chromaPsnr(reference, out) >= PARITY_CHROMA)
            assertTrue("$name differs from the default variant", psnr(keep, reference) < PARITY_LUMA && psnr(reference, out) > psnr(keep, out))
        }
    }

    @Test
    fun aJpegXlsOwnPixelsAreCleanedAsItsJpegsAre() {
        // libjxl's decode of the same page as a JPEG XL holding the JPEG: near its pixels, not the same.
        fun fixture(name: String): ByteArray = javaClass.getResourceAsStream("/dejpeg/$name")!!.use { it.readBytes() }
        val tables = JpegTables.parse(fixture("page-q50.jpg"))!!
        val jpeg = Decoders.decode(fixture("page-q50-decoded.png"), Target())
        val jxl = Decoders.decode(fixture("page-q50-jxl-decoded.png"), Target())
        assertTrue("other pixels", !pixels(jpeg).contentEquals(pixels(jxl)))
        assertNotNull("the grid is found", DeJpeg.grid(jxl, tables.luma))
        for (variant in listOf(DeJpeg.Variant.HALF, DeJpeg.Variant.MANGA, DeJpeg.Variant.SMOOTH)) {
            val fromJpeg = DeJpeg.filter(jpeg, tables, gray = false, threads = 2, variant = variant)!!
            val fromJxl = DeJpeg.filter(jxl, tables, gray = false, threads = 2, variant = variant)!!
            val apart = psnr(fromJpeg, fromJxl)
            val moved = psnr(jpeg, fromJpeg)
            assertTrue("$variant: $apart dB apart, the filter moves it by $moved dB", apart > moved + CLOSER)
        }
    }

    @Test
    fun aScreentonePageIsCleanedHoweverSmallItsUnclippedPart() {
        // Dots from black to white, clipped by the decoder, but for a soft gray patch: a small one alone tells too little.
        for (side in 24..160 step 8) {
            val page = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            val colors = IntArray(256 * 256) { i ->
                val x = i % 256
                val y = i / 256
                val v = if (x < side && y < side) (128 + 9 * kotlin.math.sin(x * 0.9) + 9 * cos(y * 1.1 + x * 0.3)).toInt()
                else if ((x % 7 - 3) * (x % 7 - 3) + (y % 7 - 3) * (y % 7 - 3) <= 4) 0 else 255
                Color.rgb(v, v, v)
            }
            page.setPixels(colors, 0, 256, 0, 0, 256, 256)
            val bytes = jpeg(page, 75)
            val grid = DeJpeg.grid(Decoders.decode(bytes, Target()), JpegTables.parse(bytes)!!.luma)
            assertNotNull("patch of $side px", grid)
            assertEquals("patch of $side px", 0 to 0, grid!!.y to grid.x)
        }
    }

    @Test
    fun theStretchTakes246ToWhiteAndKeepsBlack() {
        assertEquals(255, DeJpeg.stretched(246))
        assertEquals(255, DeJpeg.stretched(255))
        assertEquals(0, DeJpeg.stretched(0))
        // 123 x 255 / 246 = 127.5: halves round up.
        assertEquals(128, DeJpeg.stretched(123))
        for (v in 0..255) assertEquals(minOf(255, kotlin.math.floor(v * 255.0 / 246 + 0.5).toInt()), DeJpeg.stretched(v))
    }

    @Test
    fun mangaIsQuickWithTheStretch() {
        val bytes = jpeg(art(), 50)
        val page = Decoders.decode(bytes, Target())
        val q = JpegTables.parse(bytes)!!
        val quick = pixels(DeJpeg.filter(page, q, gray = false, variant = DeJpeg.Variant.HALF)!!)
        val manga = pixels(DeJpeg.filter(page, q, gray = false, variant = DeJpeg.Variant.MANGA)!!)
        val stretched = IntArray(quick.size) { i ->
            val p = quick[i]
            (p and 0xFF000000.toInt()) or (DeJpeg.stretched((p shr 16) and 0xFF) shl 16) or (DeJpeg.stretched((p shr 8) and 0xFF) shl 8) or DeJpeg.stretched(p and 0xFF)
        }
        assertArrayEquals(stretched, manga)
        assertTrue("the stretch changed something", !quick.contentEquals(manga))
    }

    @Test
    fun smoothSmoothsGrainTheOthersKeep() {
        val bytes = jpeg(grain(), 50)
        val page = Decoders.decode(bytes, Target())
        val q = JpegTables.parse(bytes)!!
        val field = intArrayOf(12, 12, W / 2 - 12, H - 12)
        fun kept(v: DeJpeg.Variant) = detail(DeJpeg.filter(page, q, gray = false, variant = v)!!, field) / detail(page, field)
        val smooth = kept(DeJpeg.Variant.SMOOTH)
        val half = kept(DeJpeg.Variant.HALF)
        val keep = kept(DeJpeg.Variant.KEEP)
        assertTrue("smooth $smooth < half $half < keep $keep", smooth < half && half < keep)
    }

    @Test
    fun keepsGrainAwayFromInkAndStillCleansBesideIt() {
        val clean = grain()
        val bytes = jpeg(clean, 50)
        val page = Decoders.decode(bytes, Target())
        val out = DeJpeg.filter(page, JpegTables.parse(bytes)!!, gray = false, threads = 2)!!
        // Grain: the left half, away from its border.
        val field = intArrayOf(12, 12, W / 2 - 12, H - 12)
        val kept = detail(out, field) / detail(page, field)
        assertTrue("grain kept: $kept", kept >= MIN_GRAIN_KEPT)
        // Ink on a plain ground: the right half.
        val right = W / 2 + 8
        val inkClean = Bitmap.createBitmap(clean, right, 0, W - right, H)
        val before = psnr(inkClean, Bitmap.createBitmap(page, right, 0, W - right, H))
        val after = psnr(inkClean, Bitmap.createBitmap(out, right, 0, W - right, H))
        assertTrue("beside ink: $before -> $after dB", after > before + MIN_GAIN)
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

        /** Grain (2 x 2 cells of random yellows) on the left half; ink strokes on a plain pale ground on the right. */
        fun grain(): Bitmap {
            val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            val r = Random(886)
            val px = IntArray(W * H)
            val cells = Array(H / 2 + 1) { IntArray(W / 2 + 1) { r.nextInt(-40, 41) } }
            for (y in 0 until H) for (x in 0 until W) {
                px[y * W + x] = if (x < W / 2) {
                    val d = cells[y / 2][x / 2]
                    Color.rgb((215 + d).coerceIn(0, 255), (200 + d).coerceIn(0, 255), (120 + d / 2).coerceIn(0, 255))
                } else Color.rgb(236, 226, 240)
            }
            b.setPixels(px, 0, W, 0, 0, W, H)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(20, 20, 24)
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            val c = Canvas(b)
            for (i in 0 until 5) c.drawLine(W * 0.56f + i * 18, H * 0.1f, W * 0.62f + i * 14, H * 0.9f, ink)
            c.drawCircle(W * 0.8f, H * 0.5f, H * 0.25f, ink)
            return b
        }

        /** RMS of the luma of [b] less its 3 x 3 mean, over [box] (left, top, right, bottom). */
        fun detail(b: Bitmap, box: IntArray): Double {
            val p = pixels(b)
            var se = 0.0
            var n = 0
            for (y in box[1] until box[3]) for (x in box[0] until box[2]) {
                var m = 0.0
                for (dy in -1..1) for (dx in -1..1) m += luma(p[(y + dy) * b.width + x + dx]) / 9
                val d = luma(p[y * b.width + x]) - m
                se += d * d
                n++
            }
            return sqrt(se / n)
        }

        /** Least luma PSNR against the reference implementation's output, in dB. */
        const val PARITY_LUMA = 50.0

        /** Two decodes of one JPEG, cleaned, are nearer each other than the filter moves either, by this many dB at least. */
        private const val CLOSER = 6.0

        /** Least chroma PSNR against the reference implementation's output, in dB. */
        const val PARITY_CHROMA = 45.0

        /** Least share of grain detail (luma less its 3 x 3 mean) kept away from ink. */
        const val MIN_GRAIN_KEPT = 0.9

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

        /** Least gain in chroma PSNR (Cb and Cr), in dB: 1.1 and 1.4 on the test page at q50 and q85. */
        const val CHROMA_GAIN = 0.5

        /** Most a fill's hue may turn, in degrees. */
        const val MAX_HUE_TURN = 8.0

        /** Most a fill's saturation may change, as a share. */
        const val MAX_SATURATION_CHANGE = 0.15

        /** Most a coefficient strays past its step from rounding the output to bytes. */
        const val ROUNDING = 1.5f

        /** Inside [art]'s red and green fills, away from its lines. */
        val FILLS = listOf(
            "red" to intArrayOf((W * 0.75).toInt(), (H * 0.3).toInt()),
            "green" to intArrayOf((W * 0.8).toInt(), (H * 0.75).toInt())
        )

        /** JFIF Cb and Cr of [p], less 128. */
        private fun chroma(p: Int): DoubleArray {
            val r = ((p shr 16) and 0xFF).toDouble()
            val g = ((p shr 8) and 0xFF).toDouble()
            val b = (p and 0xFF).toDouble()
            return doubleArrayOf(-0.168736 * r - 0.331264 * g + 0.5 * b, 0.5 * r - 0.418688 * g - 0.081312 * b)
        }

        /** PSNR of Cb and Cr together of [b] against [ref], in dB. */
        fun chromaPsnr(ref: Bitmap, b: Bitmap): Double {
            val p = pixels(ref)
            val q = pixels(b)
            var se = 0.0
            for (i in p.indices) {
                val x = chroma(p[i])
                val y = chroma(q[i])
                se += (x[0] - y[0]) * (x[0] - y[0]) + (x[1] - y[1]) * (x[1] - y[1])
            }
            return 10 * log10(255.0 * 255.0 / (se / (2 * p.size)))
        }

        /** Mean Cb and Cr (less 128) of the 9 x 9 pixels of [b] around [at] (x, y). */
        fun hue(b: Bitmap, at: IntArray): DoubleArray {
            val m = DoubleArray(2)
            for (dy in -4..4) for (dx in -4..4) {
                val c = chroma(b.getPixel(at[0] + dx, at[1] + dy))
                m[0] += c[0] / 81
                m[1] += c[1] / 81
            }
            return m
        }

        fun magnitude(c: DoubleArray): Double = sqrt(c[0] * c[0] + c[1] * c[1])

        /** The angle between chroma [a] and [b], in degrees. */
        fun angle(a: DoubleArray, b: DoubleArray): Double {
            val d = Math.toDegrees(kotlin.math.atan2(b[1], b[0]) - kotlin.math.atan2(a[1], a[0]))
            return ((d + 540) % 360) - 180
        }
    }
}
