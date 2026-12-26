package minty.emanata.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.data.LibraryFilter
import minty.emanata.data.Prefs
import kotlin.math.roundToInt

/** One library tab's sort and filter in one popup, a page each: what the shared toolbar button opens. */
object SortFilterDialog {
    const val SORT = 0
    const val FILTER = 1

    /** [tab]'s sort and filter, on [page], not shown yet; [onPage] hears a page chosen, [onChange] each change written. */
    fun create(context: Context, prefs: Prefs, tab: String, page: Int, onPage: (Int) -> Unit, onChange: () -> Unit): AlertDialog {
        val pages = listOf(
            SortDialog.content(context, prefs, tab, onChange),
            FilterDialog.content(context, prefs, tab, onChange)
        ).map { ScrollView(context).apply { addView(it) } }
        val body = FrameLayout(context).apply {
            id = R.id.sort_filter_pages
            pages.forEach { addView(it) }
        }
        fun show(at: Int) = pages.forEachIndexed { i, view -> view.visibility = if (i == at) View.VISIBLE else View.GONE }
        val tabs = TabLayout(context).apply {
            id = R.id.sort_filter_tabs
            for (title in listOf(R.string.menu_sort, R.string.menu_filter)) addTab(newTab().setText(title), false)
            // Where the tabs share the width, names in the middle, thin sides only leave a long name more room.
            if (tabGravity == TabLayout.GRAVITY_FILL) {
                val pad = (FitTabLayout.MIN_PAD_DP * resources.displayMetrics.density).roundToInt()
                for (i in 0 until tabCount) getTabAt(i)?.view?.run { setPaddingRelative(pad, paddingTop, pad, paddingBottom) }
            }
            getTabAt(page)?.select()
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    show(tab.position)
                    onPage(tab.position)
                }

                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            })
        }
        show(page)
        ViewCompat.setAccessibilityPaneTitle(body, context.getString(R.string.menu_sort_filter))
        return AlertDialog.Builder(context)
            .setCustomTitle(tabs)
            .setView(body)
            .setPositiveButton(R.string.done, null)
            .setNeutralButton(R.string.filter_clear) { _, _ ->
                prefs.setFilter(tab, LibraryFilter.NONE)
                onChange()
            }
            .create()
    }
}
