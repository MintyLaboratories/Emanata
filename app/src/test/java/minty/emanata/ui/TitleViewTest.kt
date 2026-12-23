package minty.emanata.ui

import android.app.Application
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.TitleDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TitleViewTest {

    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)

    private val long = "The Extraordinary Adventures of a Very Long Title, Volume 12 (2014).cbz"

    private fun view(text: String, mode: TitleDisplay, reserve: Boolean = false) = TitleView(context).apply {
        this.text = text
        this.mode = mode
        this.reserve = reserve
    }

    private fun TitleView.heightAt(width: Int): Int {
        measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return measuredHeight
    }

    private val line get() = view("A", TitleDisplay.SINGLE).heightAt(300)

    @Test
    fun singleLineModesStayOneLine() {
        assertTrue(line > 0)
        for (mode in listOf(TitleDisplay.SINGLE, TitleDisplay.MIDDLE, TitleDisplay.BOUNCE, TitleDisplay.MARQUEE)) {
            assertEquals(mode.name, line, view(long, mode).heightAt(300))
        }
    }

    @Test
    fun doubleLineWrapsLongTitlesAndReservesInGrids() {
        assertEquals(2 * line, view(long, TitleDisplay.DOUBLE).heightAt(300))
        assertEquals(line, view("Short", TitleDisplay.DOUBLE).heightAt(300))
        assertEquals(2 * line, view("Short", TitleDisplay.DOUBLE, reserve = true).heightAt(300))
    }

    @Test
    fun aGridCellHoldsAnUnknownDetailsLine() {
        assertEquals(line, view(long, TitleDisplay.HIDDEN, reserve = true).apply { detail = "" }.heightAt(300))
        assertEquals(0, view(long, TitleDisplay.HIDDEN, reserve = true).heightAt(300))
    }

    @Test
    fun aHiddenTitleTakesNoSpace() {
        assertEquals(0, view(long, TitleDisplay.HIDDEN).heightAt(300))
        assertEquals(0, view(long, TitleDisplay.HIDDEN).apply { detail = "" }.heightAt(300))
    }

    @Test
    fun onlyOverflowingTitlesMove() {
        val clock = TitleClock(0.06f)
        val moving = view(long, TitleDisplay.BOUNCE).apply { this.clock = clock }
        moving.heightAt(300)
        assertTrue(moving.travelMs > 0)
        val still = view("Short", TitleDisplay.MARQUEE).apply { this.clock = clock }
        still.heightAt(300)
        assertEquals(0L, still.travelMs)
    }

    @Test
    fun aDenseDetailSitsBesideTheTitle() {
        val short = view("Short", TitleDisplay.DOUBLE).apply { detail = "40/192 · 87 MB" }
        assertEquals(line, short.heightAt(600))
        val wrapped = view(long, TitleDisplay.DOUBLE).apply { detail = "40/192 · 87 MB" }
        assertEquals(2 * line, wrapped.heightAt(300))
        for (mode in listOf(TitleDisplay.SINGLE, TitleDisplay.MIDDLE, TitleDisplay.HIDDEN)) {
            assertEquals(mode.name, line, view(long, mode).apply { detail = "12" }.heightAt(300))
        }
    }

    /** The narrowest width at which [text] fits one line. */
    private fun widthOf(text: String): Int = (1..2000).first { view(text, TitleDisplay.DOUBLE).heightAt(it) == line }

    private fun lines(text: String, width: Int) = view(text, TitleDisplay.DOUBLE).apply { heightAt(width) }.shownLines.map { it.replace("\u200B", "").trimEnd() }

    @Test
    fun aPhoneBreaksALongNameWhereItReadsWell() {
        val width = widthOf("Annual2013.cb")
        assertEquals(listOf("Annual2013", ".cbz"), lines("Annual2013.cbz", width))
        assertEquals("Annual2013.cbz", view("Annual2013.cbz", TitleDisplay.DOUBLE).contentDescription)
        // A cut title hyphenates its first line, and ends in "…" alone.
        val cut = lines("Extraordinary Transformations of the Lighthouse.cbz", widthOf("Extraordina"))
        assertEquals("Extraordi-", cut[0])
        assertTrue(cut[1], '-' !in cut[1])
    }

    @Test
    @Config(qualifiers = "w924dp-h1480dp")
    fun aTabletBreaksNamesAsBefore() {
        assertEquals(listOf("Annual2013.cb", "z"), lines("Annual2013.cbz", widthOf("Annual2013.cb")))
    }

    @Test
    fun aTitleFillingItsOnlyLinePutsTheDetailBelow() {
        // The narrowest width that fits the title on one line leaves no room beside it.
        var w = 50
        while (view("Twelve Letters", TitleDisplay.DOUBLE).heightAt(w) > line) w++
        val v = view("Twelve Letters", TitleDisplay.DOUBLE).apply { detail = "3/12" }
        assertEquals(2 * line, v.heightAt(w))
    }

    @Test
    fun movingTitlesScrollInTheSpaceLeftByTheDetail() {
        val clock = TitleClock(0.06f)
        val plain = view(long, TitleDisplay.BOUNCE).apply { this.clock = clock }
        val withDetail = view(long, TitleDisplay.BOUNCE).apply { this.clock = clock; detail = "40/192 · 87 MB" }
        plain.heightAt(300)
        withDetail.heightAt(300)
        assertTrue(withDetail.travelMs > plain.travelMs)
    }
}
