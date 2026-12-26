package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import minty.emanata.reader.Adjustments
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Filters
import minty.emanata.reader.Look
import minty.emanata.reader.NativeResampler
import minty.emanata.reader.Plan
import minty.emanata.reader.Rcas
import minty.emanata.reader.Region
import minty.emanata.reader.ScaleFilter
import minty.emanata.reader.Scaling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ZoomImageViewTest {

    private fun view(w: Int, h: Int, bitmapW: Int, bitmapH: Int, fit: ZoomImageView.FitMode): ZoomImageView =
        ZoomImageView(ApplicationProvider.getApplicationContext<Application>()).apply {
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
            setImageBitmap(Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888))
            setFitMode(fit)
        }

    private fun values(v: ZoomImageView) = FloatArray(9).also { v.imageMatrix.getValues(it) }

    @Test
    fun exactSizeBitmapIsDrawnOneToOneOnWholePixels() {
        // Centered with 24.5 px above it, which lands on a whole pixel.
        val v = view(1848, 2960, 1848, 2911, ZoomImageView.FitMode.SCREEN)
        val m = values(v)
        assertEquals(1f, m[Matrix.MSCALE_X], 0f)
        assertEquals(1f, m[Matrix.MSCALE_Y], 0f)
        assertEquals(m[Matrix.MTRANS_Y], Math.round(m[Matrix.MTRANS_Y]).toFloat(), 0f)
        assertTrue(v.drawsOneToOne)
    }

    @Test
    fun everyFitModeIsOneToOneAtItsOwnSize() {
        assertTrue(view(1848, 2960, 1848, 5000, ZoomImageView.FitMode.WIDTH).drawsOneToOne)
        assertTrue(view(1848, 2960, 1973, 2960, ZoomImageView.FitMode.HEIGHT).drawsOneToOne)
        assertTrue(view(1848, 2960, 1848, 2960, ZoomImageView.FitMode.STRETCH).drawsOneToOne)
    }

    @Test
    fun slowPanAccumulatesBelowAPixelPerMove() {
        val v = view(1848, 2960, 1848, 5000, ZoomImageView.FitMode.WIDTH)
        val t = SystemClock.uptimeMillis()
        var y = 1000f
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 900f, y, 0))
        repeat(10) {
            y -= 0.3f
            v.onTouchEvent(MotionEvent.obtain(t, t + 16L * (it + 1), MotionEvent.ACTION_MOVE, 900f, y, 0))
        }
        val m = values(v)
        assertEquals(-3f, m[Matrix.MTRANS_Y], 0f)
        assertTrue(v.drawsOneToOne)
    }

    @Test
    fun scaledBitmapIsFiltered() {
        assertFalse(view(1848, 2960, 924, 1386, ZoomImageView.FitMode.SCREEN).drawsOneToOne)
    }

    @Test
    fun zoomedBitmapGoesThroughTheLanczosShader() {
        val v = view(1848, 2960, 1848, 2772, ZoomImageView.FitMode.SCREEN)
        assertNull(v.shadedBitmap)
        v.zoomTo(2.5f, 900f, 1400f)
        assertNotNull(v.shadedBitmap)
        v.fit()
        assertNull(v.shadedBitmap)
    }

    @Test
    fun shrunkBitmapStaysBilinear() {
        val v = view(300, 400, 600, 800, ZoomImageView.FitMode.SCREEN)
        assertFalse(v.drawsOneToOne)
        assertNull(v.shadedBitmap)
        v.zoomTo(0.8f, 150f, 200f)
        assertNull(v.shadedBitmap)
        v.zoomTo(1.5f, 150f, 200f)
        assertNotNull(v.shadedBitmap)
    }

    /** A parent that records whether its child keeps touches from it. */
    private class Parent : FrameLayout(ApplicationProvider.getApplicationContext<Application>()) {
        var disallowed = false

        override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            disallowed = disallowIntercept
            super.requestDisallowInterceptTouchEvent(disallowIntercept)
        }
    }

    private class RecordingDrag : ZoomImageView.VerticalDrag {
        val events = ArrayList<String>()
        override fun start() { events += "start" }
        override fun move(dy: Float) { events += "move $dy" }
        override fun end() { events += "end" }
    }

    /** A fitted page in a [Parent], dragged from (500, 1000) through [points], then lifted. */
    private fun dragged(drag: RecordingDrag, vararg points: Pair<Float, Float>): Parent {
        val parent = Parent()
        val v = view(1000, 1500, 1000, 1500, ZoomImageView.FitMode.SCREEN)
        parent.addView(v)
        v.verticalDrag = drag
        val t = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 500f, 1000f, 0))
        assertTrue(parent.disallowed)
        points.forEachIndexed { i, (x, y) ->
            v.onTouchEvent(MotionEvent.obtain(t, t + 16L * (i + 1), MotionEvent.ACTION_MOVE, x, y, 0))
        }
        return parent
    }

    @Test
    fun aVerticalDragLocksAndSidewaysDriftNeverReachesThePager() {
        val drag = RecordingDrag()
        // Mostly upward past the slop, then drifting far sideways.
        val parent = dragged(drag, 502f to 995f, 503f to 960f, 600f to 940f, 800f to 930f)
        assertTrue(parent.disallowed)
        assertEquals(listOf("start", "move -20.0", "move -10.0"), drag.events)
    }

    @Test
    fun aHorizontalDragGoesToThePagerAndNeverToBrightness() {
        val drag = RecordingDrag()
        val parent = dragged(drag, 505f to 1001f, 540f to 1005f, 560f to 1080f, 570f to 1200f)
        assertFalse(parent.disallowed)
        assertTrue(drag.events.isEmpty())
    }

    @Test
    fun liftingTheFingerEndsTheVerticalDrag() {
        val drag = RecordingDrag()
        val parent = Parent()
        val v = view(1000, 1500, 1000, 1500, ZoomImageView.FitMode.SCREEN)
        parent.addView(v)
        v.verticalDrag = drag
        val t = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 500f, 1000f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_MOVE, 500f, 1060f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 32, MotionEvent.ACTION_MOVE, 500f, 1090f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 48, MotionEvent.ACTION_UP, 500f, 1090f, 0))
        assertEquals(listOf("start", "move 30.0", "end"), drag.events)
        assertFalse(parent.disallowed)
    }

    /** A touch event at [t] ms with [fingers] as (pointer id, x, y), in pointer index order. */
    private fun touch(t: Long, action: Int, vararg fingers: Triple<Int, Float, Float>): MotionEvent {
        val props = Array(fingers.size) { MotionEvent.PointerProperties().apply { id = fingers[it].first; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(fingers.size) { MotionEvent.PointerCoords().apply { x = fingers[it].second; y = fingers[it].third; pressure = 1f; size = 1f } }
        return MotionEvent.obtain(0, t, action, fingers.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    private fun pointer(action: Int, index: Int) = action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    @Test
    fun aSecondFingerNeitherPinchesNorJumpsTheVerticalDrag() {
        val drag = RecordingDrag()
        val parent = Parent()
        val v = view(1000, 1500, 1000, 1500, ZoomImageView.FitMode.SCREEN)
        parent.addView(v)
        v.verticalDrag = drag
        v.onTouchEvent(touch(0, MotionEvent.ACTION_DOWN, Triple(0, 500f, 1000f)))
        v.onTouchEvent(touch(16, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1060f)))
        v.onTouchEvent(touch(32, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1090f)))
        v.onTouchEvent(touch(48, pointer(MotionEvent.ACTION_POINTER_DOWN, 1), Triple(0, 500f, 1090f), Triple(1, 200f, 400f)))
        v.onTouchEvent(touch(64, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1100f), Triple(1, 100f, 200f)))
        v.onTouchEvent(touch(80, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1100f), Triple(1, 50f, 100f)))
        // The first finger lifts; the second carries on from where it is.
        v.onTouchEvent(touch(96, pointer(MotionEvent.ACTION_POINTER_UP, 0), Triple(0, 500f, 1100f), Triple(1, 50f, 100f)))
        v.onTouchEvent(touch(112, MotionEvent.ACTION_MOVE, Triple(1, 50f, 120f)))
        v.onTouchEvent(touch(128, MotionEvent.ACTION_UP, Triple(1, 50f, 120f)))
        assertEquals(listOf("start", "move 30.0", "move 10.0", "move 0.0", "move 20.0", "end"), drag.events)
        assertEquals(1f, values(v)[Matrix.MSCALE_X], 0f)
    }

    @Test
    fun aPinchedGestureNeverLocksBrightness() {
        val drag = RecordingDrag()
        val parent = Parent()
        val v = view(1000, 1500, 1000, 1500, ZoomImageView.FitMode.SCREEN)
        parent.addView(v)
        v.verticalDrag = drag
        v.onTouchEvent(touch(0, MotionEvent.ACTION_DOWN, Triple(0, 500f, 1000f)))
        v.onTouchEvent(touch(16, pointer(MotionEvent.ACTION_POINTER_DOWN, 1), Triple(0, 500f, 1000f), Triple(1, 500f, 400f)))
        // Pinching in, which stays at the fitted scale.
        v.onTouchEvent(touch(32, MotionEvent.ACTION_MOVE, Triple(0, 500f, 950f), Triple(1, 500f, 500f)))
        v.onTouchEvent(touch(48, MotionEvent.ACTION_MOVE, Triple(0, 500f, 900f), Triple(1, 500f, 600f)))
        v.onTouchEvent(touch(64, pointer(MotionEvent.ACTION_POINTER_UP, 1), Triple(0, 500f, 900f), Triple(1, 500f, 600f)))
        v.onTouchEvent(touch(80, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1100f)))
        v.onTouchEvent(touch(96, MotionEvent.ACTION_MOVE, Triple(0, 500f, 1300f)))
        v.onTouchEvent(touch(112, MotionEvent.ACTION_UP, Triple(0, 500f, 1300f)))
        assertTrue(drag.events.isEmpty())
    }

    @Test
    fun withoutAVerticalDragThePagerGetsEveryUnpannedTouch() {
        val parent = Parent()
        val v = view(1000, 1500, 1000, 1500, ZoomImageView.FitMode.SCREEN)
        parent.addView(v)
        val t = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 500f, 1000f, 0))
        assertFalse(parent.disallowed)
    }

    @Test
    fun aColoredLookShadesEveryScaleAndAPlainOneNone() {
        val v = view(300, 400, 300, 400, ZoomImageView.FitMode.SCREEN)
        v.look = Look.of(Filters.SEPIA, Adjustments.NEUTRAL)
        assertNull(v.shadedBitmap)
        assertNotNull(v.colorFilter)
        v.look = Look.of(Filters.NONE, Adjustments(brightness = -30))
        assertTrue(v.drawsOneToOne)
        assertNotNull(v.shadedBitmap)
        assertNull(v.colorFilter)
        val shrunk = view(300, 400, 600, 800, ZoomImageView.FitMode.SCREEN)
        shrunk.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
        assertNotNull(shrunk.shadedBitmap)
        // The fallback where the GPU stage cannot run.
        assertNotNull(shrunk.colorFilter)
        shrunk.look = Look.NONE
        assertNull(shrunk.shadedBitmap)
        assertNull(shrunk.colorFilter)
    }

    @Test
    fun aColoredPageIsCachedInALayerUnlessItCanPan() {
        val v = view(300, 400, 300, 400, ZoomImageView.FitMode.SCREEN)
        assertEquals(View.LAYER_TYPE_NONE, v.layerType)
        v.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
        assertEquals(View.LAYER_TYPE_HARDWARE, v.layerType)
        v.zoomTo(2f, 150f, 200f)
        assertEquals(View.LAYER_TYPE_NONE, v.layerType)
        v.fit()
        assertEquals(View.LAYER_TYPE_HARDWARE, v.layerType)
        v.look = Look.of(Filters.SEPIA, Adjustments.NEUTRAL)
        assertEquals(View.LAYER_TYPE_NONE, v.layerType)

        // A page taller than the view pans; a view larger than the screen would need too large a layer.
        val tall = view(300, 400, 300, 900, ZoomImageView.FitMode.WIDTH)
        tall.look = Look.of(Filters.NONE, Adjustments(brightness = 10))
        assertEquals(View.LAYER_TYPE_NONE, tall.layerType)
        val big = view(4000, 6000, 4000, 6000, ZoomImageView.FitMode.SCREEN)
        big.look = Look.of(Filters.NONE, Adjustments(brightness = 10))
        assertEquals(View.LAYER_TYPE_NONE, big.layerType)
    }

    @Test
    @Config(sdk = [32])
    fun beforeApi33NoLayerIsMade() {
        val v = view(300, 400, 300, 400, ZoomImageView.FitMode.SCREEN)
        v.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
        assertEquals(View.LAYER_TYPE_NONE, v.layerType)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aOneToOnePageIsDrawnThroughItsLook() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(8, 4, 8, 4, ZoomImageView.FitMode.SCREEN)
            val page = (v.drawable as BitmapDrawable).bitmap
            val pixels = IntArray(32) { (0xFF shl 24) or (it * 0x070B0D) }
            page.setPixels(pixels, 0, 8, 0, 0, 8, 4)
            val look = Look.of(Filters.INVERT, Adjustments(brightness = 25, saturation = 40))
            v.look = look
            val out = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            Canvas::class.java.getMethod("setHwFeaturesInSwModeEnabled", Boolean::class.javaPrimitiveType).invoke(canvas, true)
            v.draw(canvas)
            for (i in pixels.indices) {
                val got = out.getPixel(i % 8, i / 8)
                val want = look.apply(pixels[i])
                for (shift in 0..16 step 8) {
                    assertTrue(Math.abs(((got shr shift) and 0xFF) - ((want shr shift) and 0xFF)) <= 2)
                }
            }
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @Config(sdk = [32])
    fun zoomBeforeApi33StaysBilinear() {
        val v = view(1848, 2960, 1848, 2772, ZoomImageView.FitMode.SCREEN)
        v.zoomTo(2.5f, 900f, 1400f)
        assertFalse(v.drawsOneToOne)
        assertNull(v.shadedBitmap)
    }

    @Test
    @Config(sdk = [32])
    fun beforeApi33MovesAndLooksDrawWithoutShaders() {
        val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
        v.zoomScaling = Scaling(ScaleFilter.LANCZOS6)
        v.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
        v.zoomTo(2f, 150f, 200f)
        v.draw(Canvas(Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)))
        pass(160)
        assertFalse(v.isDirty)
        assertNull(v.shadedFilter)
        assertTrue(v.shadersHold.isEmpty())
    }

    /** Records render requests; [deliver] completes the last one. */
    private class RecordingDetail : ZoomImageView.DetailSource {
        class Request(val region: Region, val width: Int, val height: Int, val done: (Bitmap) -> Unit) {
            var canceled = false
        }

        val requests = ArrayList<Request>()
        var prepared = 0

        /** True: no more detail than the page has. */
        var none = false

        override fun prepare() {
            prepared++
        }

        override fun render(region: Region, width: Int, height: Int, done: (Bitmap) -> Unit): (() -> Unit)? {
            if (none) return null
            val request = Request(region, width, height, done)
            requests += request
            return { request.canceled = true }
        }

        fun deliver(made: (Int, Int) -> Bitmap = { w, h -> Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }): Bitmap {
            val r = requests.last()
            return made(r.width, r.height).also { r.done(it) }
        }
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun zoomedWithDetail(): Pair<ZoomImageView, RecordingDetail> {
        val v = view(1848, 2960, 1848, 2772, ZoomImageView.FitMode.SCREEN)
        val detail = RecordingDetail()
        v.detailSource = detail
        v.zoomTo(2f, 924f, 1480f)
        return v to detail
    }

    @Test
    fun settledZoomAsksForTheViewAtScreenResolution() {
        val (v, detail) = zoomedWithDetail()
        pass(100)
        assertTrue(detail.requests.isEmpty())
        pass(60)
        assertEquals(1, detail.requests.size)
        val r = detail.requests[0]
        assertEquals(1848, r.width)
        assertEquals(2960, r.height)
        // The middle half across, and the rows of 2960 out of 5544 around the middle.
        assertEquals(0.25, r.region.x, 1e-6)
        assertEquals(0.5, r.region.width, 1e-6)
        assertEquals(2960.0 / 5544, r.region.height, 1e-6)
        assertEquals(0.5, r.region.y + r.region.height / 2, 1e-3)

        val shown = detail.deliver()
        assertTrue(v.detailShown === shown)
        // Settling again where it already is asks for nothing new.
        pass(200)
        assertEquals(1, detail.requests.size)
    }

    @Test
    fun movingCancelsTheRenderInFlightAndKeepsTheShownDetail() {
        val (v, detail) = zoomedWithDetail()
        pass(160)
        val shown = detail.deliver()
        v.zoomTo(2.2f, 924f, 1480f)
        pass(160)
        assertEquals(2, detail.requests.size)
        assertTrue(v.detailShown === shown)

        v.zoomTo(2.4f, 924f, 1480f)
        assertTrue(detail.requests[1].canceled)
        // A render finishing after it was canceled is not shown.
        detail.requests[1].done(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        assertTrue(v.detailShown === shown)
    }

    @Test
    fun backToFitOrANewPageDropsTheDetail() {
        val (v, detail) = zoomedWithDetail()
        pass(160)
        detail.deliver()
        v.fit()
        assertNull(v.detailShown)
        pass(200)
        assertEquals(1, detail.requests.size)

        v.zoomTo(2f, 924f, 1480f)
        pass(160)
        detail.deliver()
        v.setImageBitmap(Bitmap.createBitmap(1848, 2772, Bitmap.Config.ARGB_8888))
        assertNull(v.detailShown)
    }

    @Test
    fun aSwappedBitmapLandsOneToOneWhereThePageWasPanned() {
        // A 1232 px wide stand-in, enlarged 1.5x to fit the width, is panned 30 px down the page.
        val v = view(1848, 2960, 1232, 2000, ZoomImageView.FitMode.WIDTH)
        assertFalse(v.drawsOneToOne)
        val t = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 900f, 1000f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_MOVE, 900f, 970f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 32, MotionEvent.ACTION_UP, 900f, 970f, 0))
        assertEquals(-30f, values(v)[Matrix.MTRANS_Y], 0f)

        v.swapBitmap(Bitmap.createBitmap(1848, 3000, Bitmap.Config.ARGB_8888), null)
        val m = values(v)
        assertEquals(1f, m[Matrix.MSCALE_X], 0f)
        assertEquals(-30f, m[Matrix.MTRANS_Y], 0f)
        assertTrue(v.drawsOneToOne)
        // No later fit moves it back to the top.
        pass(50)
        assertEquals(-30f, values(v)[Matrix.MTRANS_Y], 0f)
    }

    @Test
    fun aSwappedBitmapKeepsAPageLandedAtItsBottomAtItsBottom() {
        // A preview a little shorter than the page, landed at its bottom as a page turned back to.
        val v = view(320, 470, 100, 985, ZoomImageView.FitMode.WIDTH)
        v.startAtBottom = true
        v.fit()
        assertEquals(470f - 3152f, values(v)[Matrix.MTRANS_Y], 0.5f)

        v.swapBitmap(Bitmap.createBitmap(100, 1000, Bitmap.Config.ARGB_8888), null)
        val m = values(v)
        assertEquals(3.2f, m[Matrix.MSCALE_Y], 1e-4f)
        assertEquals(470f - 3200f, m[Matrix.MTRANS_Y], 0f)
        pass(50)
        assertEquals(470f - 3200f, values(v)[Matrix.MTRANS_Y], 0f)
    }

    @Test
    fun aGlideUnderWayGoesOnWhereItWasHeadedWhenThePagesOwnBitmapArrives() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frame = FrameLayout(activity)
        activity.setContentView(frame)
        /** A tall page's 26 x [h] preview at fit width in a 320 x 470 view, from its bottom when [atBottom]. */
        fun standIn(atBottom: Boolean, h: Int = 256) = ZoomImageView(activity).also { v ->
            frame.removeAllViews()
            frame.addView(v, FrameLayout.LayoutParams(320, 470))
            pass(0)
            v.startAtBottom = atBottom
            v.setImageBitmap(Bitmap.createBitmap(26, h, Bitmap.Config.ARGB_8888))
            v.setFitMode(ZoomImageView.FitMode.WIDTH)
            pass(0)
        }

        /**
         * How many of the page's rows, in its own bitmap's pixels, [v] shows now that it showed at
         * offset [from] on the stand-in, [standInH] tall shown: a step back keeps about a tenth of
         * the screen in view, as on the page itself.
         */
        fun overlap(v: ZoomImageView, from: Float, standInH: Float): Float {
            val m = values(v)
            val pageH = v.drawable.intrinsicHeight * m[Matrix.MSCALE_Y]
            return -m[Matrix.MTRANS_Y] + 470f - -from / standInH * pageH
        }

        // Landed at its bottom, back glides it up most of a screen; the page's own bitmap, 1.6 % taller, arrives meanwhile.
        val previewH = 256 * 320f / 26
        val up = standIn(atBottom = true)
        val from = values(up)[Matrix.MTRANS_Y]
        assertEquals(470f - 3151f, from, 0.5f)
        assertTrue(up.scrollPage(-0.9f))
        assertTrue(up.flinging)
        up.swapBitmap(Bitmap.createBitmap(320, 3200, Bitmap.Config.ARGB_8888), null)
        pass(500)
        assertTrue("${overlap(up, from, previewH)} rows kept", overlap(up, from, previewH) in 0.05f * 470..0.1f * 470 + 1)

        // On a long strip whose preview is 4 % shorter than the page, the step still keeps rows shown before.
        val strip = standIn(atBottom = true, h = 500)
        val stripFrom = values(strip)[Matrix.MTRANS_Y]
        val stripH = 500 * 320f / 26
        assertTrue(strip.scrollPage(-0.9f))
        strip.swapBitmap(Bitmap.createBitmap(320, 6400, Bitmap.Config.ARGB_8888), null)
        pass(500)
        assertTrue("${overlap(strip, stripFrom, stripH)} rows kept", overlap(strip, stripFrom, stripH) in 0.05f * 470..0.1f * 470 + 1)

        // One gliding down to the preview's bottom ends at the page's.
        val down = standIn(atBottom = false)
        assertTrue(down.scrollPage(10f))
        assertTrue(down.flinging)
        down.swapBitmap(Bitmap.createBitmap(320, 3200, Bitmap.Config.ARGB_8888), null)
        pass(500)
        assertEquals(470f - 3200f, values(down)[Matrix.MTRANS_Y], 0f)

        // One due to have ended, the main thread too busy to run its frames, still ends where it was headed.
        val late = standIn(atBottom = true)
        val lateFrom = values(late)[Matrix.MTRANS_Y]
        assertTrue(late.scrollPage(-0.9f))
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        late.swapBitmap(Bitmap.createBitmap(320, 3200, Bitmap.Config.ARGB_8888), null)
        pass(500)
        assertTrue("${overlap(late, lateFrom, previewH)} rows kept", overlap(late, lateFrom, previewH) in 0.05f * 470..0.1f * 470 + 1)
    }

    @Test
    fun aGlideTargetKeepsItsRowsItsBottomEndOrItsPlace() {
        // The same rows of a page shown 2 % taller, its bottom end, and kept within the page.
        assertEquals(-1020f, ZoomImageView.glideTarget(-1000f, toBottom = false, oldShownH = 3000f, shownH = 3060f, bottom = -2590f), 1e-3f)
        assertEquals(-2590f, ZoomImageView.glideTarget(-1000f, toBottom = true, oldShownH = 3000f, shownH = 3060f, bottom = -2590f), 0f)
        assertEquals(-2590f, ZoomImageView.glideTarget(-2900f, toBottom = false, oldShownH = 3000f, shownH = 3000f, bottom = -2590f), 0f)
        // A stand-in shown with no height: the glide ends where it was headed, never at a quotient of zero.
        assertEquals(-1000f, ZoomImageView.glideTarget(-1000f, toBottom = false, oldShownH = 0f, shownH = 3060f, bottom = -2590f), 0f)
        assertEquals(0f, ZoomImageView.glideTarget(0f, toBottom = false, oldShownH = 0f, shownH = 3060f, bottom = -2590f), 0f)
    }

    @Test
    fun aSwappedBitmapKeepsAZoomedPagePannedToItsRightEndThere() {
        val v = view(400, 600, 300, 600, ZoomImageView.FitMode.SCREEN)
        v.zoomTo(2f, 400f, 0f)
        assertEquals(400f - 600f, values(v)[Matrix.MTRANS_X], 0.5f)

        // The same page a few pixels wider for its height.
        v.swapBitmap(Bitmap.createBitmap(306, 600, Bitmap.Config.ARGB_8888), null)
        val m = values(v)
        assertEquals(2f, m[Matrix.MSCALE_X], 1e-4f)
        assertEquals(400f - 612f, m[Matrix.MTRANS_X], 0f)
    }

    @Test
    fun aSwapKeepsTheZoomAndTheDetailTile() {
        val (v, detail) = zoomedWithDetail()
        pass(160)
        val tile = detail.deliver()
        val before = values(v)

        // The same page at half the size: twice the scale shows it as large, in the same place.
        val next = RecordingDetail()
        v.swapBitmap(Bitmap.createBitmap(924, 1386, Bitmap.Config.ARGB_8888), next)
        val after = values(v)
        assertEquals(2 * before[Matrix.MSCALE_X], after[Matrix.MSCALE_X], 1e-4f)
        assertEquals(before[Matrix.MTRANS_X], after[Matrix.MTRANS_X], 1e-3f)
        assertEquals(before[Matrix.MTRANS_Y], after[Matrix.MTRANS_Y], 1e-3f)
        assertTrue(v.detailShown === tile)
        assertTrue(v.detailSource === next)
    }

    @Test
    fun aSwapToAnotherDetailRendersTheTileAgainWhereTheViewIs() {
        val (v, detail) = zoomedWithDetail()
        pass(160)
        val tile = detail.deliver()

        // The processed page in place of the plain one, at the same size: the view does not move.
        val next = RecordingDetail()
        v.swapBitmap(Bitmap.createBitmap(1848, 2772, Bitmap.Config.ARGB_8888), next)
        assertTrue("the old tile shows until the new one is in", v.detailShown === tile)
        pass(160)
        assertEquals(1, next.requests.size)
        assertEquals(detail.requests[0].region, next.requests[0].region)
        val fresh = next.deliver()
        assertTrue(v.detailShown === fresh)
        // Settled where it is, with the tile from the new detail, nothing more is asked for.
        pass(200)
        assertEquals(1, next.requests.size)
        assertEquals(1, detail.requests.size)
    }

    @Test
    fun zoomedViewReattachedFromACacheRendersItsDetailAgain() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frame = FrameLayout(activity)
        activity.setContentView(frame)
        val v = ZoomImageView(activity)
        frame.addView(v, FrameLayout.LayoutParams(300, 400))
        pass(0)
        v.setImageBitmap(Bitmap.createBitmap(300, 360, Bitmap.Config.ARGB_8888))
        pass(0)
        val detail = RecordingDetail()
        v.detailSource = detail
        v.zoomTo(2f, 150f, 200f)
        pass(160)
        detail.deliver()
        assertNotNull(v.detailShown)

        // Detaching drops the detail; the cache gives the view back zoomed as it was.
        frame.removeView(v)
        assertNull(v.detailShown)
        frame.addView(v, FrameLayout.LayoutParams(300, 400))
        pass(160)
        assertEquals(2, detail.requests.size)
        val shown = detail.deliver()
        assertTrue(v.detailShown === shown)
    }

    @Test
    fun hiddenWindowDropsTheDetailUntilShownAgain() {
        val (v, detail) = zoomedWithDetail()
        pass(160)
        detail.deliver()
        v.dispatchWindowVisibilityChanged(View.GONE)
        assertNull(v.detailShown)
        pass(200)
        assertEquals(1, detail.requests.size)

        v.dispatchWindowVisibilityChanged(View.VISIBLE)
        pass(160)
        assertEquals(2, detail.requests.size)
        val shown = detail.deliver()
        assertTrue(v.detailShown === shown)
    }

    /**
     * Draws [v] as the screen would, through the shaders, which the host runs in its own AGSL
     * dialect; only [DRAWN] x [DRAWN] pixels of it, at its middle, where page and detail show: the
     * host runs a shader's filter pixel by pixel on the CPU, and what is asked here is which it runs.
     */
    private fun draw(v: ZoomImageView) {
        val canvas = Canvas(Bitmap.createBitmap(DRAWN, DRAWN, Bitmap.Config.ARGB_8888))
        Canvas::class.java.getMethod("setHwFeaturesInSwModeEnabled", Boolean::class.javaPrimitiveType).invoke(canvas, true)
        canvas.translate(-(v.width - DRAWN) / 2f, -(v.height - DRAWN) / 2f)
        v.draw(canvas)
    }

    private companion object {
        const val DRAWN = 8
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shadersLetGoOfBitmapsNoLongerShown() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            val page = (v.drawable as BitmapDrawable).bitmap
            val detail = RecordingDetail()
            v.detailSource = detail
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            assertEquals(listOf(page), v.shadersHold)

            pass(160)
            val tile = detail.deliver()
            v.zoomTo(2.2f, 150f, 200f)
            draw(v)
            assertTrue(v.shadersHold.any { it === tile })

            v.fit()
            assertEquals(listOf(page), v.shadersHold)
            v.setImageDrawable(null)
            assertTrue(v.shadersHold.isEmpty())
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aPageWithNoMoreDetailShowsAloneThroughTheZoomFilterOnceStill() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            val detail = RecordingDetail()
            v.detailSource = detail
            v.zoomScaling = Scaling(ScaleFilter.LANCZOS6)
            v.zoomTo(2f, 150f, 200f)
            pass(160)
            detail.deliver()
            assertNotNull(v.detailShown)
            detail.none = true
            v.zoomTo(2.2f, 150f, 200f)
            draw(v)
            pass(160)
            assertNull("the tile gone", v.detailShown)
            v.zoomTo(2.4f, 150f, 200f)
            draw(v)
            assertEquals(ScaleFilter.LANCZOS3, v.shadedFilter)
            pass(160)
            draw(v)
            assertEquals(ScaleFilter.LANCZOS6, v.shadedFilter)
            assertEquals(1, detail.requests.size)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun lanczos6ZoomsAsLanczos3UntilStill() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(ScaleFilter.LANCZOS6)
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            assertEquals(ScaleFilter.LANCZOS3, v.shadedFilter)
            pass(160)
            draw(v)
            assertEquals(ScaleFilter.LANCZOS6, v.shadedFilter)
            v.zoomTo(2.2f, 150f, 200f)
            draw(v)
            assertEquals(ScaleFilter.LANCZOS3, v.shadedFilter)
            // Still with a detail on its way, the page is not shaded again only to be covered.
            v.detailSource = RecordingDetail()
            v.zoomTo(2.3f, 150f, 200f)
            draw(v)
            pass(160)
            assertFalse(v.isDirty)
            v.detailSource = null
            v.zoomTo(2.35f, 150f, 200f)
            draw(v)
            pass(160)
            assertTrue(v.isDirty)
            // The others draw as chosen, moving or not.
            v.zoomScaling = Scaling(ScaleFilter.CATMULL_ROM)
            v.zoomTo(2.4f, 150f, 200f)
            draw(v)
            assertEquals(ScaleFilter.CATMULL_ROM, v.shadedFilter)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun zoomsSharpenAsTheSettingSaysExceptAPageAModelMade() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            assertFalse(v.shadedSharp)
            v.zoomScaling = Scaling(sharpen = 60)
            v.zoomTo(2.1f, 150f, 200f)
            draw(v)
            assertTrue(v.shadedSharp)
            v.sharpensPage = false
            draw(v)
            assertFalse(v.shadedSharp)
            // Its detail is a plain render: sharpened when enlarged.
            val detail = RecordingDetail()
            v.detailSource = detail
            v.zoomTo(2.2f, 150f, 200f)
            pass(160)
            detail.deliver()
            v.zoomTo(2.5f, 150f, 200f)
            draw(v)
            assertTrue(v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagesKeptUnsharpenedAreSharpenedAtOneToOneAndAsTheyEnlarge() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val w = 150
            val h = 180
            // Noise away from black and white, where sharpening does the most: a fifth less of it shows.
            val random = Random(5)
            val pixels = IntArray(w * h) { Color.rgb(random.nextInt(64, 192), random.nextInt(64, 192), random.nextInt(64, 192)) }
            val page = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
            val v = ZoomImageView(ApplicationProvider.getApplicationContext<Application>()).apply {
                measure(View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
                layout(0, 0, 150, 200)
                // The view's own strength differs from the page's: the page's counts.
                zoomScaling = Scaling(sharpen = 30)
                setImageBitmap(page)
                setFitMode(ZoomImageView.FitMode.SCREEN)
            }
            // Not left to the draw: drawn plainly at 1:1.
            assertTrue(v.drawsOneToOne)
            assertNull(v.shadedBitmap)
            BitmapUtils.sharpenAtDraw(page, 60)
            val out = Bitmap.createBitmap(150, 200, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            Canvas::class.java.getMethod("setHwFeaturesInSwModeEnabled", Boolean::class.javaPrimitiveType).invoke(canvas, true)
            v.draw(canvas)
            assertSame(page, v.shadedBitmap)
            assertTrue(v.shadedPointSharp)
            // As the CPU would have sharpened it at the page's strength, 10 px down where the page sits.
            val at = { x: Int, y: Int -> pixels[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)] }
            var worst = 0
            for (y in 0 until h) for (x in 0 until w) {
                val want = Rcas.pixel(at(x, y - 1), at(x - 1, y), at(x, y), at(x + 1, y), at(x, y + 1), Rcas.amount(60))
                val got = out.getPixel(x, y + 10)
                for (shift in 0..16 step 8) worst = maxOf(worst, kotlin.math.abs(((want shr shift) and 0xFF) - ((got shr shift) and 0xFF)))
            }
            assertTrue("differs by $worst", worst <= 1)
            // A page a model made never is.
            v.sharpensPage = false
            draw(v)
            assertFalse(v.shadedPointSharp)
            assertNull(v.shadedBitmap)
            // Enlarged with no sharpened copy to draw from, it is sharpened at screen pixels.
            v.sharpensPage = true
            v.sharpCopier = { _, _ -> null }
            v.copyRunner = { it.run() }
            v.zoomTo(2f, 75f, 100f)
            draw(v)
            shadowOf(Looper.getMainLooper()).idle()
            draw(v)
            assertFalse(v.shadedPointSharp)
            assertTrue(v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aSeeThroughPageLiesOnItsBackingAlone() {
        val behind = 0xFF00FF00.toInt()
        val backing = 0xFF202830.toInt()
        val ink = 0xFFCC2211.toInt()
        // 300 x 400 in a view of 300 x 600: 100 px above and below. The left half is ink, the right see-through.
        val v = view(300, 600, 300, 400, ZoomImageView.FitMode.SCREEN)
        v.setImageBitmap(Bitmap.createBitmap(IntArray(300 * 400) { if (it % 300 < 150) ink else 0 }, 300, 400, Bitmap.Config.ARGB_8888))
        v.setFitMode(ZoomImageView.FitMode.SCREEN)
        fun drawn(): Bitmap = Bitmap.createBitmap(300, 600, Bitmap.Config.ARGB_8888).also { it.eraseColor(behind); v.draw(Canvas(it)) }
        assertEquals("none by default", behind, drawn().getPixel(200, 300))
        v.backing = backing
        val out = drawn()
        assertEquals(ink, out.getPixel(50, 300))
        for (y in listOf(100, 300, 499)) assertEquals("at $y", backing, out.getPixel(200, y))
        for (y in listOf(50, 99, 500, 550)) assertEquals("around the page, at $y", behind, out.getPixel(200, y))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aViewWithNoPageBitmapDrawsWhateverItHolds() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            v.setImageDrawable(null)
            draw(v)
            v.setImageDrawable(android.graphics.drawable.ColorDrawable(0xFF336699.toInt()))
            draw(v)
            assertNull(v.shadedBitmap)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun zoomsEnlargeACopySharpenedOnceThenLetItGoAtFit() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            val page = (v.drawable as BitmapDrawable).bitmap
            BitmapUtils.sharpenAtDraw(page, 60)
            val made = ArrayList<Pair<Bitmap, Int>>()
            v.sharpCopier = { p, strength -> Bitmap.createBitmap(p.width, p.height, Bitmap.Config.ARGB_8888).also { made += it to strength } }
            val jobs = ArrayList<Runnable>()
            v.copyRunner = { jobs += it }
            fun land() {
                jobs.forEach { it.run() }
                jobs.clear()
                shadowOf(Looper.getMainLooper()).idle()
            }
            draw(v)
            assertTrue(v.shadedPointSharp)
            assertTrue(jobs.isEmpty())
            // Enlarged: the copy is started; until it lands the page enlarges plainly.
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            assertEquals(1, jobs.size)
            assertTrue(made.isEmpty())
            assertNull(v.enlargesFrom)
            assertFalse(v.shadedSharp)
            // Landed: from the copy, sharpened once at the page's strength, not again as it enlarges.
            land()
            draw(v)
            val copy = made.single().first
            assertEquals(60, made.single().second)
            assertSame(copy, v.enlargesFrom)
            assertTrue(BitmapUtils.isSharpened(copy))
            assertFalse(v.shadedSharp)
            assertTrue(v.shadersHold.any { it === copy })
            v.zoomTo(2.5f, 150f, 200f)
            draw(v)
            assertTrue(jobs.isEmpty())
            // Back at fit: kept through the move, let go of once the page has drawn at 1:1 a while, freed in the next frame.
            v.fit()
            draw(v)
            assertSame(copy, v.enlargesFrom)
            pass(200)
            assertNull(v.enlargesFrom)
            draw(v)
            assertTrue(copy.isRecycled)
            assertFalse(page.isRecycled)
            // A copy landing after it was let go of is freed at once.
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            v.fit()
            draw(v)
            pass(200)
            land()
            assertEquals(2, made.size)
            assertNull(v.enlargesFrom)
            assertTrue(made.last().first.isRecycled)
            // No copy to be had: sharpened as it enlarges, every frame.
            v.sharpCopier = { _, _ -> null }
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            land()
            draw(v)
            assertNull(v.enlargesFrom)
            assertTrue(v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aFailedSharpenedCopyHoldsForItsPageOnly() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            val page = (v.drawable as BitmapDrawable).bitmap
            BitmapUtils.sharpenAtDraw(page, 60)
            var fails = true
            val asked = ArrayList<Bitmap>()
            v.sharpCopier = { p, _ -> asked += p; if (fails) null else Bitmap.createBitmap(p.width, p.height, Bitmap.Config.ARGB_8888) }
            v.copyRunner = { it.run() }
            fun zoomAndLand() {
                v.zoomTo(2f, 150f, 200f)
                draw(v)
                shadowOf(Looper.getMainLooper()).idle()
                draw(v)
            }
            zoomAndLand()
            assertEquals(listOf(page), asked)
            assertNull(v.enlargesFrom)
            assertTrue(v.shadedSharp)
            // The same page is not asked again.
            fails = false
            v.fit()
            draw(v)
            zoomAndLand()
            assertEquals(listOf(page), asked)
            assertNull(v.enlargesFrom)
            // The next page gets its copy.
            v.fit()
            val next = Bitmap.createBitmap(300, 360, Bitmap.Config.ARGB_8888)
            BitmapUtils.sharpenAtDraw(next, 60)
            v.setImageBitmap(next)
            shadowOf(Looper.getMainLooper()).idle()
            draw(v)
            zoomAndLand()
            assertEquals(listOf(page, next), asked)
            assertNotNull(v.enlargesFrom)
            assertFalse(v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aSharpeningShaderThatCannotRunEndsKeepingSharpenedPages() {
        ZoomImageView.shaderDialect = { src -> if (src.contains("rcas(")) "not agsl" else PageShaderTest.HOST_DIALECT(src) }
        NativeResampler.forgetDrawSharpening()
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            BitmapUtils.sharpenAtDraw((v.drawable as BitmapDrawable).bitmap, 60)
            assertTrue(NativeResampler.sharpensAtDraw)
            draw(v)
            assertFalse(v.shadedPointSharp)
            assertFalse(NativeResampler.sharpensAtDraw)
            // Drawn plainly from then on.
            draw(v)
            assertNull(v.shadedBitmap)
        } finally {
            ZoomImageView.shaderDialect = { it }
            NativeResampler.forgetDrawSharpening()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aPageShaderThatCannotRunEndsKeepingSharpenedPagesToo() {
        ZoomImageView.shaderDialect = { "not agsl" }
        NativeResampler.forgetDrawSharpening()
        try {
            // A page sharpened on the CPU, enlarged: the plain zoom shader fails first.
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            BitmapUtils.sharpenedCopy((v.drawable as BitmapDrawable).bitmap)
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            assertNull(v.shadedBitmap)
            assertFalse(NativeResampler.sharpensAtDraw)
        } finally {
            ZoomImageView.shaderDialect = { it }
            NativeResampler.forgetDrawSharpening()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aKeptPageDrawnShrunkWithAColoredLookIsNeitherCopiedNorSharpened() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            // The old page standing in for a smaller size.
            val v = view(300, 400, 600, 720, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            v.look = Look.of(Filters.NONE, Adjustments(brightness = -30))
            BitmapUtils.sharpenAtDraw((v.drawable as BitmapDrawable).bitmap, 60)
            val jobs = ArrayList<Runnable>()
            v.copyRunner = { jobs += it }
            draw(v)
            assertNotNull(v.shadedBitmap)
            assertTrue(jobs.isEmpty())
            assertFalse(v.shadedPointSharp)
            assertFalse(v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aKeptPageEnlargedAtFitKeepsOneCopyThroughMoves() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            // The old page standing in for a larger size: enlarged without a zoom.
            val v = view(300, 400, 150, 180, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            BitmapUtils.sharpenAtDraw((v.drawable as BitmapDrawable).bitmap, 60)
            val made = ArrayList<Bitmap>()
            v.sharpCopier = { p, _ -> Bitmap.createBitmap(p.width, p.height, Bitmap.Config.ARGB_8888).also { made += it } }
            v.copyRunner = { it.run() }
            assertFalse(v.isZoomed)
            assertFalse(v.drawsOneToOne)
            draw(v)
            shadowOf(Looper.getMainLooper()).idle()
            repeat(3) {
                v.fit()
                draw(v)
                pass(200)
            }
            assertEquals(1, made.size)
            assertSame(made.single(), v.enlargesFrom)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    fun aDoubleTapStartsTheSharpenedCopyBeforeTheFirstEnlargedFrame() {
        val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
        v.doubleTapEnabled = true
        BitmapUtils.sharpenAtDraw((v.drawable as BitmapDrawable).bitmap, 60)
        val jobs = ArrayList<Runnable>()
        v.copyRunner = { jobs += it }
        val t = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 150f, 200f, 0))
        v.onTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 150f, 200f, 0))
        pass(150)
        val t2 = SystemClock.uptimeMillis()
        v.onTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, 150f, 200f, 0))
        assertEquals(1, jobs.size)
        v.onTouchEvent(MotionEvent.obtain(t2, t2 + 60, MotionEvent.ACTION_UP, 150f, 200f, 0))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bitmapsSharpenedOnTheCpuEnlargeWithoutSharpeningAgain() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val scaling = Scaling(sharpen = 60)
            val src = Bitmap.createBitmap(IntArray(150 * 180) { (0xFF shl 24) or ((it * 37) and 0xFFFFFF) }, 150, 180, Bitmap.Config.ARGB_8888)
            /** [plan] of [src] as the reader renders it: resampled, sharpened, then frozen for the GPU. */
            val rendered = { plan: Plan -> PageAdapter.frozen(BitmapUtils.resample(src, plan, false, scaling)) }
            val page = rendered(Plan(300, 360, 0.0, 0.0, 150.0, 180.0))
            assertTrue(BitmapUtils.isSharpened(page))
            val v = ZoomImageView(ApplicationProvider.getApplicationContext<Application>()).apply {
                measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
                layout(0, 0, 300, 400)
                setImageBitmap(page)
                setFitMode(ZoomImageView.FitMode.SCREEN)
            }
            v.zoomScaling = scaling
            v.zoomTo(1.5f, 150f, 200f)
            draw(v)
            assertEquals(ScaleFilter.DEFAULT, v.shadedFilter)
            assertFalse("the page was sharpened when rendered", v.shadedSharp)
            val detail = RecordingDetail()
            v.detailSource = detail
            v.zoomTo(1.6f, 150f, 200f)
            pass(160)
            detail.deliver { w, h -> rendered(Plan(w, h, 10.0, 10.0, w / 4.0, h / 4.0)) }
            v.zoomTo(1.9f, 150f, 200f)
            draw(v)
            assertFalse("nor is a detail rendered sharpened", v.shadedSharp)
            v.zoomTo(2.2f, 150f, 200f)
            pass(160)
            detail.deliver()
            v.zoomTo(2.6f, 150f, 200f)
            draw(v)
            assertTrue("a detail never sharpened is", v.shadedSharp)
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aSharpeningShaderThatCannotBuildGivesWayToThePlainOne() {
        ZoomImageView.shaderDialect = { if ("rcas(" in it) "not a shader" else PageShaderTest.HOST_DIALECT(it) }
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            v.zoomScaling = Scaling(sharpen = 60)
            v.zoomTo(2f, 150f, 200f)
            draw(v)
            draw(v)
            assertFalse(v.shadedSharp)
            assertEquals(ScaleFilter.DEFAULT, v.shadedFilter)
            assertTrue("the plain shader enlarges", v.shadersHold.isNotEmpty())
            v.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
            draw(v)
            assertTrue("and colors", v.shadersHold.isNotEmpty())
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aNewDetailTileReleasesTheOldOneFromEveryShader() {
        ZoomImageView.shaderDialect = PageShaderTest.HOST_DIALECT
        try {
            val v = view(300, 400, 300, 360, ZoomImageView.FitMode.SCREEN)
            val detail = RecordingDetail()
            v.detailSource = detail
            v.look = Look.of(Filters.NONE, Adjustments(brightness = -20))
            v.zoomTo(2f, 150f, 200f)
            pass(160)
            val first = detail.deliver()
            // At 1:1, then enlarged, then enlarged without the color stage: three shaders.
            draw(v)
            v.zoomTo(2.2f, 150f, 200f)
            draw(v)
            v.look = Look.NONE
            draw(v)
            assertTrue(v.shadersHold.any { it === first })

            pass(160)
            val second = detail.deliver()
            v.look = Look.of(Filters.INVERT, Adjustments.NEUTRAL)
            draw(v)
            assertTrue(v.shadersHold.any { it === second })
            assertFalse(v.shadersHold.any { it === first })
        } finally {
            ZoomImageView.shaderDialect = { it }
        }
    }

    @Test
    fun bandsAroundTheDetailCoverTheRestExactly() {
        val bands = ZoomImageView.bandsAround(0f, 0f, 100f, 200f, RectF(10f, 20f, 60f, 150f))
        assertEquals(
            listOf(
                RectF(0f, 0f, 100f, 20f),
                RectF(0f, 150f, 100f, 200f),
                RectF(0f, 20f, 10f, 150f),
                RectF(60f, 20f, 100f, 150f)
            ),
            bands
        )
        // A hole past an edge leaves no empty band; one off the view leaves it whole.
        assertEquals(listOf(RectF(0f, 150f, 100f, 200f)), ZoomImageView.bandsAround(0f, 0f, 100f, 200f, RectF(-5f, -5f, 105f, 150f)))
        assertEquals(listOf(RectF(0f, 0f, 100f, 200f)), ZoomImageView.bandsAround(0f, 0f, 100f, 200f, RectF(120f, 0f, 150f, 50f)))
    }

    private fun touch(v: ZoomImageView, action: Int, x: Float = 300f, y: Float = 400f, down: Long = SystemClock.uptimeMillis()) {
        v.onTouchEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0))
    }

    private fun holdPastLongPress() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))

    @Test
    fun aFingerHeldStillIsALongPress() {
        val v = view(600, 800, 600, 800, ZoomImageView.FitMode.SCREEN)
        var pressed = 0
        v.onLongPress = { pressed++ }
        val down = SystemClock.uptimeMillis()
        touch(v, MotionEvent.ACTION_DOWN, down = down)
        holdPastLongPress()
        touch(v, MotionEvent.ACTION_UP, down = down)
        assertEquals(1, pressed)
    }

    @Test
    fun aDragIsNoLongPress() {
        val v = view(600, 800, 600, 800, ZoomImageView.FitMode.SCREEN)
        var pressed = 0
        v.onLongPress = { pressed++ }
        val down = SystemClock.uptimeMillis()
        touch(v, MotionEvent.ACTION_DOWN, down = down)
        touch(v, MotionEvent.ACTION_MOVE, x = 300f, y = 600f, down = down)
        holdPastLongPress()
        touch(v, MotionEvent.ACTION_UP, x = 300f, y = 600f, down = down)
        assertEquals(0, pressed)
    }
}
