package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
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
    private const val STATE_SITE = "site"
    private const val STATE_FORM = "form"

    /** The enabled sites' names, e.g. "AniList, Goodreads"; "None" without any. */
    fun summary(context: Context, prefs: Prefs): String =
        prefs.searchSites.enabled.listed(context) { it.name }.ifEmpty { context.getString(R.string.toolbar_buttons_none) }

    /** The setting's dialogs open now, so what is typed in a site's form outlives the screen being made again. */
    class Open {
        internal var list: AlertDialog? = null
        internal var form: AlertDialog? = null

        /** The site [form] is for; null for a new one. */
        internal var site: Int? = null

        /** The form as filled in, for [show]; null without one open. */
        fun save(): Bundle? = form?.takeIf { it.isShowing }?.let { form ->
            Bundle().apply {
                site?.let { putInt(STATE_SITE, it) }
                putBundle(STATE_FORM, form.onSaveInstanceState())
            }
        }

        fun close() {
            form?.dismiss()
            list?.dismiss()
        }
    }

    /** Shows the setting, noting its dialogs in [open], with the form [left] open ([Open.save]) if any; [onDismiss] runs when it closes. */
    fun show(context: Context, prefs: Prefs, open: Open = Open(), left: Bundle? = null, onDismiss: () -> Unit = {}): AlertDialog {
        val adapter = Rows(prefs)
        fun edit(site: Int?) {
            open.site = site
            open.form = editor(context, prefs, site) { adapter.notifyDataSetChanged() }
        }
        adapter.onEdit = ::edit
        val list = adapter.order.list(context, R.id.search_sites_list, adapter, context.getText(R.string.search_sites_note))
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.pref_search_sites)
            .setView(list)
            .setPositiveButton(R.string.done, null)
            .setNeutralButton(R.string.search_sites_add, null)
            .setOnDismissListener { onDismiss() }
            .show()
        // Add keeps this dialog open.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { edit(null) }
        open.list = dialog
        left?.getBundle(STATE_FORM)?.let { form ->
            edit(if (left.containsKey(STATE_SITE)) left.getInt(STATE_SITE) else null)
            open.form?.onRestoreInstanceState(form)
        }
        return dialog
    }

    /**
     * The form for the site at [index], or a new one when null: Save checks the name and URL
     * ([SearchSites.problem]) and stays open on a problem; Delete removes an existing site. [changed] runs after either.
     */
    @SuppressLint("SetTextI18n") // The start of an address.
    fun editor(context: Context, prefs: Prefs, index: Int?, changed: () -> Unit): AlertDialog {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_search_site, null)
        val nameLayout = view.findViewById<TextInputLayout>(R.id.search_site_name_layout)
        val urlLayout = view.findViewById<TextInputLayout>(R.id.search_site_url_layout)
        val name = view.findViewById<TextInputEditText>(R.id.search_site_name_input)
        val url = view.findViewById<TextInputEditText>(R.id.search_site_url_input)
        val seriesOnly = view.findViewById<MaterialSwitch>(R.id.search_site_series_only)
        val at = index?.takeIf { it in prefs.searchSites.all.indices }
        val old = at?.let { prefs.searchSites.all[it] }
        if (old != null) {
            name.setText(old.name)
            url.setText(old.template)
            seriesOnly.isChecked = old.seriesOnly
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
            val site = SearchSite(n, u, old?.enabled ?: true, seriesOnly.isChecked)
            prefs.searchSites = if (at != null && old != null) sites.replaced(at, site) else sites.added(site)
            if (old != null && old.name != n) DropDialog.followSite(context, prefs, old.name, n)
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
        /** Moves the rows by their handles. */
        val order = RowOrder(::move)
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
            order.bind(holder, holder.handle)
        }
    }
}
