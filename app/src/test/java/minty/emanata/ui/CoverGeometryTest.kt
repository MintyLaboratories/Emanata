package minty.emanata.ui

import minty.emanata.data.CoverShape
import minty.emanata.data.ListDensity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverGeometryTest {

    @Test
    fun aBookmarkPageTakesEightyPercent() {
        assertArrayEquals(intArrayOf(80, 120), minty.emanata.data.CoverArt.pageBox(100, 150))
        assertArrayEquals(intArrayOf(1, 1), minty.emanata.data.CoverArt.pageBox(1, 1))
    }

    @Test
    fun listThumbnailsKeepTodaysNormalSlot() {
        // Today's 54 x 72 dp slot is Normal with the Auto shape.
        assertArrayEquals(intArrayOf(54, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.AUTO, 800))
        assertArrayEquals(intArrayOf(54, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.DIGITAL, 800))
        assertArrayEquals(intArrayOf(48, 72), CoverGeometry.listBoxDp(ListDensity.NORMAL, CoverShape.STANDARD, 800))
        assertArrayEquals(intArrayOf(32, 48), CoverGeometry.listBoxDp(ListDensity.COMPACT, CoverShape.STANDARD, 800))
        assertArrayEquals(intArrayOf(80, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.STANDARD, 800))
        assertArrayEquals(intArrayOf(86, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.MANGA, 800))
        assertArrayEquals(intArrayOf(120, 120), CoverGeometry.listBoxDp(ListDensity.LARGE, CoverShape.SQUARE, 800))
    }

    @Test
    fun aListThumbnailTakesHalfAPhonesWidthAtMostAndKeepsItsShape() {
        fun huge(shape: CoverShape, windowDp: Int) = CoverGeometry.listBoxDp(ListDensity.HUGE, shape, windowDp)
        assertArrayEquals(intArrayOf(240, 240), huge(CoverShape.SQUARE, 800))
        assertArrayEquals(intArrayOf(180, 180), huge(CoverShape.SQUARE, 360))
        assertArrayEquals(intArrayOf(180, 240), huge(CoverShape.DIGITAL, 360))
        assertArrayEquals(intArrayOf(160, 240), huge(CoverShape.STANDARD, 360))
        assertArrayEquals(intArrayOf(160, 213), huge(CoverShape.AUTO, 320))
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
