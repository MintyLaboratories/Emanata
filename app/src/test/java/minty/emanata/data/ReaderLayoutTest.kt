package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Layout × direction: only top to bottom reads as one column. */
class ReaderLayoutTest {

    @Test
    fun leftAndRightAlwaysPage() {
        assertEquals("paged", ReaderLayout.shownMode("continuous", "ltr"))
        assertEquals("paged", ReaderLayout.shownMode("continuous", "rtl", sliced = true))
        assertEquals("continuous", ReaderLayout.shownMode("continuous", "ttb"))
        assertEquals("paged", ReaderLayout.shownMode("paged", "ttb"))
    }

    @Test
    fun detectedSlicesShowAsOneColumn() {
        assertEquals("continuous", ReaderLayout.shownMode("paged", "ttb", sliced = true))
    }

    @Test
    fun continuousTurnsTopToBottomAndPagedTurnsBack() {
        for (dir in listOf("ltr", "rtl")) {
            val strip = ReaderLayout(dir = dir).withMode("continuous")
            assertEquals(ReaderLayout("continuous", "ttb", pagedDir = dir), strip)
            assertEquals(ReaderLayout(dir = dir), strip.withMode("paged"))
        }
        // Read top to bottom before, it still is after.
        val upright = ReaderLayout(dir = "ttb")
        assertEquals(upright, upright.withMode("continuous").withMode("paged"))
    }

    @Test
    fun leftOrRightPickedInContinuousPages() {
        val strip = ReaderLayout(dir = "rtl").withMode("continuous")
        assertEquals(ReaderLayout(dir = "ltr"), strip.withDir("ltr"))
        assertEquals(strip, strip.withDir("ttb"))
        assertEquals(ReaderLayout(dir = "ttb"), ReaderLayout(dir = "rtl").withDir("ttb"))
    }

    @Test
    fun oddValuesFallBack() {
        assertEquals("paged", ReaderLayout.modeOf("longstrip"))
        assertEquals("paged", ReaderLayout.modeOf(null))
        assertEquals("ltr", ReaderLayout.dirOf("up"))
        assertEquals("ttb", ReaderLayout.dirOf("ttb"))
    }
}
