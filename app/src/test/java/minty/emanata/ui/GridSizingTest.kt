package minty.emanata.ui

import org.junit.Assert.assertEquals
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
}
