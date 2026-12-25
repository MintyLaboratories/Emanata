package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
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

    // ------------------------------------------------------------------ left to right and right to left

    /** Hebrew letters, short and long. */
    private val hebrew = "\u05E9\u05DC\u05D5\u05DD 12.cbz"
    private val longHebrew = List(14) { "\u05E9\u05DC\u05D5\u05DD" }.joinToString(" ") + " 12.cbz"

    private val still = listOf(TitleDisplay.SINGLE, TitleDisplay.MIDDLE, TitleDisplay.DOUBLE)

    private fun <V : View> V.towards(rtl: Boolean) = apply { layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR }

    private fun View.drawn(): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }

    private fun TitleView.drawnAt(width: Int): Bitmap {
        layout(0, 0, width, heightAt(width))
        return drawn()
    }

    /** The columns of text line [row] with anything drawn. */
    private fun Bitmap.ink(row: Int, high: Int = line): List<Int> =
        (0 until width).filter { x -> (row * high until minOf(height, (row + 1) * high)).any { getPixel(x, it) ushr 24 > 40 } }

    /** Fails unless the columns [ink] of [width] begin at the row's start. */
    private fun assertAtStart(what: String, ink: List<Int>, width: Int, rtl: Boolean) {
        assertTrue("$what: nothing drawn", ink.isNotEmpty())
        val off = if (rtl) width - 1 - ink.last() else ink.first()
        assertTrue("$what: $off px off the start, drawn at ${ink.first()}..${ink.last()} of $width", off <= EDGE)
    }

    @Test
    fun aTitleStandsAtTheRowsStartInBothDirections() {
        val clock = TitleClock(0.06f)
        for (rtl in listOf(false, true)) for (name in listOf("Short", hebrew)) for (mode in TitleDisplay.entries - TitleDisplay.HIDDEN) {
            val ink = view(name, mode).towards(rtl).apply { this.clock = clock }.drawnAt(300).ink(0)
            assertAtStart("$name, $mode, rtl $rtl", ink, 300, rtl)
            assertTrue("short of the row: $ink", ink.last() - ink.first() < 200)
        }
        for (rtl in listOf(false, true)) for (name in listOf(long, longHebrew)) for (mode in still) {
            val drawn = view(name, mode).towards(rtl).drawnAt(300)
            assertEquals(if (mode == TitleDisplay.DOUBLE) 2 * line else line, drawn.height)
            for (row in 0 until drawn.height / line) assertAtStart("$name, $mode, line $row, rtl $rtl", drawn.ink(row), 300, rtl)
        }
    }

    @Test
    @Config(qualifiers = "w924dp-h1480dp-mdpi")
    fun onATabletTooWrappedLinesStandAtTheRowsStart() {
        for (rtl in listOf(false, true)) for (name in listOf(long, longHebrew)) {
            val drawn = view(name, TitleDisplay.DOUBLE).towards(rtl).drawnAt(300)
            for (row in 0..1) assertAtStart("$name, line $row, rtl $rtl", drawn.ink(row), 300, rtl)
        }
    }

    @Test
    fun theDetailStaysClearOfTheTitleAtTheRowsEnd() {
        val clock = TitleClock(0.06f)
        val detail = "40/192"
        for (rtl in listOf(false, true)) for (name in listOf("Short", hebrew, long, longHebrew)) for (mode in TitleDisplay.entries - TitleDisplay.HIDDEN) {
            val what = "$name, $mode, rtl $rtl"
            val v = view(name, mode).towards(rtl).apply { this.clock = clock; this.detail = detail }
            val drawn = v.drawnAt(300)
            val ink = drawn.ink(drawn.height / line - 1)
            val wide = v.measureDetail(detail)
            // Counted from the row's end: the detail, the gap, the title.
            val fromEnd = if (rtl) ink else ink.map { 299 - it }.reversed()
            assertTrue("$what: no detail at the end", fromEnd.first() <= EDGE)
            assertTrue("$what: drawn between title and detail", fromEnd.none { it > wide + 1 && it < wide + 4 })
            assertTrue("$what: no title", fromEnd.last() > wide + 6)
        }
        val hidden = view(long, TitleDisplay.HIDDEN).towards(true).apply { this.detail = detail }.drawnAt(300).ink(0)
        assertTrue("alone at the end: $hidden", hidden.first() <= EDGE && hidden.last() < 100)
    }

    @Test
    fun aMovingRightToLeftTitleBeginsWithItsFirstWords() {
        val clock = TitleClock(0.06f)
        val cut = view(longHebrew, TitleDisplay.SINGLE).towards(true).drawnAt(300)
        for (mode in listOf(TitleDisplay.BOUNCE, TitleDisplay.MARQUEE)) {
            val moving = view(longHebrew, mode).towards(true).apply { this.clock = clock }
            val drawn = moving.drawnAt(300)
            assertTrue(moving.travelMs > 0)
            // Between the "…" of the one and the faded edge of the other.
            for (x in 150 until 285) for (y in 0 until line) assertEquals("$mode at $x, $y", (cut.getPixel(x, y) ushr 24).toFloat(), (drawn.getPixel(x, y) ushr 24).toFloat(), 8f)
        }
    }

    @Test
    @Config(qualifiers = "w924dp-h1480dp-mdpi")
    fun leftToRightTitlesDrawAsAPlainTextLayoutDoes() {
        // The theme's text appearance, as the view takes it when given none.
        val themed = context.obtainStyledAttributes(null, intArrayOf(android.R.attr.textAppearance))
        val appearance = themed.getResourceId(0, R.style.TextAppearance_Emanata_ItemTitle)
        themed.recycle()
        val probe = TextView(context).apply { setTextAppearance(appearance) }
        val paint = TextPaint(probe.paint).apply { isAntiAlias = true; color = probe.currentTextColor }
        fun plain(text: CharSequence, lines: Int): Bitmap {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 300).setIncludePad(false).setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).build()
            return Bitmap.createBitmap(300, layout.height, Bitmap.Config.ARGB_8888).also { layout.draw(Canvas(it)) }
        }
        for (name in listOf("Short", long)) {
            assertTrue(name, plain(TextUtils.ellipsize(name, paint, 300f, TextUtils.TruncateAt.END), 1).sameAs(view(name, TitleDisplay.SINGLE).drawnAt(300)))
            assertTrue(name, plain(TextUtils.ellipsize(name, paint, 300f, TextUtils.TruncateAt.MIDDLE), 1).sameAs(view(name, TitleDisplay.MIDDLE).drawnAt(300)))
            assertTrue(name, plain(name, 2).sameAs(view(name, TitleDisplay.DOUBLE).drawnAt(300)))
        }
    }

    @Test
    fun aTitleFollowsItsRowTurnedRound() {
        val v = view("Short", TitleDisplay.DOUBLE)
        assertAtStart("before", v.drawnAt(300).ink(0), 300, rtl = false)
        assertAtStart("turned", v.towards(true).drawnAt(300).ink(0), 300, rtl = true)
        assertAtStart("back", v.towards(false).drawnAt(300).ink(0), 300, rtl = false)
    }

    @Test
    fun listAndGridRowsHandTheirDirectionToTheTitle() {
        for (row in listOf(R.layout.item_book_list, R.layout.item_book_grid)) for (rtl in listOf(false, true)) {
            val parent = FrameLayout(context).towards(rtl)
            LayoutInflater.from(context).inflate(row, parent, true)
            val title = parent.findViewById<TitleView>(R.id.title).apply { text = "Ab" }
            parent.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
            assertAtStart("${context.resources.getResourceEntryName(row)}, rtl $rtl", title.drawn().ink(0, title.height), title.width, rtl)
        }
    }

    @Test
    fun theDetailsLineStandsUnderTheTitleInBothDirections() {
        for (row in listOf(R.layout.item_book_list, R.layout.item_book_grid)) for (rtl in listOf(true, false)) for (details in listOf("12 books", "42.1 MB", "Missing", hebrew)) {
            val parent = FrameLayout(context).towards(rtl)
            LayoutInflater.from(context).inflate(row, parent, true)
            val line = parent.findViewById<TextView>(R.id.subtitle).apply { text = details }
            parent.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            parent.layout(0, 0, parent.measuredWidth, parent.measuredHeight)
            assertAtStart("$details, ${context.resources.getResourceEntryName(row)}, rtl $rtl", line.drawn().ink(0, line.height), line.width, rtl)
        }
    }

    private companion object {
        /** How far (px) a letter's own margin may keep its ink from the edge. */
        const val EDGE = 4
    }

    @Test
    fun screenReadersHearTheDetailDrawnWithTheTitle() {
        val title = view("Short", TitleDisplay.HIDDEN).apply { detail = "Missing · 87 MB" }
        assertEquals("Short, Missing · 87 MB", title.contentDescription)
        title.detail = null
        assertEquals("Short", title.contentDescription)
    }
}
