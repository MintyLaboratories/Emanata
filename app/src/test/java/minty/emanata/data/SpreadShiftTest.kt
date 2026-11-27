package minty.emanata.data

import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Spreads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shift as a spread choice at the start of the first run, and how the pages after it pair on. */
class SpreadShiftTest {

    private val portrait = intArrayOf(1300, 2000)
    private val wide = intArrayOf(2620, 2000)

    private fun pages(vararg stems: String) = stems.map { "$it.jpg" }

    private fun numbered(count: Int) = (1..count).map { "page%02d.jpg".format(it) }

    /** Pairing options with the shown [choices] over [base]. */
    private fun options(base: Spreads.Options = Spreads.Options()): (SpreadOverrides) -> Spreads.Options =
        { c -> base.copy(alone = base.alone + c.alone, paired = c.paired) }

    /** The screens of [paths] as `[a|b][c]…` by stem, with the shown [choices]. */
    private fun screens(a: Spreads.Analysis, paths: List<String>, choices: SpreadOverrides, base: Spreads.Options = Spreads.Options()) =
        Spreads.pair(a, options(base)(choices)).joinToString("") { view -> view.joinToString("|", "[", "]") { paths[it].removeSuffix(".jpg") } }

    @Test
    fun shiftingShowsTheFirstPageOfTheRunAloneAndThePagesAfterPairOn() {
        val paths = numbered(7)
        val a = Spreads.classify(paths)
        val shift = SpreadShift(a, options())
        assertTrue(shift.available)
        assertEquals("[page01][page02|page03][page04|page05][page06|page07]", screens(a, paths, SpreadOverrides()))
        assertFalse(shift.isShifted(SpreadOverrides()))
        val on = shift.shifting(SpreadOverrides(), true)
        assertEquals(SpreadOverrides(alone = setOf(1)), on)
        assertEquals("[page01][page02][page03|page04][page05|page06][page07]", screens(a, paths, on))
        assertTrue(shift.isShifted(on))
        assertEquals(on, shift.shifting(on, true))
        assertEquals(SpreadOverrides(), shift.shifting(on, false))
    }

    @Test
    fun whereSeamsHoldTheRunTheNextPageIsPairedWithTheOneAfter() {
        val paths = numbered(9)
        val a = Spreads.classify(paths)
        // page02 runs on into page03 and page04 into page05: shown alone, page02 would leave page03 alone too.
        val match = SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.9)
        val base = Spreads.Options(seams = List(paths.size) { if (it == 1 || it == 3) match else null }, visited = setOf(0))
        val shift = SpreadShift(a, options(base))
        assertEquals("[page01][page02|page03][page04|page05][page06|page07][page08|page09]", screens(a, paths, SpreadOverrides(), base))
        assertEquals("[page01][page02][page03][page04|page05][page06|page07][page08|page09]", screens(a, paths, SpreadOverrides(alone = setOf(1)), base))
        val on = shift.shifting(SpreadOverrides(), true)
        assertEquals(SpreadOverrides(paired = setOf(2)), on)
        assertEquals("[page01][page02][page03|page04][page05|page06][page07|page08][page09]", screens(a, paths, on, base))
        assertTrue(shift.isShifted(on))
        assertEquals(SpreadOverrides(), shift.shifting(on, false))
    }

    @Test
    fun aRunStartingAloneGetsItsFirstPagePairedAndRunsAfterABreakStayAsTheyWere() {
        // The filename spread votes even left pages: page01 stands alone.
        val paths = pages("page00", "page01", "page02", "page03", "page04-05", "page06", "page07")
        val a = Spreads.classify(paths)
        val shift = SpreadShift(a, options())
        assertEquals("[page00][page01][page02|page03][page04-05][page06|page07]", screens(a, paths, SpreadOverrides()))
        val on = shift.shifting(SpreadOverrides(), true)
        assertEquals(SpreadOverrides(paired = setOf(1)), on)
        assertEquals("[page00][page01|page02][page03][page04-05][page06|page07]", screens(a, paths, on))
        assertTrue(shift.isShifted(on))
        assertEquals(SpreadOverrides(), shift.shifting(on, false))
    }

    @Test
    fun aRunOfTwoPagesShowsItsFirstPageAlone() {
        val paths = numbered(7)
        val a = Spreads.classify(paths, paths.map { if (it == "page04.jpg") wide else portrait })
        val shift = SpreadShift(a, options())
        assertEquals("[page01][page02|page03][page04][page05|page06][page07]", screens(a, paths, SpreadOverrides()))
        val on = shift.shifting(SpreadOverrides(), true)
        assertEquals(SpreadOverrides(alone = setOf(1)), on)
        assertEquals("[page01][page02][page03][page04][page05|page06][page07]", screens(a, paths, on))
    }

    @Test
    fun notShiftingKeepsTheChoicesElsewhere() {
        val paths = numbered(9)
        val shift = SpreadShift(Spreads.classify(paths), options())
        assertEquals(SpreadOverrides(alone = setOf(5)), shift.shifting(SpreadOverrides(alone = setOf(1, 5)), false))
        // A pair chosen on the run's second page shifts it too, and goes with it.
        assertTrue(shift.isShifted(SpreadOverrides(paired = setOf(2, 6))))
        assertEquals(SpreadOverrides(paired = setOf(6)), shift.shifting(SpreadOverrides(paired = setOf(2, 6)), false))
    }

    @Test
    fun aBookWithoutARunHasNothingToShift() {
        val paths = numbered(6)
        val shift = SpreadShift(Spreads.classify(paths, paths.map { wide }), options())
        assertFalse(shift.available)
        assertEquals(SpreadOverrides(), shift.shifting(SpreadOverrides(), true))
        assertFalse(shift.isShifted(SpreadOverrides(alone = setOf(1))))
    }

    @Test
    fun choicesAreKeptByBookPage() {
        // Book page 1 is hidden: page shown 1 is book page 2.
        val paths = pages("page01", "page03", "page04", "page05", "page06", "page07", "page08")
        val hidden = setOf(1)
        val shift = SpreadShift(Spreads.classify(paths), options(), { it.shown(hidden) }) { if (it >= 1) it + 1 else it }
        val on = shift.shifting(SpreadOverrides(), true)
        assertEquals(SpreadOverrides(alone = setOf(2)), on)
        assertTrue(shift.isShifted(on))
        assertFalse(shift.isShifted(SpreadOverrides(alone = setOf(1))))
    }
}
