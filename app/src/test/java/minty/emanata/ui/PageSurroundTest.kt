package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import minty.emanata.reader.Adjustments
import minty.emanata.reader.Filters
import minty.emanata.reader.Look
import minty.emanata.reader.Oklab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** "Page colors": the colors taken from a page's edges and where the gradient between them is drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageSurroundTest {

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private val red = Color.rgb(200, 40, 30)
    private val blue = Color.rgb(20, 60, 190)
    private val green = Color.rgb(30, 150, 60)

    /** A [w] x [h] page of [middle], its parts painted over it in turn. */
    private fun page(w: Int, h: Int, middle: Int, vararg parts: Pair<Rect, Int>): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(middle)
            val pixels = IntArray(w * h).also { getPixels(it, 0, w, 0, 0, w, h) }
            for ((r, c) in parts) for (y in r.top until r.bottom) for (x in r.left until r.right) pixels[y * w + x] = c
            setPixels(pixels, 0, w, 0, 0, w, h)
        }

    private fun assertNear(what: String, expected: Int, actual: Int, off: Int = 2) {
        val d = listOf(16, 8, 0).maxOf { abs((expected shr it and 0xFF) - (actual shr it and 0xFF)) }
        assertTrue("$what: expected ${Integer.toHexString(expected)}, was ${Integer.toHexString(actual)}", d <= off)
    }

    private fun rgb(lab: FloatArray): Int = Oklab.toSrgb(lab[0], lab[1], lab[2]).let { Color.rgb(it[0], it[1], it[2]) }

    private fun image(bitmap: Bitmap?) = ZoomImageView(context).apply { if (bitmap != null) setImageBitmap(bitmap) }

    private fun View.lay(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    /** One page alone in a [w] x [h] item, its surround set. */
    private fun single(page: Bitmap, w: Int, h: Int, pad: Int = 0): Pair<FrameLayout, PageSurround> {
        val image = image(page)
        val item = FrameLayout(context).apply {
            setPadding(pad, pad, pad, pad)
            addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        val surround = PageSurround(item, listOf(image), joined = false).also { item.background = it }
        item.lay(w, h)
        surround.show(listOf(PageSurround.sample(page)), Look.NONE)
        return item to surround
    }

    private fun drawn(surround: PageSurround, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { surround.draw(Canvas(it)) }

    @Test
    fun aPlainPageGivesItsOwnColorOnEverySide() {
        val e = PageSurround.sample(page(120, 180, red))
        for ((side, lab) in listOf("left" to e.left, "top" to e.top, "right" to e.right, "bottom" to e.bottom)) assertNear(side, red, rgb(lab))
    }

    @Test
    fun eachEdgeGivesItsOwnColorWhateverTheMiddleHolds() {
        val e = PageSurround.sample(page(200, 300, green, Rect(0, 0, 100, 300) to red, Rect(100, 0, 200, 300) to blue, Rect(20, 20, 180, 280) to green))
        assertNear("left", red, rgb(e.left))
        assertNear("right", blue, rgb(e.right))
    }

    @Test
    fun extremeShapesAndSeeThroughPagesAreSampled() {
        for ((w, h) in listOf(1 to 1, 1 to 5000, 5000 to 1, 3 to 2)) assertNear("$w x $h", blue, rgb(PageSurround.sample(page(w, h, blue)).left))
        assertNear("see-through counts as over black", Color.BLACK, rgb(PageSurround.sample(page(40, 60, Color.TRANSPARENT)).top))
    }

    @Test
    fun aNarrowPageFillsItsSidesWithAGradientAcross() {
        val (_, surround) = single(page(200, 300, green, Rect(0, 0, 100, 300) to red, Rect(100, 0, 200, 300) to blue), 600, 300)
        val out = drawn(surround, 600, 300)
        assertNear("left end", red, out.getPixel(0, 150), 4)
        assertNear("right end", blue, out.getPixel(599, 150), 4)
        assertEquals("nothing under the page", 0, out.getPixel(300, 150))
        assertEquals(true, surround.drawn()!!.third)
        // The page takes x 200 to 400: filled up to it.
        assertTrue(Color.alpha(out.getPixel(199, 5)) == 255 && Color.alpha(out.getPixel(400, 295)) == 255)
        // Soft: the color moves along the bar.
        assertTrue(out.getPixel(0, 150) != out.getPixel(190, 150))
    }

    @Test
    fun aWidePageFillsAboveAndBelowWithAGradientDown() {
        val (_, surround) = single(page(400, 100, green, Rect(0, 0, 400, 50) to red, Rect(0, 50, 400, 100) to blue), 400, 600)
        val out = drawn(surround, 400, 600)
        assertNear("top", red, out.getPixel(200, 0), 4)
        assertNear("bottom", blue, out.getPixel(200, 599), 4)
        assertEquals(0, out.getPixel(200, 300))
        assertEquals(false, surround.drawn()!!.third)
    }

    @Test
    fun aPageFillingTheItemDrawsNothing() {
        // The second is a pixel short of the item's shape, a rounding of its size.
        for (p in listOf(page(200, 300, red), page(199, 300, red))) {
            val (_, surround) = single(p, 200, 300)
            assertEquals(emptyList<Any>(), surround.parts())
            assertNull(surround.drawn())
        }
        // A page gap around it is filled.
        val (_, gap) = single(page(200, 300, red), 200, 300, pad = 12)
        assertNear("the gap", red, drawn(gap, 200, 300).getPixel(3, 3))
    }

    @Test
    fun everyPixelBesideAPageIsFilledUpToTheEdges() {
        // Room at the sides, above and below, a fraction of a pixel of it on the other axis, and all around.
        for ((w, h) in listOf(600 to 300, 300 to 600, 301 to 600, 601 to 301)) for ((pw, ph) in listOf(200 to 300, 199 to 301)) for (pad in listOf(0, 7)) {
            for (fit in listOf(ZoomImageView.FitMode.SCREEN, ZoomImageView.FitMode.WIDTH, ZoomImageView.FitMode.HEIGHT)) {
                val (item, surround) = single(page(pw, ph, red), w, h, pad)
                val image = item.getChildAt(0) as ZoomImageView
                image.setFitMode(fit)
                val shown = RectF().also { assertTrue(image.fittedRect(it)) }.apply { offset(pad.toFloat(), pad.toFloat()) }
                val out = drawn(surround, w, h)
                val bare = (0 until w * h).filter { val (x, y) = it % w to it / w; Color.alpha(out.getPixel(x, y)) != 255 }
                    // Under the page, or a sliver of a pixel its size was rounded by.
                    .filterNot { (it % w + 0.5f) in shown.left - 0.5f..shown.right + 0.5f && (it / w + 0.5f) in shown.top - 0.5f..shown.bottom + 0.5f }
                assertEquals("$pw x $ph in $w x $h, gap $pad, $fit: not filled", emptyList<String>(), bare.take(5).map { "${it % w}, ${it / w}" })
            }
        }
    }

    @Test
    fun aZoomedFitShowsNoRoomWhereThePageIsLarger() {
        val (item, surround) = single(page(200, 300, red), 600, 300)
        (item.getChildAt(0) as ZoomImageView).setFitMode(ZoomImageView.FitMode.WIDTH)
        assertEquals("fit width covers the item", emptyList<Any>(), surround.parts())
        (item.getChildAt(0) as ZoomImageView).setFitMode(ZoomImageView.FitMode.STRETCH)
        assertEquals(emptyList<Any>(), surround.parts())
    }

    @Test
    fun aPairTakesItsOuterEdgesAndWaitsForEachPage() {
        val first = page(100, 150, green, Rect(0, 0, 50, 150) to red)
        val second = page(100, 150, green, Rect(50, 0, 100, 150) to blue)
        val left = image(first).apply { setFitGeometry(null, 1f) }
        val right = image(null).apply { setFitGeometry(null, 0f) }
        val row = LinearLayout(context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(left, LinearLayout.LayoutParams(0, -1, 1f))
            addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        }
        val surround = PageSurround(row, listOf(left, right), joined = false)
        row.lay(600, 300)
        val a = PageSurround.sample(first)
        surround.show(listOf(a, null), Look.NONE)
        var out = drawn(surround, 600, 300)
        assertNear("beside the left page", red, out.getPixel(0, 150), 4)
        assertEquals("the right page's half stays black until it is there", 0, out.getPixel(599, 150))
        right.setImageBitmap(second)
        right.fit()
        surround.show(listOf(a, PageSurround.sample(second)), Look.NONE)
        out = drawn(surround, 600, 300)
        assertNear("left", red, out.getPixel(0, 150), 4)
        assertNear("right", blue, out.getPixel(599, 150), 4)
        // The pages meet at the gutter: x 100 to 500 is theirs.
        assertEquals(0, out.getPixel(300, 150))
        // A page alone in the row takes the whole of it.
        right.visibility = View.GONE
        left.setFitGeometry(null, 0.5f)
        row.lay(600, 300)
        surround.show(listOf(a, null), Look.NONE)
        assertNear("right of the lone page", green, drawn(surround, 600, 300).getPixel(599, 150), 4)
    }

    @Test
    fun twoPagesShownAsOneFillAroundBoth() {
        val first = page(100, 150, green, Rect(0, 0, 50, 150) to red)
        val second = page(100, 150, green, Rect(50, 0, 100, 150) to blue)
        val left = image(first)
        val right = image(second)
        val frame = FrameLayout(context).apply {
            addView(right, FrameLayout.LayoutParams(-1, -1))
            addView(left, FrameLayout.LayoutParams(-1, -1))
        }
        left.joinWith(right)
        val surround = PageSurround(frame, listOf(left, right), joined = true)
        frame.lay(600, 300)
        surround.show(listOf(PageSurround.sample(first), null), Look.NONE)
        assertNull("waits for both", surround.drawn())
        surround.show(listOf(PageSurround.sample(first), PageSurround.sample(second)), Look.NONE)
        val out = drawn(surround, 600, 300)
        assertNear("left", red, out.getPixel(0, 150), 4)
        assertNear("right", blue, out.getPixel(599, 150), 4)
        for (x in listOf(102, 300, 497)) assertEquals("the pages at $x", 0, out.getPixel(x, 150))
    }

    @Test
    fun theGradientGoesOnPastTheItem() {
        // As much for a page that fills its item.
        for (w in listOf(600, 200)) {
            val (_, surround) = single(page(200, 300, green, Rect(0, 0, 100, 300) to red, Rect(100, 0, 200, 300) to blue), w, 300)
            val out = Bitmap.createBitmap(w + 40, 340, Bitmap.Config.ARGB_8888)
            surround.drawBeyond(Canvas(out).apply { translate(20f, 20f) })
            for (y in listOf(0, 339)) {
                assertNear("left", red, out.getPixel(0, y), 4)
                assertNear("right", blue, out.getPixel(w + 39, y), 4)
                val x = w / 3
                assertNear("between", surround.colorAt(x - 20f, y - 20f)!!, out.getPixel(x, y), 4)
            }
            surround.show(listOf(null), Look.NONE)
            assertNull(surround.colorAt(0f, 0f))
        }
    }

    @Test
    fun theColorsGoThroughThePagesFilterAndAdjustments() {
        val p = page(100, 300, red)
        val (_, surround) = single(p, 600, 300)
        val edges = listOf(PageSurround.sample(p))
        for (look in listOf(Look.of(Filters.INVERT, Adjustments.NEUTRAL), Look.of(Filters.SEPIA, Adjustments(brightness = -40, saturation = 30)))) {
            surround.show(edges, look)
            assertNear("as the page shows", look.apply(red), surround.drawn()!!.first)
        }
    }

    @Test
    @Config(sdk = [30])
    fun belowAndroid13OnlyTheFilterApplies() {
        val p = page(100, 300, red)
        val (_, surround) = single(p, 600, 300)
        surround.show(listOf(PageSurround.sample(p)), Look.of(Filters.INVERT, Adjustments(brightness = 60)))
        assertNear("an RGB invert", Color.rgb(55, 215, 225), surround.drawn()!!.first, 3)
    }
}
