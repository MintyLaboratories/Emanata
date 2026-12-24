package minty.emanata.ui

import minty.emanata.data.CoverShape
import minty.emanata.data.ListDensity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverGeometryTest {

    @Test
    fun aTallCellFitsTheShapeByWidth() {
        assertArrayEquals(intArrayOf(200, 300), CoverGeometry.box(200, 400, 2f / 3f))
    }

    @Test
    fun aWideCellFitsTheShapeByHeight() {
        assertArrayEquals(intArrayOf(200, 300), CoverGeometry.box(500, 300, 2f / 3f))
        assertArrayEquals(intArrayOf(225, 300), CoverGeometry.box(500, 300, 3f / 4f))
    }

    @Test
    fun theCellShapeTakesTheWholeCell() {
        assertArrayEquals(intArrayOf(500, 300), CoverGeometry.box(500, 300, 0f))
    }

    @Test
    fun aFreeHeightFollowsTheShape() {
        assertEquals(300, CoverGeometry.freeHeight(200, 2f / 3f, 999))
        assertEquals(999, CoverGeometry.freeHeight(200, 0f, 999))
    }

    @Test
    fun aBookmarkPageTakesEightyPercent() {
        assertArrayEquals(intArrayOf(80, 120), minty.emanata.data.CoverArt.pageBox(100, 150))
        assertArrayEquals(intArrayOf(1, 1), minty.emanata.data.CoverArt.pageBox(1, 1))
    }

    @Test
    fun listThumbnailsKeepTodaysNormalSlot() {
        // Today's 54 x 72 dp slot is Normal with the cell's shape.
        assertArrayEquals(intArrayOf(54, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.AUTO))
        assertArrayEquals(intArrayOf(54, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.DIGITAL))
        assertArrayEquals(intArrayOf(48, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.STANDARD))
        assertArrayEquals(intArrayOf(32, 48), CoverGeometry.listBoxDp(ListDensity.COMPACT, CoverShape.STANDARD))
        assertArrayEquals(intArrayOf(80, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.STANDARD))
        assertArrayEquals(intArrayOf(86, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.MANGA))
        assertArrayEquals(intArrayOf(120, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.SQUARE))
    }

    @Test
    fun densityStepsGrowFromTinyToHugeWithLargeAtStepThree() {
        val heights = ListDensity.entries.map { CoverGeometry.listHeightDp(it) }
        assertEquals(6, heights.size)
        assertEquals(heights.sorted().distinct(), heights)
        assertEquals(ListDensity.TINY, ListDensity.ofStep(0))
        assertEquals(3, ListDensity.LARGE.step)
        assertEquals(ListDensity.HUGE, ListDensity.ofStep(5))
        assertEquals(ListDensity.HUGE, ListDensity.ofStep(9))
        assertEquals(ListDensity.TINY, ListDensity.ofStep(-1))
        // Stored keys survive, so earlier choices keep their size.
        for (d in ListDensity.entries) assertEquals(d, ListDensity.of(d.key))
        assertEquals(ListDensity.NORMAL, ListDensity.of("unknown"))
    }
}
