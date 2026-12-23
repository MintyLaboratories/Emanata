package minty.emanata.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** Background images made into the bitmap the screen shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundRendererTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var images: BackgroundImages
    private lateinit var renderer: BackgroundRenderer
    private lateinit var quarters: BackgroundImage

    @Before
    fun setUp() {
        images = BackgroundImages(folder.root)
        renderer = BackgroundRenderer(images, 1.0)
        // Red, green, blue and yellow quarters, 80 x 40.
        val b = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { i, c ->
            val x = i % 2 * 40f
            val y = i / 2 * 20f
            canvas.drawRect(x, y, x + 40, y + 20, Paint().apply { color = c })
        }
        val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        quarters = BackgroundImage.File(images.keep(png)!!)
    }

    /** The name of the quarter nearest to [b]'s color at ([x], [y]); "none" where it is clear. */
    private fun at(b: Bitmap, x: Int, y: Int): String {
        val c = b.getPixel(x, y)
        if (Color.alpha(c) < 128) return "none"
        return listOf("red" to Color.RED, "green" to Color.GREEN, "blue" to Color.BLUE, "yellow" to Color.YELLOW).minBy { (_, q) ->
            val r = Color.red(c) - Color.red(q)
            val g = Color.green(c) - Color.green(q)
            val u = Color.blue(c) - Color.blue(q)
            r * r + g * g + u * u
        }.first
    }

    /** The quarters at the corners of a 160 x 160 screen, 10 pixels in: top left, top right, bottom left, bottom right. */
    private fun corners(b: ThemeBackground, w: Int = 160, h: Int = 160): List<String> = renderer.render(b, false, w, h)!!.let { out ->
        assertEquals(w to h, out.width to out.height)
        listOf(at(out, 10, 10), at(out, w - 10, 10), at(out, 10, h - 10), at(out, w - 10, h - 10))
    }

    @Test
    fun fillCoversTheScreenAndFitLeavesTheRestClear() {
        assertEquals(listOf("red", "green", "blue", "yellow"), corners(ThemeBackground(quarters)))
        // Kept to its left edge, only the left quarters show.
        assertEquals(listOf("red", "red", "blue", "blue"), corners(ThemeBackground(quarters, anchor = BackgroundAnchor.LEFT)))
        assertEquals(listOf("none", "none", "none", "none"), corners(ThemeBackground(quarters, fit = BackgroundFit.FIT)))
        assertEquals(listOf("red", "green", "none", "none"), corners(ThemeBackground(quarters, fit = BackgroundFit.FIT, anchor = BackgroundAnchor.TOP)))
        assertEquals(listOf("none", "none", "none", "yellow"), corners(ThemeBackground(quarters, fit = BackgroundFit.ORIGINAL, anchor = BackgroundAnchor.BOTTOM_RIGHT)))
    }

    @Test
    fun tilesRepeatFromTheAnchor() {
        val b = renderer.render(ThemeBackground(quarters, fit = BackgroundFit.TILE, anchor = BackgroundAnchor.TOP_LEFT), false, 200, 100)!!
        for (y in listOf(0, 40, 80)) for (x in listOf(0, 80, 160)) assertEquals("red", at(b, x + 10, y + 10))
        assertEquals("green", at(b, 50, 10))
        assertEquals("yellow", at(b, 130, 70))
    }

    @Test
    fun turningTurnsThePicture() {
        assertEquals(listOf("yellow", "blue", "green", "red"), corners(ThemeBackground(quarters, adjust = BackgroundAdjust(angle = 180.0))))
        // A quarter turn clockwise, enlarged to cover the screen again.
        assertEquals(listOf("blue", "red", "yellow", "green"), corners(ThemeBackground(quarters, adjust = BackgroundAdjust(angle = 90.0))))
    }

    @Test
    fun zoomedFarInItStaysWithinMemoryAndShowsThatPart() {
        val zoomed = ThemeBackground(quarters, adjust = BackgroundAdjust(dx = 1.5, dy = 1.5, scale = 10.0))
        assertEquals(listOf("red", "red", "red", "red"), corners(zoomed))
        // Moved off the screen, nothing is left to draw.
        val gone = ThemeBackground(quarters, fit = BackgroundFit.ORIGINAL, adjust = BackgroundAdjust(dx = 1.5))
        assertEquals(listOf("none", "none", "none", "none"), corners(gone))
    }

    @Test
    fun aHeldPieceShowsWhatTheRenderingWill() {
        val b = ThemeBackground(quarters, adjust = BackgroundAdjust(0.1, -0.1, 1.3, 90.0))
        val piece = renderer.piece(quarters, false)!!
        assertEquals(80 to 40, piece.width to piece.height)
        val out = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        val place = BackgroundPlacement.of(b, 80.0, 40.0, 160, 160, 1.0)
        BackgroundRenderer.draw(Canvas(out), piece.bitmap, 80, 40, place, false, 160, 160, Paint())
        assertEquals(corners(b), listOf(at(out, 10, 10), at(out, 150, 10), at(out, 10, 150), at(out, 150, 150)))
    }

    @Test
    fun aMissingOrDamagedCopyShowsNothing() {
        val gone = BackgroundImage.File("0".repeat(32))
        assertNull(renderer.render(ThemeBackground(gone), false, 100, 100))
        assertNull(renderer.piece(gone, false))
        folder.root.resolve("1".repeat(32) + ".webp").writeText("RIFF????WEBPVP8 not a picture")
        assertNull(renderer.render(ThemeBackground(BackgroundImage.File("1".repeat(32))), false, 100, 100))
    }

    @Test
    fun everyDrawingDrawsInBothModes() {
        for (art in BackgroundArt.entries) for (dark in listOf(false, true)) for ((w, h) in listOf(300 to 200, 200 to 300)) {
            val b = renderer.render(ThemeBackground(BackgroundImage.Art(art)), dark, w, h)
            assertNotNull("$art", b)
            val pixels = IntArray(w * h).also { b!!.getPixels(it, 0, w, 0, 0, w, h) }
            val drawn = pixels.count { Color.alpha(it) > 0 } / pixels.size.toDouble()
            assertTrue("$art covers $drawn", drawn in 0.01..0.95)
        }
        assertFalse(BackgroundArt.entries.map { it.id }.toSet().size < BackgroundArt.entries.size)
    }

    @Test
    fun speedLinesTakeTheModesInk() {
        fun line(dark: Boolean): Int {
            val b = renderer.render(ThemeBackground(BackgroundImage.Art(BackgroundArt.INK)), dark, 200, 400)!!
            val pixels = IntArray(200 * 400).also { b.getPixels(it, 0, 200, 0, 0, 200, 400) }
            return pixels.first { Color.alpha(it) == 255 } and 0xFFFFFF
        }
        assertEquals(0x1A1A1A, line(dark = false))
        assertEquals(0xE6E6E6, line(dark = true))
    }
}
