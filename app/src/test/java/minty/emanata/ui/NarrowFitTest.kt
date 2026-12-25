package minty.emanata.ui

import minty.emanata.data.ToolbarButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The arithmetic of the phone layouts: toolbar room, titles, path, selection bar, name breaks and rows under the floating button. */
class NarrowFitTest {
    private val all = ToolbarButton.entries.toList()

    @Test
    fun sortAndFilterShareAButtonOnlyWithoutRoomForATitle() {
        for (width in listOf(320, 360, 411, 435)) assertTrue("$width", ToolbarRoom.sharesSortAndFilter(all, width, 1f))
        for (width in listOf(436, 600, 924, 1480)) assertFalse("$width", ToolbarRoom.sharesSortAndFilter(all, width, 1f))
        // Large text needs more room; a tablet has it at any size.
        assertTrue(ToolbarRoom.sharesSortAndFilter(all, 480, 1.3f))
        assertFalse(ToolbarRoom.sharesSortAndFilter(all, 924, 2f))
        // Fewer buttons leave more.
        assertFalse(ToolbarRoom.sharesSortAndFilter(listOf(ToolbarButton.SORT, ToolbarButton.FILTER), 360, 1f))
    }

    @Test
    fun oneOfTheTwoHasNothingToShare() {
        assertFalse(ToolbarRoom.sharesSortAndFilter(all - ToolbarButton.FILTER, 320, 2f))
        assertFalse(ToolbarRoom.sharesSortAndFilter(all - ToolbarButton.SORT, 320, 2f))
    }

    /** A title [chars] letters long, 10 px each, 24 px high, that wraps wherever two lines hold it. */
    private fun title(chars: Int, width: Int, height: Int = 64, textScale: Float = 1f, two: Boolean = true) =
        TitleFit.pick(chars * 10f, 24f, width, height, textScale, two) { chars * 10f * it <= 2 * width }

    @Test
    fun aTitleShrinksALittleThenTakesTwoLinesThenIsCut() {
        assertEquals(TitleFit.Fit(1f, 1), title(10, 100))
        assertEquals(TitleFit.Fit(0.9f, 1), title(11, 100))
        assertEquals(TitleFit.Fit(0.8f, 2), title(20, 100))
        assertEquals(TitleFit.Fit(0.8f, 2), title(60, 100))
        // With a subtitle there is no second line.
        assertEquals(1, title(20, 100, two = false).lines)
    }

    @Test
    fun largeTextShrinksToItsNormalSizeBeforeItIsCut() {
        val fit = title(30, 100, textScale = 2f)
        assertEquals(2, fit.lines)
        assertTrue("$fit", 30 * 10f * fit.scale <= 200)
        // Never under 0.8 of its size at normal text.
        assertEquals(0.4f, title(99, 100, textScale = 2f).scale, 0.001f)
    }

    @Test
    fun aTitleStaysWithinTheBarsHeight() {
        val fit = title(20, 100, height = 30, textScale = 2f)
        assertTrue("$fit", fit.lines * 24f * fit.scale <= 30)
        assertTrue(title(5, 100, height = 20, textScale = 2f, two = false).scale * 24f <= 20)
    }

    private fun crumbs(vararg widths: Int, current: Int = widths.lastIndex, room: Int, ahead: Int = 0) =
        CrumbFit.of(widths.toList(), current, room, separator = 10, more = 20, ahead = ahead)

    @Test
    fun crumbsAreLeftOutWholeFromTheStart() {
        assertEquals(CrumbFit.Fit(0, null), crumbs(50, 50, 50, room = 180))
        assertEquals(CrumbFit.Fit(1, null), crumbs(50, 50, 50, room = 179))
        assertEquals(CrumbFit.Fit(2, null), crumbs(50, 50, 50, room = 139))
    }

    @Test
    fun theFolderShownIsCutOnlyWhenItAloneIsTooWide() {
        assertEquals(CrumbFit.Fit(2, null), crumbs(50, 50, 50, room = 80))
        assertEquals(CrumbFit.Fit(2, 49), crumbs(50, 50, 50, room = 79))
        assertEquals(CrumbFit.Fit(0, 90), crumbs(500, room = 100))
        assertEquals(CrumbFit.Fit(0, null), crumbs(room = 100, current = -1))
    }

    @Test
    fun crumbsAheadKeepTheirPeek() {
        assertEquals(CrumbFit.Fit(0, null), crumbs(50, 50, 50, current = 1, room = 140, ahead = 20))
        assertEquals(CrumbFit.Fit(1, null), crumbs(50, 50, 50, current = 1, room = 139, ahead = 20))
        // Alone and too wide, the current one takes their space.
        assertEquals(CrumbFit.Fit(1, null), crumbs(50, 50, 50, current = 1, room = 80, ahead = 20))
    }

    @Test
    fun theBarsButtonsShareTheWindow() {
        assertEquals(BarFit.Fit(64, 1f), BarFit.of(7, 700, 64, 44f, 4, 1f))
        // Room for wider names: wider buttons.
        assertEquals(BarFit.Fit(92, 1f), BarFit.of(7, 700, 64, 88f, 4, 2f))
        assertEquals(BarFit.Fit(50, 1f), BarFit.of(7, 350, 64, 44f, 4, 1f))
        // Too narrow for the names: smaller, down to 0.8 of their size at normal text, then none.
        assertEquals(46f / 52f, BarFit.of(7, 350, 64, 52f, 4, 1f).scale, 0.001f)
        assertEquals(0f, BarFit.of(7, 350, 64, 60f, 4, 1f).scale, 0f)
        assertEquals(46f / 88f, BarFit.of(7, 350, 64, 88f, 4, 2f).scale, 0.001f)
    }

    @Test
    fun aNameOfTheBarIsAsWideAsItsLongerLineOfTwo() {
        fun width(name: String, vararg breaks: Int) = BarFit.twoLines(name, breaks.toList()) { it.length.toFloat() }
        assertEquals(6f, width("Change name", 7), 0f)
        assertEquals("the best of the breaks", 6f, width("To the top up", 3, 7, 11), 0f)
        assertEquals("one word stays whole", 6f, width("Rename"), 0f)
    }

    /** [name]'s breaks in a line of [width] letters, each shown as "|". */
    private fun marked(name: String, width: Int) = NameBreaks.mark(name, width.toFloat()) { it.length.toFloat() }.replace(NameBreaks.BREAK, '|')

    @Test
    fun onlyWordsWiderThanTheLineGetBreaks() {
        assertEquals("Annual|2013|.cbz", marked("Annual2013.cbz", 12))
        assertEquals("Annual2013.cbz", marked("Annual2013.cbz", 14))
        assertEquals("Harbor Light|Keepers_|v|01|.cbz", marked("Harbor LightKeepers_v01.cbz", 12))
        assertEquals("Harbor 12.cbz", marked("Harbor 12.cbz", 8))
        assertEquals("", marked("", 8))
    }

    @Test
    fun aCutWordGetsItsHyphenWhereItFits() {
        assertEquals("Extraordi-\nnary", NameBreaks.spellOut("Extraordinary", 9) { it.length <= 10 })
        assertEquals("Extraordi\nnary", NameBreaks.spellOut("Extraordinary", 9) { it.length <= 9 })
        assertEquals("Harbor\nLight", NameBreaks.spellOut("Harbor Light", 7) { true })
        assertEquals("Annual2013\n.cbz", NameBreaks.spellOut("Annual2013.cbz", 10) { true })
        assertEquals("Short", NameBreaks.spellOut("Short", 5) { true })
    }

    /** True when no row [height] high has its last [text] px between [from] and [to]. */
    private fun clear(height: Int, text: Int, from: Int, to: Int, top: Int) =
        (1..20).none { row -> val end = top + row * height; end > from && end - text < to }

    @Test
    fun rowsKeepTheirTextOutFromUnderTheButton() {
        var moved = 0
        for (from in 100..900 step 7) {
            val height = GridSizing.clearHeight(250, 60, from, from + 64) { 20 }
            if (height == 0) continue
            moved++
            assertFalse("only when needed, at $from", clear(250, 60, from, from + 64, 20))
            assertTrue("$height at $from", clear(height, 60, from, from + 64, 20))
            assertTrue("$height at $from", height in 188..312)
            // The nearest one.
            val change = kotlin.math.abs(height - 250)
            for (d in 0 until change) assertFalse("$d nearer at $from", clear(250 - d, 60, from, from + 64, 20) || clear(250 + d, 60, from, from + 64, 20))
        }
        assertTrue("$moved", moved > 20)
    }

    @Test
    fun rowsAlreadyClearOrPastHelpKeepTheirHeight() {
        assertEquals(0, GridSizing.clearHeight(250, 60, 300, 340) { 0 })
        assertEquals(0, GridSizing.clearHeight(100, 90, 50, 400) { 0 })
        assertEquals(0, GridSizing.clearHeight(0, 60, 300, 340) { 0 })
    }

    @Test
    fun largerTextGetsFewerColumnsOnlyWhenAutomatic() {
        assertEquals(3, GridSizing.columns(0, 411f))
        assertEquals(2, GridSizing.columns(0, 411f, 1.3f))
        assertEquals(2, GridSizing.columns(0, 360f, 2f))
        assertEquals(4, GridSizing.columns(4, 360f, 2f))
    }
}
