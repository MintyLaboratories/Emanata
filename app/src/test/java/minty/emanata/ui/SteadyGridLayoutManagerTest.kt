package minty.emanata.ui

import android.app.Application
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The grid stays on the row it shows however often it is laid out, and still follows its list's changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SteadyGridLayoutManagerTest {

    private val items = (0 until 60).toMutableList()

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(View(parent.context)) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            holder.itemView.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ROW)
        }
    }

    private val layout = SteadyGridLayoutManager(ApplicationProvider.getApplicationContext(), 3)

    private val grid = RecyclerView(ApplicationProvider.getApplicationContext()).also {
        it.setPadding(0, PAD, 0, PAD)
        it.clipToPadding = false
        it.layoutManager = layout
        it.adapter = adapter
    }

    private fun layOut(times: Int = 1) = repeat(times) {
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

    private companion object {
        const val PAD = 10
        const val ROW = 100
    }
}
