package minty.emanata.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.SearchOpen
import minty.emanata.data.SearchSite
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork

/** Searching a search site: its results opened as "Open search results in" says, and the lists picking where to search. */
object WebSearch {

    /**
     * Opens [site]'s results for [query] as [how] says: over the app (Custom Tabs) or in the browser
     * app; says so when no app can. Nothing for a template that is not an http or https address
     * (stored sites are checked as they are read).
     */
    fun open(context: Context, site: SearchSite, query: String, how: SearchOpen) {
        val uri = Uri.parse(site.url(query) ?: return)
        try {
            when (how) {
                SearchOpen.OVERLAY -> CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
                SearchOpen.BROWSER -> context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            }
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, R.string.search_no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    /** True when "Search…" may read the ComicInfo of the book at [path]: always on the device, on a share where the network rules allow other use. */
    fun readsComicInfo(path: String): Boolean = NetPolicy.mayAt(NetWork.OTHER, path)

    /** Where to search: the library ([site] null), or a search site. */
    data class Target(val site: SearchSite?)

    /**
     * Rows for [targets] in [into], each an icon and a name: Files with the folder icon in the
     * primary color, a site with its own icon ([SiteIconViews]); a tap hands the target to [onPick].
     * Returns the rows, to redraw icons that arrive ([icon]).
     */
    fun rows(into: LinearLayout, targets: List<Target>, onPick: (Target) -> Unit): List<View> {
        val inflater = LayoutInflater.from(into.context)
        return targets.map { target ->
            inflater.inflate(R.layout.item_more_action, into, false).apply {
                tag = target
                findViewById<TextView>(R.id.more_action_label).text = label(context, target)
                icon(this)
                setOnClickListener { onPick(target) }
                into.addView(this)
            }
        }
    }

    /** Draws the icon of the target [row] holds, as read so far. */
    fun icon(row: View) {
        val target = row.tag as? Target ?: return
        val view = row.findViewById<ImageView>(R.id.more_action_icon)
        val site = target.site
        if (site == null) {
            view.setImageResource(R.drawable.ic_folder)
            view.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(view, androidx.appcompat.R.attr.colorPrimary))
        } else {
            view.imageTintList = null
            view.setImageDrawable(SiteIconViews.drawable(row.context, site))
        }
    }

    /** [target]'s icon alone, for a button showing where the search goes. */
    fun iconOf(context: Context, target: Target): Drawable? =
        target.site?.let { SiteIconViews.drawable(context, it) } ?: ContextCompat.getDrawable(context, R.drawable.ic_folder)

    fun label(context: Context, target: Target): String = target.site?.name ?: context.getString(R.string.search_in_files)

    /**
     * Selection ⋮ "Search…" for one book or folder: [query] editable at the top, then Files and
     * the enabled sites. Files hands the query to [searchFiles]; a site opens its
     * results. A site that lists series only gets [series] until the query is typed into, and its
     * row says so where that differs; what was typed goes as it is. A blank query searches nowhere.
     */
    class ForItem(
        private val context: Context,
        private val prefs: Prefs,
        scope: CoroutineScope,
        query: String,
        private var series: String,
        private val searchFiles: (String) -> Unit
    ) {
        private val view = LayoutInflater.from(context).inflate(R.layout.dialog_search_item, null)
        private val layout = view.findViewById<TextInputLayout>(R.id.search_item_query_layout)
        val input: TextInputEditText = view.findViewById(R.id.search_item_query_input)

        /** True once the query was typed into: a better one found later then leaves it alone. */
        private var edited = false
        private var setting = false

        private val sites = prefs.searchSites.enabled
        private val targets = listOf(Target(null)) + sites.map { Target(it) }
        private val rows: List<View>
        val dialog: AlertDialog

        init {
            put(query)
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!setting) {
                        edited = true
                        tellSent()
                    }
                    layout.error = null
                }
            })
            rows = rows(view.findViewById(R.id.search_item_targets), targets, ::pick)
            tellSent()
            // The keyboard's search key searches where the first row does.
            input.setOnEditorActionListener { _, action, event ->
                val enter = action == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (enter) targets.firstOrNull()?.let(::pick)
                enter
            }
            dialog = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.menu_search)
                .setView(view)
                .setNegativeButton(R.string.cancel, null)
                .show()
            SiteIconViews.load(context, scope, sites, prefs.siteIconsDdg) { rows.forEach(::icon) }
        }

        /** Puts [query] in the field, and [series] for the sites that list series only, unless it was typed into; for a query found after the dialog opened. */
        fun better(query: String, series: String) {
            if (edited || query.isBlank() || !dialog.isShowing) return
            this.series = series
            put(query)
            tellSent()
        }

        /** What [target] is searched for: the field's text, or [series] on a site that lists series only while the field is as it was filled in. */
        private fun sent(target: Target): String =
            if (!edited && target.site?.seriesOnly == true) series else input.text?.toString()?.trim().orEmpty()

        /** Says under each site what it is searched for, where that is not what the field shows. */
        private fun tellSent() {
            val shown = input.text?.toString()?.trim().orEmpty()
            for (row in rows) {
                val sent = sent(row.tag as Target)
                row.findViewById<TextView>(R.id.more_action_reason).apply {
                    text = context.getString(R.string.search_item_sent, sent)
                    visibility = if (sent == shown) View.GONE else View.VISIBLE
                }
            }
        }

        private fun put(query: String) {
            setting = true
            input.setText(query)
            input.setSelection(query.length)
            setting = false
        }

        private fun pick(target: Target) {
            val query = sent(target)
            if (query.isEmpty()) {
                layout.error = context.getString(R.string.search_item_empty)
                return
            }
            dialog.dismiss()
            val site = target.site
            if (site == null) searchFiles(query) else open(context, site, query, prefs.searchOpen)
        }
    }

    /** The rows of [into], for tests. */
    internal fun targetsOf(into: ViewGroup): List<Target> = (0 until into.childCount).mapNotNull { into.getChildAt(it).tag as? Target }
}
