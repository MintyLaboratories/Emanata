package minty.emanata.ui

import android.content.Context
import minty.emanata.R
import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.RingOption
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabView
import minty.emanata.data.TitleDisplay

/**
 * What the view ring's options show and say: each one's icon, name and value forms, now and
 * after a tap, fullest first, e.g. Smaller "4 × 3" and "5 × 4", then "4×3" and "5×4".
 */
internal class RingLabels(private val context: Context) {

    /** [tab]'s ring items, as the settings in [prefs] choose them, for [view] showing [columns] columns. */
    fun items(prefs: Prefs, tab: String, view: TabView, columns: Int): List<ViewRingOverlay.Item> =
        ViewRing.options(tab, prefs.ringOptions).let { options ->
            options.map { item(it, prefs, tab, view, columns).copy(all = values(it, prefs, tab, view, columns, RingOption.LAYOUT in options)) }
        }

    /** [option]'s ring item in [tab]. */
    fun item(option: RingOption, prefs: Prefs, tab: String, view: TabView, columns: Int): ViewRingOverlay.Item {
        val name = nameOf(option)
        val icon = iconOf(option, prefs, tab, view.grid)
        return when (option) {
            RingOption.LAYOUT -> toggle(option, icon, name, layout(view.grid), layout(!view.grid))
            RingOption.SMALLER -> step(option, icon, name, view, columns, ViewRing.smaller(view, columns))
            RingOption.LARGER -> step(option, icon, name, view, columns, ViewRing.larger(view, columns))
            RingOption.DETAIL -> {
                val (now, next) = detail(view.detail) to detail(ViewRing.nextDetail(view.detail))
                ViewRingOverlay.Item(option, icon, name, now, next)
            }
            RingOption.SORT -> {
                val by = prefs.sort(tab).by
                val next = by.flip()
                ViewRingOverlay.Item(
                    option, icon, name, sort(by), sort(next),
                    longLabel = context.getString(R.string.view_ring_sort_more),
                    spoken = RingValue(SortDialog.levelText(context, by), SortDialog.levelText(context, next))
                )
            }
            RingOption.TITLE_LINES -> {
                val (now, next) = title(prefs.titleDisplay) to title(ViewRing.nextTitle(prefs.titleDisplay))
                ViewRingOverlay.Item(option, icon, name, now, next)
            }
            RingOption.FOLDERS_FIRST -> toggle(option, icon, name, onOff(prefs.sort(tab).foldersFirst), onOff(!prefs.sort(tab).foldersFirst))
            RingOption.SECTIONS -> toggle(option, icon, name, onOff(prefs.groupFavorites), onOff(!prefs.groupFavorites))
        }
    }

    /** The name the hint shows for [option]. */
    fun nameOf(option: RingOption): String = context.getString(
        when (option) {
            RingOption.LAYOUT -> R.string.view_ring_layout
            RingOption.SMALLER -> R.string.view_ring_smaller
            RingOption.LARGER -> R.string.view_ring_larger
            RingOption.DETAIL -> R.string.view_ring_details
            RingOption.SORT -> R.string.menu_sort
            RingOption.TITLE_LINES -> R.string.view_ring_title_lines
            RingOption.FOLDERS_FIRST -> R.string.sort_folders_first
            RingOption.SECTIONS -> R.string.view_ring_sections
        }
    )

    /** [option]'s name in Settings: the tab-only ones say their tab. */
    fun settingName(option: RingOption): String = when (option) {
        RingOption.FOLDERS_FIRST -> context.getString(R.string.view_ring_folders_first_tab)
        RingOption.SECTIONS -> context.getString(R.string.view_ring_sections_tab)
        else -> nameOf(option)
    }

    private fun toggle(option: RingOption, icon: Int, name: String, now: String, next: String) =
        ViewRingOverlay.Item(option, icon, name, listOf(now), listOf(next))

    /** Smaller or Larger: [view]'s size now and [to]'s, or the size alone at the end. */
    private fun step(option: RingOption, icon: Int, name: String, view: TabView, columns: Int, to: TabView?) =
        ViewRingOverlay.Item(option, icon, name, size(view, columns), to?.let { size(it, it.columns) })

    /**
     * The forms of every value taps can give [option] while the ring is open, from the one it
     * has now ([view], showing [columns] columns), each with the next value and alone; [both]
     * when they can switch between grid and list too.
     */
    private fun values(option: RingOption, prefs: Prefs, tab: String, view: TabView, columns: Int, both: Boolean): List<List<RingValue>> = when (option) {
        RingOption.LAYOUT -> turns(listOf(true, false).map { listOf(layout(it)) })
        RingOption.SMALLER, RingOption.LARGER -> {
            val views = listOf(view to columns) + if (both) listOf(view.copy(grid = !view.grid) to if (view.columns > 0) view.columns else 1) else emptyList()
            views.flatMap { (v, c) ->
                val sizes = steps(v, c, ViewRing::larger).drop(1).reversed() + steps(v, c, ViewRing::smaller)
                val forms = sizes.map { (at, n) -> size(at, n) }
                val step = if (option == RingOption.SMALLER) 1 else -1
                forms.flatMapIndexed { i, now -> listOf(ringForms(now, forms.getOrNull(i + step)), ringForms(now, null)) }
            }
        }
        RingOption.DETAIL -> turns(DetailDisplay.entries.map(::detail))
        RingOption.SORT -> prefs.sort(tab).by.let { turns(listOf(sort(it), sort(it.flip()))) }
        RingOption.TITLE_LINES -> turns(TitleDisplay.entries.map(::title))
        RingOption.FOLDERS_FIRST, RingOption.SECTIONS -> turns(listOf(true, false).map { listOf(onOff(it)) })
    }

    /** The forms of values that go round, each to the one after it, and alone. */
    private fun turns(values: List<List<String>>): List<List<RingValue>> =
        values.flatMapIndexed { i, now -> listOf(ringForms(now, values[(i + 1) % values.size]), ringForms(now, null)) }

    /** [view] and its [columns], then what each further [step] makes them, to the end. */
    private fun steps(view: TabView, columns: Int, step: (TabView, Int) -> TabView?): List<Pair<TabView, Int>> =
        generateSequence(view to columns) { (v, c) -> step(v, c)?.let { it to it.columns } }.toList()

    /** A grid's [columns] (by rows, when set) or a list's density, fullest first. */
    private fun size(view: TabView, columns: Int): List<String> = when {
        !view.grid -> density(view.density)
        view.rows > 0 -> listOf(context.getString(R.string.view_ring_grid, columns, view.rows), context.getString(R.string.view_ring_grid_short, columns, view.rows))
        else -> listOf(context.resources.getQuantityString(R.plurals.view_ring_columns, columns, columns))
    }

    private fun layout(grid: Boolean) = context.getString(if (grid) R.string.layout_grid else R.string.layout_list)

    private fun onOff(on: Boolean) = context.getString(if (on) R.string.view_ring_on else R.string.view_ring_off)

    private fun density(density: ListDensity): List<String> {
        val full = TabViewDialogs.densityLabel(context, density)
        return if (density == ListDensity.EXTRA_LARGE) listOf(full, context.getString(R.string.density_extra_large_short)) else listOf(full)
    }

    private fun detail(detail: DetailDisplay): List<String> {
        val full = TabViewDialogs.detailLabel(context, detail)
        return if (detail == DetailDisplay.COMFORTABLE) listOf(full, context.getString(R.string.detail_comfortable_short)) else listOf(full)
    }

    private fun title(title: TitleDisplay): List<String> = when (title) {
        TitleDisplay.HIDDEN -> listOf(R.string.title_hidden)
        TitleDisplay.SINGLE -> listOf(R.string.title_single, R.string.title_single_short)
        TitleDisplay.MIDDLE -> listOf(R.string.title_middle, R.string.title_middle_short)
        TitleDisplay.DOUBLE -> listOf(R.string.title_double, R.string.title_double_short)
        TitleDisplay.BOUNCE -> listOf(R.string.title_bounce)
        TitleDisplay.MARQUEE -> listOf(R.string.title_marquee)
    }.map(context::getString)

    /** A sort level, fullest first: "Year newest first", "Year newest", then with the key short ("Dir. LTR"); Name goes ↑ or ↓. */
    private fun sort(level: SortLevel): List<String> {
        val key = context.getString(SortDialog.nameOf(level.key))
        val short = context.getString(shortKey(level.key))
        val full = if (level.key == SortKey.NAME) arrow(level) else context.getString(SortDialog.directionOf(level))
        val brief = context.getString(shortDirection(level))
        return listOf("$key $full", "$key $brief", "$short $brief")
    }

    private fun arrow(level: SortLevel) = context.getString(if (level.flipped) R.string.sort_down else R.string.sort_up)

    private fun shortKey(key: SortKey): Int = when (key) {
        SortKey.ADDED -> R.string.sort_added_short
        SortKey.ACCESSED -> R.string.sort_accessed_short
        SortKey.LENGTH -> R.string.sort_length_short
        SortKey.TYPE -> R.string.sort_type_short
        SortKey.DIRECTION -> R.string.sort_direction_short
        else -> SortDialog.nameOf(key)
    }

    private fun shortDirection(level: SortLevel): Int {
        val (first, second) = when (level.key) {
            SortKey.NAME -> R.string.sort_up to R.string.sort_down
            SortKey.YEAR, SortKey.ADDED -> R.string.sort_newest_short to R.string.sort_oldest_short
            SortKey.ACCESSED -> R.string.sort_recent_short to R.string.sort_oldest_short
            SortKey.SIZE -> R.string.sort_largest_short to R.string.sort_smallest_short
            SortKey.LENGTH -> R.string.sort_longest_short to R.string.sort_shortest_short
            SortKey.TYPE -> R.string.sort_archives_short to R.string.sort_images_short
            SortKey.DIRECTION -> R.string.sort_ltr_short to R.string.sort_rtl_short
        }
        return if (level.flipped) second else first
    }

    /** [option]'s icon, telling the value now where it can: the layout ([grid]), Sort's direction by an arrow, On and Off by a filled and an outlined one. */
    private fun iconOf(option: RingOption, prefs: Prefs, tab: String, grid: Boolean): Int = when (option) {
        RingOption.LAYOUT -> if (grid) R.drawable.ic_grid_view else R.drawable.ic_view_list
        RingOption.SMALLER -> R.drawable.ic_zoom_out
        RingOption.LARGER -> R.drawable.ic_zoom_in
        RingOption.DETAIL -> R.drawable.ic_info
        RingOption.SORT -> if (prefs.sort(tab).by.flipped) R.drawable.ic_sort_down else R.drawable.ic_sort_up
        RingOption.TITLE_LINES -> R.drawable.ic_title
        RingOption.FOLDERS_FIRST -> if (prefs.sort(tab).foldersFirst) R.drawable.ic_folder else R.drawable.ic_folder_open
        RingOption.SECTIONS -> if (prefs.groupFavorites) R.drawable.ic_view_agenda else R.drawable.ic_view_agenda_outline
    }
}
