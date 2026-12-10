package minty.emanata.ui.colorpicker

import minty.emanata.ui.colorpicker.HexLayout.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** The coarse pane's layout: where each hexagon sits, which one a point hits, and the colors offered. */
class HexLayoutTest {
    private val layout = HexLayout.coarse()
    private val cells = layout.cells
    private val center = cells.indexOfFirst { it.x == 0f && it.y == 0f }

    private fun swatchAt(x: Float, y: Float) = cells.indexOfFirst { it.kind == Kind.SWATCH && abs(it.x - x) < 1e-3f && abs(it.y - y) < 1e-3f }

    @Test
    fun aHoneycombOfSixRingsFifteenGraysAndTheCurrentColor() {
        assertEquals(127, cells.count { it.kind == Kind.SWATCH })
        assertEquals(15, cells.count { it.kind == Kind.GRAY })
        assertEquals(1, cells.count { it.kind == Kind.CURRENT })
        // 13 tiles across the middle row; rows 1.5 apart; the gray row below a gap.
        assertEquals(13 * sqrt(3f), layout.width, 1e-3f)
        assertEquals(-10f, layout.top, 1e-4f)
        assertEquals(10f + HexLayout.STRIP_GAP + 2f + HexLayout.ROW, layout.bottom, 1e-4f)
    }

    @Test
    fun eachCenterHitsItsOwnSwatch() {
        for ((i, c) in cells.withIndex()) {
            assertEquals("cell $i", if (c.pickable) i else -1, layout.hit(c.x, c.y))
        }
    }

    @Test
    fun aPointJustInsideATileEdgeHitsThatTile() {
        val apothem = sqrt(3f) / 2f
        // Toward the right neighbor: its shared edge is an apothem away.
        assertEquals(center, layout.hit(apothem - 0.01f, 0f))
        assertEquals(swatchAt(sqrt(3f), 0f), layout.hit(apothem + 0.01f, 0f))
        // Toward the neighbor below and right, along the 60° direction.
        val dx = apothem * 0.5f
        val dy = apothem * sqrt(3f) / 2f
        assertEquals(center, layout.hit(dx * 0.98f, dy * 0.98f))
        assertEquals(swatchAt(sqrt(3f) / 2f, 1.5f), layout.hit(dx * 1.02f, dy * 1.02f))
        // Just inside the top vertex.
        assertEquals(center, layout.hit(0f, -0.99f))
    }

    @Test
    fun theGapBetweenTwoSwatchesBelongsToTheNearerOne() {
        // The drawn swatches stop short of their shared edge; the tiles do not.
        val right = swatchAt(sqrt(3f), 0f)
        val edge = sqrt(3f) / 2f
        assertEquals(center, layout.hit(edge - 0.001f, 0.3f))
        assertEquals(right, layout.hit(edge + 0.001f, 0.3f))
        // Exactly on the edge: one of the two, never none.
        assertTrue(layout.hit(edge, 0f) in setOf(center, right))
        // A vertex three tiles share: one of them.
        val vertex = layout.hit(0f, -1f)
        assertTrue(vertex in setOf(center, swatchAt(-sqrt(3f) / 2f, -1.5f), swatchAt(sqrt(3f) / 2f, -1.5f)))
    }

    @Test
    fun pointsOutsideEveryTileHitNothing() {
        val topLeft = cells.filter { it.kind == Kind.SWATCH }.minWith(compareBy({ it.y }, { it.x }))
        // Left of the top row's first tile: the honeycomb's slanted side leaves a notch there.
        assertEquals(-1, layout.hit(topLeft.x - sqrt(3f), topLeft.y))
        // Beyond the middle row's ends.
        assertEquals(-1, layout.hit(layout.right + 0.01f, 0f))
        assertEquals(-1, layout.hit(layout.left - 0.01f, 0f))
        // Above the top row and between the honeycomb and the grays.
        assertEquals(-1, layout.hit(0f, layout.top - 0.01f))
        assertEquals(-1, layout.hit(-sqrt(3f) * 6f, 10f + HexLayout.STRIP_GAP / 2f))
        // The current color's hexagon is not a swatch.
        val current = cells[layout.currentIndex]
        assertEquals(-1, layout.hit(current.x, current.y))
    }

    @Test
    fun withinTheHoneycombATouchHitsTheNearestCenter() {
        // Tiles tile the plane: inside their union every point belongs to the nearest center.
        val pickable = cells.withIndex().filter { it.value.pickable }
        var checked = 0
        var y = layout.top
        while (y <= layout.bottom) {
            var x = layout.left
            while (x <= layout.right) {
                val hit = layout.hit(x, y)
                if (hit >= 0) {
                    val nearest = pickable.minBy { (it.value.x - x) * (it.value.x - x) + (it.value.y - y) * (it.value.y - y) }
                    val dHit = (cells[hit].x - x) * (cells[hit].x - x) + (cells[hit].y - y) * (cells[hit].y - y)
                    val dNear = (nearest.value.x - x) * (nearest.value.x - x) + (nearest.value.y - y) * (nearest.value.y - y)
                    assertEquals("($x, $y)", dNear, dHit, 1e-3f)
                    checked++
                }
                x += 0.13f
            }
            y += 0.11f
        }
        assertTrue(checked > 10_000)
    }

    @Test
    fun whiteInTheCenterHueByAngleDarkerOutward() {
        assertEquals(PickerColors.pack(255, 255, 255), cells[center].color)
        // Red straight down, cyan straight up.
        val down = PickerColors.toOklch(cells[swatchAt(0f, 6f)].color)
        assertTrue("hue ${down[2]}", down[2] in 15f..45f)
        assertTrue(PickerColors.toOklch(cells[swatchAt(0f, -6f)].color)[2] in 180f..240f)
        // Each ring darker on average than the one inside it.
        val byRing = cells.filter { it.kind == Kind.SWATCH }.groupBy { ring(it) }.toSortedMap()
        val lightness = byRing.values.map { ring -> ring.map { PickerColors.toOklch(it.color)[0] }.average() }
        for (i in 1 until lightness.size) assertTrue("ring $i", lightness[i] < lightness[i - 1])
        // Ring 1 pale, ring 4 vivid.
        val chroma = byRing.values.map { ring -> ring.map { PickerColors.toOklch(it.color)[1] }.average() }
        assertTrue(chroma[1] < 0.06)
        assertTrue(chroma[4] > 0.12)
    }

    private fun ring(c: HexLayout.Cell): Int {
        val r = Math.round(c.y / HexLayout.ROW)
        val q = Math.round(c.x / HexLayout.PITCH - r / 2f)
        return maxOf(abs(q), abs(r), abs(q + r))
    }

    @Test
    fun everySwatchDiffersAndWhiteMarksTheCenter() {
        for (kind in listOf(Kind.SWATCH, Kind.GRAY)) {
            val colors = cells.filter { it.kind == kind }.map { it.color }
            assertEquals(colors.size, colors.toSet().size)
        }
        // The first gray is white too; the center is the one marked.
        assertEquals(center, layout.indexOf(PickerColors.pack(255, 255, 255)))
    }

    @Test
    fun graysRunFromWhiteToBlack() {
        val grays = cells.filter { it.kind == Kind.GRAY }
        assertEquals(PickerColors.pack(255, 255, 255), grays.first().color)
        assertEquals(PickerColors.pack(0, 0, 0), grays.last().color)
        for (i in 1 until grays.size) {
            val c = grays[i].color
            assertTrue(PickerColors.red(c) == PickerColors.green(c) && PickerColors.green(c) == PickerColors.blue(c))
            assertTrue(PickerColors.luminance(c) < PickerColors.luminance(grays[i - 1].color))
            // Zigzag: each gray is a neighbor of the next.
            val d = sqrt((grays[i].x - grays[i - 1].x).let { it * it } + (grays[i].y - grays[i - 1].y).let { it * it })
            assertEquals(HexLayout.PITCH, d, 1e-4f)
        }
    }

    @Test
    fun aStripOfOfferedColorsIsPickableAndEmptyGivesNone() {
        assertNull(HexLayout.strip(IntArray(0)))
        val strip = HexLayout.strip(intArrayOf(0x112233, PickerColors.pack(200, 10, 10)))!!
        assertEquals(2, strip.cells.size)
        assertEquals(PickerColors.pack(0x11, 0x22, 0x33), strip.cells[0].color)
        assertEquals(1, strip.hit(strip.cells[1].x, strip.cells[1].y))
        assertEquals(1, strip.indexOf(PickerColors.pack(200, 10, 10)))
        assertEquals(-1, strip.indexOf(PickerColors.pack(1, 2, 3)))
    }
}
