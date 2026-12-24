package minty.emanata.ui

import android.app.Application
import android.os.Parcel
import android.os.Parcelable
import android.view.View
import android.view.ViewGroup
import androidx.core.os.ParcelCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The grid stays on the row it shows however often it is laid out, or saved and made anew with other columns and back, and still follows its list's changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SteadyGridLayoutManagerTest {

    private val items = (0 until 60).toMutableList()

    private inner class Cells(private val row: Int = ROW) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(View(parent.context)) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            holder.itemView.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row)
        }
    }

    private val adapter = Cells()

    private val layout = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 3)

    private val grid = gridOf(layout, adapter)

    private fun gridOf(layout: SteadyGridLayoutManager, adapter: Cells) = RecyclerView(ApplicationProvider.getApplicationContext()).also {
        it.setPadding(0, PAD, 0, PAD)
        it.clipToPadding = false
        it.layoutManager = layout
        it.adapter = adapter
    }

    private fun layOut(times: Int = 1, grid: RecyclerView = this.grid) = repeat(times) {
        grid.requestLayout()
        grid.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(4 * ROW, View.MeasureSpec.EXACTLY))
        grid.layout(0, 0, 300, 4 * ROW)
    }

    /** The item shown first and where its row starts. */
    private fun place(): Pair<Int, Int> = layout.findFirstVisibleItemPosition().let { items[it] to layout.findViewByPosition(it)!!.top }

    private fun scrollTo(position: Int) {
        grid.scrollToPosition(position)
        layOut()
        assertEquals(position to PAD, place())
    }

    @Test
    fun aRowScrolledToStaysAtTheTop() {
        scrollTo(30)
        layOut(times = 12)
        assertEquals(30 to PAD, place())
    }

    @Test
    fun aRowScrolledUpToStaysAtTheTop() {
        scrollTo(30)
        scrollTo(15)
        layOut(times = 12)
        assertEquals(15 to PAD, place())
    }

    @Test
    fun cellsChangedOrAddedAboveLeaveTheRowInPlace() {
        scrollTo(30)
        adapter.notifyItemChanged(31)
        layOut(times = 2)
        assertEquals(30 to PAD, place())
        items.addAll(0, listOf(-3, -2, -1))
        adapter.notifyItemRangeInserted(0, 3)
        layOut(times = 2)
        assertEquals(30 to PAD, place())
    }

    @Test
    fun withEveryRowInViewRemovedTheOnesAboveShow() {
        scrollTo(30)
        items.subList(30, 60).clear()
        adapter.notifyItemRangeRemoved(30, 30)
        layOut(times = 2)
        assertEquals(29, layout.findLastVisibleItemPosition())
        assertEquals(4 * ROW - PAD, layout.findViewByPosition(29)!!.bottom)
    }

    /** [state] as it comes back when the app was stopped meanwhile. */
    private fun parceled(state: Parcelable): Parcelable {
        val parcel = Parcel.obtain()
        parcel.writeParcelable(state, 0)
        parcel.setDataPosition(0)
        return ParcelCompat.readParcelable(parcel, javaClass.classLoader, Parcelable::class.java)!!.also { parcel.recycle() }
    }

    /** The grid of [columns], its rows [row] high, made anew from the place [from] saved: the items of its first row in view and where that row starts. */
    private fun turned(columns: Int, row: Int = ROW, from: SteadyGridLayoutManager = layout): Triple<IntRange, Int, SteadyGridLayoutManager> {
        val next = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), columns)
        val state = parceled(from.onSaveInstanceState()!!)
        val made = gridOf(next, Cells(row))
        next.onRestoreInstanceState(state)
        layOut(grid = made)
        val first = next.findFirstVisibleItemPosition()
        val top = next.findViewByPosition(first)!!.top
        layOut(times = 12, grid = made)
        assertEquals(first to top, next.findFirstVisibleItemPosition() to next.findViewByPosition(first)!!.top)
        return Triple(first until first + columns, top, next)
    }

    @Test
    fun aGridOfOtherColumnsComesBackToTheFirstItemInView() {
        scrollTo(30)
        // The row scrolled past stays laid out under the top padding.
        grid.scrollBy(0, ROW)
        assertEquals(30 to PAD - ROW, layout.getPosition(layout.getChildAt(0)!!) to layout.getChildAt(0)!!.top)
        assertEquals(33 to PAD, place())
        for (columns in 2..7) {
            val (shown, top) = turned(columns)
            assertTrue("$columns columns: $shown", 33 in shown)
            assertEquals("$columns columns", PAD, top)
        }
    }

    @Test
    fun turnedThereAndBackTheGridIsWhereItWas() {
        items.addAll(60 until 240)
        scrollTo(42)
        grid.scrollBy(0, ROW / 4)
        for ((columns, row) in listOf(5 to ROW, 6 to ROW, 9 to ROW, 5 to ROW / 5, 2 to ROW * 2)) {
            var last = layout
            repeat(3) {
                val there = turned(columns, row, last)
                assertTrue("$columns columns: ${there.first}", 42 in there.first)
                val back = turned(3, from = there.third)
                assertEquals("$columns columns", 42..44 to PAD - ROW / 4, back.first to back.second)
                last = back.third
            }
        }
        // At the end of the list, where a row above comes first.
        grid.scrollToPosition(237)
        layOut()
        val place = place()
        val wide = turned(9).third
        val back = turned(3, from = wide)
        assertEquals(place, back.first.first to back.second)
    }

    @Test
    fun aGridScrolledOrChangedAboveOnceTurnedIsSavedWhereItIsThen() {
        scrollTo(24)
        grid.scrollBy(0, ROW)
        val scrolled = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 5)
        val made = gridOf(scrolled, Cells())
        scrolled.onRestoreInstanceState(layout.onSaveInstanceState())
        layOut(grid = made)
        assertEquals(25, scrolled.findFirstVisibleItemPosition())
        made.scrollBy(0, ROW)
        made.scrollBy(0, -ROW)
        // Scrolled to the row of 25: that is the place now, not 27.
        assertEquals(24..26 to PAD, turned(3, from = scrolled).let { (shown, top) -> shown to top })

        val cells = Cells()
        val changed = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 5)
        val other = gridOf(changed, cells)
        changed.onRestoreInstanceState(layout.onSaveInstanceState())
        layOut(grid = other)
        // Items after it leave the place as it was.
        items += 60
        cells.notifyItemInserted(60)
        layOut(grid = other)
        assertEquals(27..29 to PAD, turned(3, from = changed).let { (shown, top) -> shown to top })
        items.addAll(0, (-5..-1).toList())
        cells.notifyItemRangeInserted(0, 5)
        layOut(grid = other)
        assertEquals(25, items[changed.findFirstVisibleItemPosition()])
        assertEquals(25, items[turned(5, from = changed).first.first])
    }

    @Test
    fun aPlaceAskedForBeforeTheGridIsLaidOutWins() {
        scrollTo(30)
        val next = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 3)
        val made = gridOf(next, Cells())
        next.onRestoreInstanceState(layout.onSaveInstanceState())
        made.scrollToPosition(45)
        layOut(grid = made)
        assertEquals(45, next.findFirstVisibleItemPosition())
        assertEquals(45..47 to PAD, turned(3, from = next).let { (shown, top) -> shown to top })
    }

    @Test
    fun savingThePlaceLeavesTheGridAsItIs() {
        scrollTo(30)
        grid.scrollBy(0, ROW)
        val cells = { (0 until layout.childCount).map { layout.getChildAt(it)!! to layout.getChildAt(it)!!.top } }
        val before = cells()
        layout.onSaveInstanceState()
        assertEquals(before, cells())
        grid.scrollBy(0, -ROW)
        assertEquals(30 to PAD, place())
    }

    @Test
    fun aRowPartlyInViewStillShowsWhereRowsAreLower() {
        scrollTo(15)
        grid.scrollBy(0, ROW * 4 / 5)
        assertEquals(15 to PAD - ROW * 4 / 5, place())
        assertEquals(15..19 to PAD - ROW * 4 / 5, turned(5).let { (shown, top) -> shown to top })
        assertEquals(15..19 to PAD, turned(5, row = ROW / 2).let { (shown, top) -> shown to top })
        // Saved again before anything was laid out, the place is the same.
        val waiting = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 3)
        waiting.onRestoreInstanceState(layout.onSaveInstanceState())
        assertEquals(15..19 to PAD, turned(5, row = ROW / 2, from = waiting).let { (shown, top) -> shown to top })
    }

    private companion object {
        const val PAD = 10
        const val ROW = 100
    }
}
