package minty.emanata.theme

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** Where a background image lies on the screen: by fit and anchor, then moved by hand. */
class BackgroundPlacementTest {
    private val image = BackgroundImage.Art(BackgroundArt.INK)

    private fun place(b: ThemeBackground, w: Int = 100, h: Int = 200, viewW: Int = 300, viewH: Int = 200, unit: Double = 2.0) =
        BackgroundPlacement.of(b, w.toDouble(), h.toDouble(), viewW, viewH, unit)

    private fun assertPlace(cx: Double, cy: Double, scale: Double, place: BackgroundPlacement) {
        assertEquals(cx, place.cx, 1e-9)
        assertEquals(cy, place.cy, 1e-9)
        assertEquals(scale, place.scale, 1e-9)
    }

    @Test
    fun eachFitTakesItsScaleAndKeepsToItsAnchor() {
        assertPlace(150.0, 100.0, 3.0, place(ThemeBackground(image, fit = BackgroundFit.FILL)))
        assertPlace(150.0, 300.0, 3.0, place(ThemeBackground(image, fit = BackgroundFit.FILL, anchor = BackgroundAnchor.TOP)))
        assertPlace(150.0, -100.0, 3.0, place(ThemeBackground(image, fit = BackgroundFit.FILL, anchor = BackgroundAnchor.BOTTOM_RIGHT)))
        assertPlace(150.0, 100.0, 1.0, place(ThemeBackground(image, fit = BackgroundFit.FIT)))
        assertPlace(50.0, 100.0, 1.0, place(ThemeBackground(image, fit = BackgroundFit.FIT, anchor = BackgroundAnchor.LEFT)))
        assertPlace(200.0, 0.0, 2.0, place(ThemeBackground(image, fit = BackgroundFit.ORIGINAL, anchor = BackgroundAnchor.BOTTOM_RIGHT)))
        assertPlace(100.0, 200.0, 2.0, place(ThemeBackground(image, fit = BackgroundFit.TILE, anchor = BackgroundAnchor.TOP_LEFT)))
    }

    @Test
    fun anAdjustmentIsRelativeToTheScreen() {
        val b = ThemeBackground(image, fit = BackgroundFit.FIT, adjust = BackgroundAdjust(0.1, -0.2, 2.0, 30.0))
        assertPlace(150.0 + 30, 100.0 - 40, 2.0, place(b))
        // Turned to portrait: the same shares of the new screen, on the image fitted anew.
        assertPlace(100.0 + 20, 150.0 - 60, 3.0, place(b, viewW = 200, viewH = 300))
        assertEquals(30.0, place(b).angle, 0.0)
    }

    @Test
    fun onlyThePartOnTheScreenIsVisible() {
        assertArrayEquals(intArrayOf(0, 66, 100, 134), place(ThemeBackground(image)).visible(100, 200, 300, 200))
        assertArrayEquals(intArrayOf(0, 0, 100, 200), place(ThemeBackground(image, fit = BackgroundFit.FIT)).visible(100, 200, 300, 200))
        // Upside down, what was cut at the top shows at the bottom.
        val top = ThemeBackground(image, anchor = BackgroundAnchor.TOP)
        assertArrayEquals(intArrayOf(0, 0, 100, 67), place(top).visible(100, 200, 300, 200))
        assertArrayEquals(intArrayOf(0, 133, 100, 200), place(top).copy(angle = 180.0).visible(100, 200, 300, 200))
        assertNull(BackgroundPlacement(-500.0, 0.0, 1.0, 45.0).visible(100, 200, 300, 200))
    }

    @Test
    fun aGestureKeepsTheImageUnderTheFingers() {
        val b = ThemeBackground(image, fit = BackgroundFit.FIT, adjust = BackgroundAdjust(0.05, 0.1, 1.5, 20.0))
        val before = place(b)
        val adjust = BackgroundPlacement.moved(b, 100.0, 200.0, 300, 200, 2.0, focusX = 40.0, focusY = 170.0, panX = 12.0, panY = -7.0, zoom = 1.4, turn = 25.0)
        val after = place(b.copy(adjust = adjust))
        // The image's point that lay under the fingers' middle lies where they went.
        fun screen(p: BackgroundPlacement, x: Double, y: Double): Pair<Double, Double> {
            val a = Math.toRadians(p.angle)
            return p.cx + (x * cos(a) - y * sin(a)) * p.scale to p.cy + (x * sin(a) + y * cos(a)) * p.scale
        }
        val a = Math.toRadians(-before.angle)
        val dx = (40.0 - before.cx) / before.scale
        val dy = (170.0 - before.cy) / before.scale
        val (x, y) = screen(after, dx * cos(a) - dy * sin(a), dx * sin(a) + dy * cos(a))
        assertEquals(52.0, x, 1e-6)
        assertEquals(163.0, y, 1e-6)
        assertEquals(1.5 * 1.4, adjust.scale, 1e-9)
        assertEquals(45.0, adjust.angle, 1e-9)
    }

    @Test
    fun scaleMoveAndTurnStayWithinTheirBounds() {
        val b = ThemeBackground(image, adjust = BackgroundAdjust(scale = 9.0, angle = 170.0))
        val out = BackgroundPlacement.moved(b, 100.0, 200.0, 300, 200, 2.0, 150.0, 100.0, 1e6, -1e6, zoom = 3.0, turn = 20.0)
        assertEquals(BackgroundAdjust(BackgroundAdjust.MAX_MOVE, -BackgroundAdjust.MAX_MOVE, BackgroundAdjust.MAX_SCALE, -170.0), out)
        assertEquals(BackgroundAdjust.NONE, BackgroundAdjust(Double.NaN, 0.0, 1.0, 0.0).bounded())
        assertEquals(180.0, BackgroundAdjust(angle = -180.0).bounded().angle, 0.0)
    }

    @Test
    fun nearlyUprightSnaps() {
        assertEquals(0.0, BackgroundAdjust(angle = -2.5).snapped().angle, 0.0)
        assertEquals(90.0, BackgroundAdjust(angle = 92.9).snapped().angle, 0.0)
        assertEquals(180.0, BackgroundAdjust(angle = -178.0).snapped().angle, 0.0)
        assertEquals(4.0, BackgroundAdjust(angle = 4.0).snapped().angle, 0.0)
    }
}
