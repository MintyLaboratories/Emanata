package minty.emanata.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.TabView
import minty.emanata.util.Locales
import kotlin.math.roundToInt

/** Dialogs that change one library tab's view; every choice is written at once. */
object TabViewDialogs {

    /** The title of [tab]'s view settings, e.g. "Browse view". */
    @StringRes
    fun titleOf(tab: String): Int = when (tab) {
        Prefs.TAB_FAVORITES -> R.string.view_favorites
        Prefs.TAB_HISTORY -> R.string.view_history
        Prefs.TAB_BOOKMARKS -> R.string.view_bookmarks
        else -> R.string.view_browse
    }

    /** One line naming [tab]'s view: "Grid · 4 columns · Dense" or "List · Normal · Comfortable". */
    fun summary(context: Context, prefs: Prefs, tab: String): String {
        val v = prefs.view(tab)
        val layout = if (!v.grid) {
            context.getString(R.string.view_list_summary, densityLabel(context, v.density))
        } else {
            context.getString(R.string.view_grid_summary, columnsLabel(context, v.columns))
        }
        return "$layout · ${detailLabel(context, v.detail)}"
    }

    private val DETAIL_BUTTONS = listOf(
        DetailDisplay.HIDDEN to R.id.detail_hidden,
        DetailDisplay.COMFORTABLE to R.id.detail_comfortable,
        DetailDisplay.DENSE to R.id.detail_dense
    )

    internal fun detailLabel(context: Context, detail: DetailDisplay) = context.getString(
        when (detail) {
            DetailDisplay.HIDDEN -> R.string.detail_hidden
            DetailDisplay.COMFORTABLE -> R.string.detail_comfortable
            DetailDisplay.DENSE -> R.string.detail_dense
        }
    )

    /** The "Details" choice for [tab]; a pick is written, [onChange] hears it, and it closes. */
    fun showDetail(context: Context, prefs: Prefs, tab: String, onChange: () -> Unit = {}): AlertDialog {
        val values = DETAIL_BUTTONS.map { it.first }
        val labels = values.map { detailLabel(context, it) }.toTypedArray()
        return AlertDialog.Builder(context)
            .setTitle(R.string.detail_display)
            .setSingleChoiceItems(labels, values.indexOf(prefs.view(tab).detail)) { dialog, which ->
                prefs.setDetail(tab, values[which])
                onChange()
                dialog.dismiss()
            }
            .show()
    }

    /** "4 columns", or "Auto" for 0. */
    internal fun columnsLabel(context: Context, columns: Int): String =
        if (columns <= 0) context.getString(R.string.grid_columns_auto) else context.resources.getQuantityString(R.plurals.view_ring_columns, columns, columns)

    /** Fills the row of grid columns in [root], Auto and 1 to [TabView.MAX_COLUMNS], for [tab]: a pick is written at once and [onChange] hears it. */
    private fun bindColumns(root: View, prefs: Prefs, tab: String, onChange: () -> Unit = {}) {
        val group = root.findViewById<SegmentGroup>(R.id.grid_columns)
        val context = root.context
        val current = prefs.view(tab).columns
        val buttons = (0..TabView.MAX_COLUMNS).associateBy { columns ->
            val button = LayoutInflater.from(context).inflate(R.layout.item_columns, group, false) as MaterialButton
            button.text = if (columns == 0) columnsLabel(context, 0) else Locales.count(context.resources, columns.toLong())
            button.contentDescription = columnsLabel(context, columns)
            // Added, it has an ID.
            group.addView(button)
            if (columns == current) group.check(button.id)
            button.id
        }
        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            prefs.setGridColumns(tab, buttons.getValue(id))
            onChange()
        }
    }

    /** The "Grid columns" choice for [tab]; the grid follows each pick ([onChange]). */
    fun showColumns(context: Context, prefs: Prefs, tab: String, onChange: () -> Unit = {}): AlertDialog =
        showView(context, R.layout.view_columns, R.string.grid_columns) { bindColumns(it, prefs, tab, onChange) }

    internal fun densityLabel(context: Context, density: ListDensity) = context.getString(
        when (density) {
            ListDensity.TINY -> R.string.density_tiny
            ListDensity.COMPACT -> R.string.density_compact
            ListDensity.NORMAL -> R.string.density_normal
            ListDensity.LARGE -> R.string.density_large
            ListDensity.EXTRA_LARGE -> R.string.density_extra_large
            ListDensity.HUGE -> R.string.density_huge
        }
    )

    /** Sets up the density slider in [root] for [tab]: each step is written at once and [onChange] hears it, so the list follows live. */
    private fun bindDensity(root: View, prefs: Prefs, tab: String, onChange: () -> Unit = {}) {
        val slider = root.findViewById<Slider>(R.id.density_slider)
        val label = root.findViewById<TextView>(R.id.density_value)
        val context = root.context
        val current = prefs.view(tab).density
        slider.valueFrom = 0f
        slider.valueTo = ListDensity.entries.lastIndex.toFloat()
        slider.value = current.step.toFloat()
        label.text = densityLabel(context, current)
        slider.addOnChangeListener { _, value, _ ->
            val density = ListDensity.ofStep(value.roundToInt())
            label.text = densityLabel(context, density)
            if (prefs.view(tab).density != density) {
                prefs.setDensity(tab, density)
                onChange()
            }
        }
    }

    /** The "List density" slider for [tab]; the list follows as it moves ([onChange]). */
    fun showDensity(context: Context, prefs: Prefs, tab: String, onChange: () -> Unit = {}): AlertDialog =
        showView(context, R.layout.view_density, R.string.list_density) { bindDensity(it, prefs, tab, onChange) }

    /** A dialog titled [title] with [layout], set up by [bind], and Done; it scrolls where it is too high for the window. */
    private fun showView(context: Context, @LayoutRes layout: Int, @StringRes title: Int, bind: (View) -> Unit): AlertDialog {
        val scroll = ScrollView(context)
        val root = LayoutInflater.from(context).inflate(layout, scroll, false)
        val pad = (context.resources.displayMetrics.density * 24).toInt()
        root.setPadding(pad, pad / 2, pad, 0)
        bind(root)
        scroll.addView(root)
        return AlertDialog.Builder(context)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(R.string.done, null)
            .show()
    }

    /** All of [tab]'s view settings; [onDismiss] runs when it closes. */
    fun showTabView(context: Context, prefs: Prefs, tab: String, onDismiss: () -> Unit = {}): AlertDialog {
        val root = LayoutInflater.from(context).inflate(R.layout.dialog_tab_view, null)
        val v = prefs.view(tab)
        root.findViewById<RadioGroup>(R.id.layout_group).apply {
            check(if (v.grid) R.id.layout_grid else R.id.layout_list)
            setOnCheckedChangeListener { _, id -> prefs.setGrid(tab, id == R.id.layout_grid) }
        }
        bindColumns(root, prefs, tab)
        root.findViewById<RadioGroup>(R.id.detail_group).apply {
            check(DETAIL_BUTTONS.first { it.first == v.detail }.second)
            setOnCheckedChangeListener { _, id ->
                DETAIL_BUTTONS.firstOrNull { it.second == id }?.let { prefs.setDetail(tab, it.first) }
            }
        }
        bindDensity(root, prefs, tab)
        return AlertDialog.Builder(context)
            .setTitle(titleOf(tab))
            .setView(root)
            .setPositiveButton(R.string.done, null)
            .setOnDismissListener { onDismiss() }
            .show()
    }
}
