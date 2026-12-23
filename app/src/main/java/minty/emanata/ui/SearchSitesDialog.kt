package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import minty.emanata.util.listed

/**
 * The "Search sites" setting: a checkbox per site to offer it, its name and URL (a tap edits or
 * deletes it), a handle to drag it into place, and Add. Every change is written at once.
 */
object SearchSitesDialog {

    /** The enabled sites' names, e.g. "AniList, Goodreads"; "None" without any. */
    fun summary(context: Context, prefs: Prefs): String =
        prefs.searchSites.enabled.listed(context) { it.name }.ifEmpty { context.getString(R.string.toolbar_buttons_none) }

    /** Shows the setting; [onDismiss] runs when it closes. */
    fun show(context: Context, prefs: Prefs, onDismiss: () -> Unit = {}): AlertDialog {
        val list = RecyclerView(context).apply {
            id = R.id.search_sites_list
            layoutManager = LinearLayoutManager(context)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val adapter = Rows(prefs)
        adapter.onEdit = { at -> editor(context, prefs, at) { adapter.notifyDataSetChanged() } }
        list.adapter = adapter
        val helper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                adapter.move(from.bindingAdapterPosition, to.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
                // Rows are only dragged.
            }

            override fun isLongPressDragEnabled() = false
        })
        helper.attachToRecyclerView(list)
        adapter.onHandleDown = { helper.startDrag(it) }
        val pad = (context.resources.displayMetrics.density * 8).toInt()
        list.setPadding(0, pad, 0, 0)
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.pref_search_sites)
            .setMessage(R.string.search_sites_note)
            .setView(list)
            .setPositiveButton(R.string.done, null)
            .setNeutralButton(R.string.search_sites_add, null)
            .setOnDismissListener { onDismiss() }
            .show()
        // Add keeps this dialog open.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            editor(context, prefs, null) { adapter.notifyDataSetChanged() }
        }
        return dialog
    }

    /**
     * The form for the site at [index], or a new one when null: Save checks the name and URL
     * ([SearchSites.problem]) and stays open on a problem; Delete removes an existing site. [changed] runs after either.
     */
    fun editor(context: Context, prefs: Prefs, index: Int?, changed: () -> Unit): AlertDialog {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_search_site, null)
        val nameLayout = view.findViewById<TextInputLayout>(R.id.search_site_name_layout)
        val urlLayout = view.findViewById<TextInputLayout>(R.id.search_site_url_layout)
        val name = view.findViewById<TextInputEditText>(R.id.search_site_name_input)
        val url = view.findViewById<TextInputEditText>(R.id.search_site_url_input)
        val at = index?.takeIf { it in prefs.searchSites.all.indices }
        val old = at?.let { prefs.searchSites.all[it] }
        if (old != null) {
            name.setText(old.name)
            url.setText(old.template)
            urlLayout.error = urlError(context, SearchSites.templateProblem(old.template))
        } else {
            url.setText("https://")
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (old != null) R.string.search_site_edit else R.string.search_site_new)
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .apply {
                if (at != null) setNeutralButton(R.string.delete) { _, _ ->
                    prefs.searchSites = prefs.searchSites.removed(at)
                    changed()
                }
            }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val sites = prefs.searchSites
            val n = name.text?.toString()?.trim().orEmpty()
            val u = url.text?.toString()?.trim().orEmpty()
            val problem = sites.problem(n, u, at)
            nameLayout.error = when (problem) {
                SearchSites.Problem.NO_NAME -> context.getString(R.string.search_site_no_name)
                SearchSites.Problem.SAME_NAME -> context.getString(R.string.search_site_same_name)
                else -> null
            }
            urlLayout.error = urlError(context, problem)
            if (problem != null) return@setOnClickListener
            prefs.searchSites = if (at != null && old != null) sites.replaced(at, SearchSite(n, u, old.enabled)) else sites.added(SearchSite(n, u))
            changed()
            dialog.dismiss()
        }
        return dialog
    }

    /** What [problem] says about a site's URL; null when it is none of the URL's. */
    private fun urlError(context: Context, problem: SearchSites.Problem?): String? = when (problem) {
        SearchSites.Problem.NOT_WEB -> context.getString(R.string.search_site_not_web)
        SearchSites.Problem.NO_QUERY -> context.getString(R.string.search_site_no_query)
        SearchSites.Problem.USER_INFO -> context.getString(R.string.search_site_user_info)
        else -> null
    }

    internal class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val on: CheckBox = view.findViewById(R.id.search_site_on)
        val text: View = view.findViewById(R.id.search_site_text)
        val name: TextView = view.findViewById(R.id.search_site_name)
        val url: TextView = view.findViewById(R.id.search_site_url)
        val handle: View = view.findViewById(R.id.search_site_handle)
        val urlColors: ColorStateList = url.textColors
    }

    internal class Rows(private val prefs: Prefs) : RecyclerView.Adapter<Holder>() {
        var onHandleDown: ((RecyclerView.ViewHolder) -> Unit)? = null
        var onEdit: ((Int) -> Unit)? = null

        /** One drag step: the site at [from] moves to [to], stored at once. */
        fun move(from: Int, to: Int) {
            val sites = prefs.searchSites
            val moved = sites.moved(from, to)
            if (moved == sites) return
            prefs.searchSites = moved
            notifyItemMoved(from, to)
        }

        override fun getItemCount() = prefs.searchSites.all.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_search_site, parent, false))

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val site = prefs.searchSites.all[position]
            holder.on.setOnCheckedChangeListener(null)
            holder.on.isChecked = site.enabled
            holder.on.contentDescription = site.name
            holder.name.text = site.name
            holder.url.text = site.template
            // A URL that cannot be searched shows in the error color; its site is offered nowhere.
            if (site.usable) holder.url.setTextColor(holder.urlColors) else holder.url.setTextColor(MaterialColors.getColor(holder.url, androidx.appcompat.R.attr.colorError))
            holder.on.setOnCheckedChangeListener { _, checked ->
                val at = holder.bindingAdapterPosition
                if (at != RecyclerView.NO_POSITION) prefs.searchSites = prefs.searchSites.withEnabled(at, checked)
            }
            holder.text.setOnClickListener {
                holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let { onEdit?.invoke(it) }
            }
            holder.handle.setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) onHandleDown?.invoke(holder)
                false
            }
        }
    }
}
