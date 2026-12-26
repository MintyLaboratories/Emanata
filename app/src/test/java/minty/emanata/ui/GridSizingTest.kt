package minty.emanata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GridSizingTest {

    @Test
    fun explicitColumnsWin() {
        assertEquals(4, GridSizing.columns(4, 300f))
        assertEquals(2, GridSizing.columns(2, 1200f))
    }

    @Test
    fun autoColumnsFollowWidth() {
        assertEquals(3, GridSizing.columns(0, 360f))
        assertEquals(6, GridSizing.columns(0, 924f))
    }

    @Test
    fun autoColumnsStayInRange() {
        assertEquals(2, GridSizing.columns(0, 100f))
        assertEquals(6, GridSizing.columns(0, 2000f))
    }

    @Test
    fun rowsChangeTheLeastThatClearsTheirTexts() {
        // Texts from 50 to 10 px above a row's end; the button from 400 to 460.
        fun clearing(natural: Int, above: Int = 0) = GridSizing.clearing(natural, 50, 10, 400, 460) { above }
        assertEquals("the second row's end above the button", 0, clearing(200))
        assertEquals("shorter: two rows end at 410", -5, clearing(210))
        assertEquals("taller: two rows end at 510", 5, clearing(250))
        assertEquals("a header counts", -5, clearing(200, above = 20))
        assertEquals("no texts", 0, GridSizing.clearing(210, 10, 10, 400, 460) { 0 })
        assertEquals("no button", 0, GridSizing.clearing(210, 50, 10, 400, 400) { 0 })
    }

    @Test
    fun rowsClearTheButtonOrStay() {
        for (natural in 120..500 step 7) for (from in 100..700 step 13) for (header in listOf(0, 72)) {
            val change = GridSizing.clearing(natural, 60, 8, from, from + 64) { header }
            assertTrue("$natural, $from: $change", change in -natural / 3..natural / 3)
            fun clear(height: Int) = (0..20).none { row -> (header + (row + 1) * height).let { it - 60 < from + 64 && it - 8 > from } }
            if (change != 0) assertTrue("$natural, $from: $change", clear(natural + change) && !clear(natural))
            else assertTrue("$natural, $from", clear(natural) || (1..natural / 3 - 1).none { clear(natural - it) || clear(natural + it) })
        }
    }

    @Test
    fun aSectionsHeaderCountsFromTheRowItComesBefore() {
        val sections = listOf(4, 0, 2)
        assertEquals(listOf(1, 1, 3, 3), (0..3).map { GridSizing.headersAbove(it, sections, 3) })
        assertEquals(0, GridSizing.headersAbove(2, emptyList(), 3))
    }
}
