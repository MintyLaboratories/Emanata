package minty.emanata.ui

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.SearchQuery
import minty.emanata.data.SearchSite
import minty.emanata.data.StorageRoot
import minty.emanata.net.Remotes
import minty.emanata.reader.BookFactsReader
import minty.emanata.util.Formats
import java.io.File

/**
 * Drop's choices ([DropChoice]): "Search for the book to rate it" on one of the enabled search
 * sites, then Mark as Dropped or Delete the file; for books of one folder, whether the folder
 * keeps them as its own. Asked each time Drop runs, from the folder's choice or else Settings';
 * Settings › Library › Drop shows the same choices as the default.
 */
internal object DropDialog {

    /**
     * The choices as views, starting from [start]. [sites] are the enabled search sites (the
     * search row shows only with one); Search is offered only when [searchable] (one book), Delete
     * only when [deletable]. With a [folder] name, a box keeps the choices as that folder's own,
     * ticked when [folderOwn].
     */
    class Form(
        context: Context,
        private val start: DropChoice,
        private val sites: List<SearchSite>,
        searchable: Boolean,
        deletable: Boolean,
        folder: String? = null,
        folderOwn: Boolean = false
    ) {
        private val density = context.resources.displayMetrics.density
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }

        val search: CheckBox = CheckBox(context).apply {
            id = R.id.drop_search
            setText(R.string.drop_search)
            isChecked = searchable && start.search
            isEnabled = searchable
        }

        /** Where [start]'s site is among [sites]; -1 when it is not set, disabled or removed (the first is shown). */
        private val startSite = sites.indexOfFirst { it.name.equals(start.site, ignoreCase = true) }

        val site: Spinner = Spinner(context).apply {
            id = R.id.drop_site
            contentDescription = context.getString(R.string.drop_site)
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, sites.map { it.name })
            setSelection(startSite.coerceAtLeast(0))
        }

        val mark: RadioButton = RadioButton(context).apply {
            id = R.id.drop_mark
            setText(R.string.drop_mark)
        }

        val delete: RadioButton = RadioButton(context).apply {
            id = R.id.drop_delete
            setText(R.string.drop_delete)
            isEnabled = deletable
        }

        val keep: CheckBox? = folder?.let { name ->
            CheckBox(context).apply {
                id = R.id.drop_folder
                text = context.getString(R.string.drop_folder, name)
                isChecked = folderOwn
            }
        }

        init {
            if (sites.isNotEmpty()) {
                root.addView(search)
                if (!searchable) root.addView(note(context, R.string.drop_search_one))
                root.addView(site)
                site.isEnabled = search.isChecked
                search.setOnCheckedChangeListener { _, on -> site.isEnabled = on }
            }
            root.addView(RadioGroup(context).apply {
                addView(mark)
                addView(delete)
                check(if (start.does == DropDoes.DELETE && deletable) R.id.drop_delete else R.id.drop_mark)
            })
            if (!deletable) root.addView(note(context, R.string.drop_delete_cannot))
            keep?.let { root.addView(it) }
        }

        /** What this drop does, as the views show it. */
        fun choice(): DropChoice = DropChoice(
            does = if (delete.isChecked) DropDoes.DELETE else DropDoes.MARK,
            search = search.isChecked && sites.isNotEmpty(),
            site = sites.getOrNull(site.selectedItemPosition)?.name ?: start.site
        )

        /**
         * What a folder or Settings keeps: [choice], with the choices this drop could not offer as
         * they were; a site named but not offered now stays named unless another was picked in its place.
         */
        fun kept(): DropChoice {
            val now = choice()
            val picked = start.site == null || startSite >= 0 || site.selectedItemPosition != 0
            return DropChoice(
                does = if (delete.isEnabled) now.does else start.does,
                search = if (search.isEnabled && sites.isNotEmpty()) now.search else start.search,
                site = if (picked) now.site else start.site
            )
        }

        /** True when the folder is to keep the choices as its own. */
        val forFolder: Boolean get() = keep?.isChecked == true

        private fun note(context: Context, text: Int) = TextView(context).apply {
            setText(text)
            setTextColor(MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(32), 0, 0, dp(4))
        }

        private fun dp(v: Int) = (v * density).toInt()
    }

    /** Asks what Drop does, titled [title]; [onDrop] gets the form once Drop is tapped. */
    fun show(context: Context, title: CharSequence, form: Form, onDrop: (Form) -> Unit): AlertDialog =
        AlertDialog.Builder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(form.root) })
            .setPositiveButton(R.string.drop_button) { _, _ -> onDrop(form) }
            .setNegativeButton(R.string.cancel, null)
            .showKeepingFullscreen()

    /** Settings › Library › Drop: the default choices; [onDismiss] runs as it closes. */
    fun showDefault(context: Context, prefs: Prefs, onDismiss: () -> Unit = {}): AlertDialog {
        val form = Form(context, prefs.dropChoice, prefs.searchSites.enabled, searchable = true, deletable = true)
        return AlertDialog.Builder(context)
            .setTitle(R.string.pref_drop)
            .setView(ScrollView(context).apply { addView(form.root) })
            .setPositiveButton(R.string.done) { _, _ -> prefs.dropChoice = form.kept() }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { onDismiss() }
            .show()
    }

    /** What Settings' Drop row says: "Mark as Dropped", or with its search "Search Alpha, then mark as Dropped". */
    fun summary(context: Context, prefs: Prefs): String {
        val choice = prefs.dropChoice
        val does = context.getString(if (choice.does == DropDoes.DELETE) R.string.drop_delete else R.string.drop_mark)
        val site = choice.siteIn(prefs.searchSites) ?: return does
        return context.getString(R.string.drop_summary_search, site.name, does)
    }

    /** Keeps Drop, by default and in folders with a choice of their own, on the search site renamed from [old] to [new]. */
    fun followSite(context: Context, prefs: Prefs, old: String, new: String) {
        prefs.dropChoice.renamed(old, new)?.let { prefs.dropChoice = it }
        Library(context).renameDropSite(old, new)
    }

    /**
     * True for [path] when Drop may delete it, from the reader or the library: a book file on a
     * share still added and below its top, not in an online catalog, or on the device under one of [roots], not a root
     * itself, and outside the app's own folders. Blocking.
     */
    fun mayDelete(context: Context, path: String, roots: List<StorageRoot>): Boolean {
        if (!Formats.isOpenable(File(path).name)) return false
        if (Remotes.isRemote(path)) return Remotes.relOf(path).isNotEmpty() && !Remotes.isOrphan(path) && !Remotes.isCatalog(path)
        val f = File(path)
        if (!f.isFile || roots.any { it.path == path } || StorageRoot.of(path, roots) == null) return false
        val real = runCatching { f.canonicalPath }.getOrNull() ?: return false
        return listOf(File(context.applicationInfo.dataDir), context.filesDir, context.cacheDir).none { dir ->
            val own = runCatching { dir.canonicalPath }.getOrNull() ?: return false
            real == own || real.startsWith(own + File.separator)
        }
    }

    /**
     * The query a book named [name], at [file], is searched by on [site] ([SearchQuery.forSite]):
     * its ComicInfo series and number when it names them and may be read here
     * ([WebSearch.readsComicInfo]), else its file name; without the number where only series are
     * listed. A book on a share about to be deleted ([deleting]) goes by its file name, so
     * Delete's question shows without waiting on the share. Blocking.
     */
    fun query(site: SearchSite, name: String, file: File, prefs: Prefs, cacheDir: File, deleting: Boolean = false): String {
        val path = file.absolutePath
        val reads = WebSearch.readsComicInfo(path) && !(deleting && Remotes.isRemote(path))
        val info = if (reads) BookFactsReader.comicInfo(file, prefs.charset, cacheDir) else null
        return SearchQuery.forSite(site, name, info)
    }
}
