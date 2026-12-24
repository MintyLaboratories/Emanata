package minty.emanata.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.catalog.ArchiveLink
import minty.emanata.catalog.CatalogDownloads
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogRoot
import minty.emanata.catalog.CatalogThumbs
import minty.emanata.catalog.Closed
import minty.emanata.catalog.NoSearch
import minty.emanata.catalog.NotOpds
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.ShareKind
import minty.emanata.net.WebClient
import minty.emanata.reader.HiddenPages
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Locales
import java.io.File
import java.util.UUID

/**
 * Browses an online catalog ([Remotes.isCatalog]): a grid of covers, its tops to switch
 * between, a search, and, in a folder of books, a filter by name. The list goes on as it is
 * scrolled. A place opens its own list, an item of one book that book; a book opens in the
 * reader ([LargeBookWarning] first), from its copy on the device when it was downloaded. Back leaves a list for the one before, and the first one
 * for the screen that opened it. What is browsed is kept by [CatalogModel]. The network is asked
 * only through [Remotes], so its rules hold here too.
 */
class CatalogActivity : ThemedActivity(), LargeBookWarning.Host, CatalogDialog.Host {
    @VisibleForTesting
    internal val model: CatalogModel by viewModels()

    private lateinit var toolbar: MaterialToolbar
    private lateinit var tops: ChipGroup
    private lateinit var grid: RecyclerView
    private lateinit var layout: GridLayoutManager
    private lateinit var adapter: CatalogAdapter
    private lateinit var progress: View
    private lateinit var empty: View
    private lateinit var files: FileActions
    private var searchItem: MenuItem? = null
    private var facetsItem: MenuItem? = null

    /** The copies on the device of the books listed, by the books' paths. */
    private var copies: Map<String, String> = emptyMap()

    @VisibleForTesting
    internal var copyJob: Job? = null
        private set

    /** What [copies] was last looked up for. */
    private var copiesOf: List<CatalogEntry>? = null
    private var note: Snackbar? = null

    /** True while the search field is filled or closed by the screen, not by the user. */
    private var filling = false

    /** Whether the search field, as set last ([fitMenu]), filters a folder of books. */
    private var searchesFolder = false

    /** Whether the menu, as set last, offers the list's other orders and parts. */
    private var hasFacets = false

    /** The refusal the form was opened for by itself: once, never again for the same one. */
    private var askedFor: Throwable? = null

    /** The level the grid shows; its scroll is put back once its entries are in. */
    private var shown: CatalogModel.Level? = null

    /** The book to scroll to once listed; null when none is, or it was. */
    private var highlight: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_catalog)
        if (Remotes.share(model.share)?.kind?.isCatalog != true) {
            finish()
            return
        }
        toolbar = findViewById(R.id.catalog_toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { up() }
        tops = findViewById(R.id.catalog_tops)
        progress = findViewById(R.id.catalog_progress)
        empty = findViewById(R.id.catalog_empty)
        grid = findViewById(R.id.catalog_grid)
        findViewById<View>(R.id.catalog_retry).setOnClickListener { model.retry() }
        findViewById<View>(R.id.catalog_edit).setOnClickListener { CatalogDialog.show(this, model.share) }
        findViewById<View>(R.id.catalog_pending_cancel).setOnClickListener { if (model.isLooking) model.stopLooking() else model.stopFollowing() }
        val prefs = Prefs(this)
        files = FileActions(this, Library(this), prefs, { it }, { findCopies() }, {}, { StorageRoot.folderName(it, StorageRoots.list(this)) }, ::tellSaved)
        highlight = intent.getStringExtra(EXTRA_HIGHLIGHT).takeIf { savedInstanceState == null }
        setUpGrid()
        setUpTops()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = up()
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.changes.collect { render() } }
                launch { model.looked.collect { found -> if (found != null) takeLooked(found) } }
                launch { model.opening.collect { found -> if (found != null) openFound(found) } }
            }
        }
        model.show()
    }

    /** Another shared link while this screen is on top: followed in place of what it shows. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val link = intent.getStringArrayExtra(EXTRA_LINK)?.let(ArchiveLink::unpacked)
        if (link != null && intent.getStringExtra(EXTRA_SHARE) == model.share) model.follow(link) else startActivity(Intent(intent).setFlags(0))
    }

    override fun onStart() {
        super.onStart()
        if (Remotes.share(model.share) == null) finish() else if (::adapter.isInitialized) {
            adapter.retryCovers()
            findCopies()
        }
    }

    /** Looks which of the books listed have a copy on the device, off the main thread, and marks them. */
    private fun findCopies() {
        val paths = model.top.entries.orEmpty().mapNotNull { (it as? CatalogEntry.Book)?.let(model::pathOf) }
        copyJob?.cancel()
        copyJob = lifecycleScope.launch {
            val found = withContext(AppDispatchers.io) {
                BookIds.load()
                val ids = paths.mapNotNull { path -> BookIds.last(path)?.let { path to it } }
                val copies = if (ids.isEmpty()) emptyMap() else BookIds.onDevice(ids.mapTo(HashSet()) { it.second })
                ids.mapNotNull { (path, id) -> copies[id]?.let { path to it } }.toMap()
            }
            if (found == copies) return@launch
            copies = found
            adapter.markCopies { entry -> model.pathOf(entry) in found }
        }
    }

    override fun onStop() {
        super.onStop()
        keepScroll()
    }

    private fun keepScroll() {
        if (::layout.isInitialized) shown?.scroll = layout.onSaveInstanceState()
    }

    private fun setUpGrid() {
        val metrics = resources.displayMetrics
        val columns = (metrics.widthPixels / metrics.density / COLUMN_DP).toInt().coerceIn(2, 10)
        adapter = CatalogAdapter(lifecycleScope, CatalogThumbs(cacheDir, model.share), ::open, ::menu, model::retry)
        adapter.coverWidth = metrics.widthPixels / columns
        adapter.coverHeight = adapter.coverWidth * 3 / 2
        layout = SteadyGridLayoutManager(this, columns).apply {
            // Covers are asked for only by cells on the screen.
            isItemPrefetchEnabled = false
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = if (adapter.isWide(position)) spanCount else 1
            }
        }
        grid.layoutManager = layout
        grid.adapter = adapter
        grid.setItemViewCacheSize(0)
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            // A layout tells of itself here too, as no scroll at all.
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) = goOn(scrolled = dy != 0)
        })
    }

    /**
     * Asks for the next page once the last rows come into view; not while a page's rows are still
     * on their way in. After a failed refresh only as the user [scrolled]: asking takes its note away.
     */
    private fun goOn(scrolled: Boolean = false) {
        if (adapter.settled && shown === model.top && (scrolled || model.top.failure == null) && layout.findLastVisibleItemPosition() >= adapter.itemCount - 1 - 2 * layout.spanCount) model.more()
    }

    private fun setUpTops() {
        for ((i, root) in model.roots.withIndex()) {
            val chip = layoutInflater.inflate(R.layout.chip_catalog_top, tops, false) as Chip
            chip.id = View.generateViewId()
            chip.setText(
                when (root.kind) {
                    CatalogRoot.Kind.COMICS -> R.string.catalog_comics
                    CatalogRoot.Kind.ALL_TEXTS -> R.string.catalog_all_texts
                    CatalogRoot.Kind.WHOLE -> R.string.catalog_whole
                }
            )
            chip.setOnClickListener {
                keepScroll()
                model.pick(i)
            }
            tops.addView(chip)
        }
    }

    /** Shows the level browsed as it is now. */
    private fun render() {
        val level = model.top
        val entered = level !== shown
        if (entered) {
            // What was typed to search it goes as the list is left; a folder's filter stays.
            shown?.let { if (!it.isFolder) it.typed = "" }
            shown = level
        }
        if (entered || searchesFolder != level.isFolder || hasFacets != level.facets.isNotEmpty()) fitMenu(entered)
        supportActionBar?.title = level.query?.let { getString(R.string.catalog_found, it) } ?: level.title ?: Remotes.share(model.share)?.name
        supportActionBar?.subtitle = level.total.takeIf { it >= 0 && level.entries != null }?.let { CatalogAdapter.countOf(toolbar, it) }
        tops.isVisible = level.root >= 0 && model.roots.size > 1
        for (i in 0 until tops.childCount) (tops.getChildAt(i) as Chip).isChecked = i == level.root

        val entries = level.shown
        val foot = when {
            level.entries.isNullOrEmpty() || level.filter.isNotBlank() -> null
            level.loading && level.hasMore -> CatalogAdapter.Foot.LOADING
            level.restFailed -> CatalogAdapter.Foot.FAILED
            level.held -> CatalogAdapter.Foot.HELD
            level.cut -> CatalogAdapter.Foot.CUT
            else -> null
        }
        adapter.show(entries, foot) {
            if (isDestroyed || shown !== level) return@show
            if (entered) level.scroll?.let(layout::onRestoreInstanceState) ?: grid.scrollToPosition(0)
            showHighlight(entries)
            grid.post { goOn() }
        }
        progress.isVisible = level.loading && level.entries.isNullOrEmpty()
        findViewById<View>(R.id.catalog_pending).isVisible = model.following || model.isLooking
        findViewById<TextView>(R.id.catalog_pending_text).setText(if (model.isLooking) R.string.catalog_looking_up else R.string.catalog_following)
        if (level.entries !== copiesOf) {
            copiesOf = level.entries
            findCopies()
        }
        renderEmpty(level, entries)
        renderNote(level)
        askAgain(level.failure)
    }

    /** True when [error] lasts until the catalog's form is changed: its sign-in turned down, or its address lost. */
    private fun needsForm(error: Throwable?) = error is RemoteException && error.lasting && Remotes.share(model.share)?.kind == ShareKind.OPDS

    /** Opens the catalog's form when that is what [failure] takes, once for each time it was refused. */
    private fun askAgain(failure: Throwable?) {
        if (!needsForm(failure) || askedFor === failure) return
        // One known before the screen was made anew was asked about then.
        val again = askedFor == null && model.asked
        askedFor = failure
        model.asked = true
        if (!again && CatalogDialog.find(this) == null) CatalogDialog.show(this, model.share)
    }

    override fun onCatalogSaved() {
        askedFor = null
        model.asked = false
        copies = emptyMap()
        model.restart()
    }

    private fun showHighlight(entries: List<CatalogEntry>) {
        val name = highlight ?: return
        val at = entries.indexOfFirst { it is CatalogEntry.Book && it.book.name == name }
        if (at < 0) return
        highlight = null
        grid.scrollToPosition(at)
    }

    /** Says why nothing is listed. */
    private fun renderEmpty(level: CatalogModel.Level, entries: List<CatalogEntry>) {
        val failure = level.failure
        empty.isVisible = entries.isEmpty() && !(level.loading && level.entries.isNullOrEmpty())
        if (!empty.isVisible) return
        findViewById<Button>(R.id.catalog_retry).apply {
            isVisible = failure != null || level.held
            setText(if (level.held) R.string.catalog_look_on else R.string.retry)
        }
        findViewById<View>(R.id.catalog_edit).isVisible = Remotes.share(model.share)?.kind == ShareKind.OPDS && (needsForm(failure) || failure is NotOpds)
        findViewById<ImageView>(R.id.catalog_empty_icon).setImageResource(if (failure != null) R.drawable.ic_cloud_off else R.drawable.ic_search)
        findViewById<TextView>(R.id.catalog_empty_text).text = when {
            failure != null -> textOf(failure)
            level.held -> getString(R.string.catalog_held_empty)
            level.filter.isNotBlank() || level.query != null -> getString(R.string.empty_search)
            else -> getString(R.string.catalog_nothing)
        }
    }

    /** Over a list shown as it was, says why it could not be listed again; that its rest could not be, its foot says. */
    private fun renderNote(level: CatalogModel.Level) {
        val failure = level.failure?.takeIf { !level.entries.isNullOrEmpty() && !level.restFailed }
        if (failure == null) {
            note?.dismiss()
            note = null
        } else if (note == null) {
            note = Snackbar.make(grid, textOf(failure), Snackbar.LENGTH_INDEFINITE).setAction(R.string.retry) { model.retry() }.also { it.show() }
        }
    }

    private fun textOf(error: Throwable): String {
        val share = Remotes.share(model.share)
        val name = share?.name.orEmpty()
        return when {
            error is NotOpds -> getString(R.string.catalog_not_opds, name)
            error is NoSearch -> getString(R.string.catalog_no_search, name)
            error is WebClient.Refused -> getString(R.string.catalog_link_refused, name)
            share?.addressLost == true -> getString(R.string.catalog_address_lost_named, name)
            error !is RemoteException -> getString(R.string.catalog_unreadable, name)
            error.reason == RemoteException.Reason.MISSING -> getString(R.string.catalog_gone)
            else -> getString(LocationSheet.failureTextNamed(error, share?.kind), name)
        }
    }

    private fun open(entry: CatalogEntry) {
        when (entry) {
            is CatalogEntry.Place -> {
                keepScroll()
                model.open(entry)
            }
            is CatalogEntry.Book -> open(entry, -1, copies[model.pathOf(entry)])
            is CatalogEntry.Heading -> entry.ref?.let { open(CatalogEntry.Place(it, entry.title)) }
        }
    }

    /**
     * Opens the book [entry] at page [page] of all its pages (-1: where it was left), from its
     * [copy] on the device when it has one, whose pages [page] counts then, or says why it cannot be read.
     */
    private fun open(entry: CatalogEntry.Book, page: Int, copy: String?) {
        val why = entry.book.closed
        if (why == null || copy != null) read(copy ?: model.pathOf(entry), page) else sayClosed(entry, why)
    }

    /** Opens the only book of an item in the item's place, or the one a shared link names. */
    private fun openFound(found: CatalogModel.Opening) {
        model.opening.value = null
        open(found.entry, found.page, found.copy)
    }

    /** Downloads the book looked for ([CatalogModel.lookFor]), or shows the item's list to pick one from. */
    private fun takeLooked(found: CatalogModel.Looked) {
        model.looked.value = null
        when (found) {
            is CatalogModel.Looked.One -> download(found.entry)
            is CatalogModel.Looked.Listed -> {
                Toast.makeText(this, R.string.catalog_download_which, Toast.LENGTH_LONG).show()
                open(found.place)
            }
            is CatalogModel.Looked.Failed -> Toast.makeText(this, textOf(found.error), Toast.LENGTH_LONG).show()
        }
    }

    private fun download(entry: CatalogEntry.Book) {
        lifecycleScope.launch {
            val folder = withContext(AppDispatchers.io) { Remotes.keptIn(model.share) { it.keptFolder(entry.folder) } }
            val dir = CatalogDownloads.folderOf(CatalogDownloads.top(Prefs(this@CatalogActivity)), folder)
            files.download(model.pathOf(entry), dir, CatalogDownloads.nameOf(entry.book))
        }
    }

    /** Says [text], what a job did, with Show for the new file at [path]. */
    private fun tellSaved(text: String, path: String) {
        Snackbar.make(grid, text, Snackbar.LENGTH_LONG).setTextMaxLines(4).setAction(R.string.saved_show) {
            val file = File(path)
            startActivity(
                Intent(this, ListActivity::class.java).setData(Uri.fromFile(file.parentFile)).putExtra(ListActivity.EXTRA_HIGHLIGHT, path)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }.show()
    }

    private fun read(path: String, page: Int) {
        // The reader counts the pages shown: those hidden before it are left out.
        val shown = if (page <= 0) page else HiddenPages.toShown(page, BookIds.last(path)?.let { Library(this).hiddenIn(it, online = Remotes.isCatalog(path)) }.orEmpty())
        LargeBookWarning.check(this, Remotes.file(path), shown)
    }

    override fun openConfirmed(path: String, page: Int) =
        startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path).putExtra(ViewerActivity.EXTRA_PAGE, page))

    /** Says why [entry] cannot be read here, offering its page on the web. */
    private fun sayClosed(entry: CatalogEntry.Book, why: Closed) {
        val link = linkOf(entry)
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setMessage(if (why == Closed.LENDING) R.string.catalog_lent_msg else R.string.catalog_private_msg)
            .setPositiveButton(R.string.ok, null)
            .apply { if (link != null) setNeutralButton(R.string.catalog_open_browser) { _, _ -> browse(link) } }
            .show()
    }

    private fun linkOf(entry: CatalogEntry): String? = Remotes.keptIn(model.share) { it.catalog.linkOf(entry) }

    private fun browse(link: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, link, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Open and Download, or Read online where a copy is on the device already; and where the
     * catalog has public addresses, Share link and Open in browser.
     */
    private fun menu(entry: CatalogEntry) {
        val link = linkOf(entry)
        val actions = ArrayList<Pair<Int, () -> Unit>>()
        actions += R.string.share_open to { open(entry) }
        when (entry) {
            is CatalogEntry.Book ->
                if (model.pathOf(entry) in copies) actions += R.string.catalog_read_online to { open(entry, -1, copy = null) }
                else if (entry.book.downloadable) actions += R.string.catalog_download to { download(entry) }
            is CatalogEntry.Place -> if (entry.item) actions += R.string.catalog_download to { model.lookFor(entry) }
            is CatalogEntry.Heading -> Unit
        }
        if (link != null) {
            actions += R.string.catalog_share_link to { ShareIntents.of(link, emptyList())?.let { startActivity(Intent.createChooser(it, null)) } }
            actions += R.string.catalog_open_browser to { browse(link) }
        }
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    /** Leaves the search field, then the list shown, then the screen. */
    private fun up() {
        if (searchItem?.isActionViewExpanded == true) {
            searchItem?.collapseActionView()
        } else {
            keepScroll()
            if (!model.back()) finish()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_catalog, menu)
        val item = menu.findItem(R.id.menu_catalog_search)
        searchItem = item
        facetsItem = menu.findItem(R.id.menu_catalog_facets)
        val field = item.actionView as SearchView
        field.maxWidth = Int.MAX_VALUE
        item.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                if (!filling) model.top.query?.let { q -> field.post { field.setQuery(q, false) } }
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                if (!filling) filter("")
                return true
            }
        })
        field.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(text: String): Boolean {
                if (!model.top.isFolder) search(text)
                field.clearFocus()
                return true
            }

            override fun onQueryTextChange(text: String): Boolean {
                if (!filling) filter(text)
                return true
            }
        })
        fitMenu(anew = true)
        return true
    }

    /**
     * Makes the menu fit the list shown; one made or a list entered [anew] has the search field
     * open with what was typed there, else closed. Changed in place, as the user may be typing.
     */
    private fun fitMenu(anew: Boolean) {
        val item = searchItem ?: return
        val level = model.top
        searchesFolder = level.isFolder
        hasFacets = level.facets.isNotEmpty()
        facetsItem?.isVisible = hasFacets
        // A folder of books is filtered by name; anywhere else the catalog is searched.
        item.setTitle(if (level.isFolder) R.string.menu_filter else R.string.menu_search)
        val field = item.actionView as SearchView
        field.queryHint = getString(if (level.isFolder) R.string.catalog_filter_hint else R.string.catalog_search_hint)
        if (!anew) return
        filling = true
        if (level.typed.isNotEmpty()) {
            item.expandActionView()
            field.setQuery(level.typed, false)
        } else if (item.isActionViewExpanded) item.collapseActionView()
        filling = false
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_catalog_refresh -> model.refresh()
            R.id.menu_catalog_facets -> pickFacet()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    /** Lists the other orders and parts of the list shown, those it shows now ticked; one picked opens as a list of its own. */
    private fun pickFacet() {
        val facets = model.top.facets
        val labels = facets.map { f ->
            val name = if (f.group.isEmpty()) f.title else getString(R.string.catalog_facet, f.group, f.title)
            if (f.items >= 0) getString(R.string.catalog_facet_count, name, Locales.count(resources, f.items)) else name
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.catalog_facets).setNegativeButton(R.string.cancel, null)
            .setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_checked, labels)) { _, which ->
                keepScroll()
                model.refine(facets[which].ref)
            }.create()
        dialog.listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        dialog.show()
        facets.forEachIndexed { i, f -> dialog.listView.setItemChecked(i, f.active) }
    }

    @VisibleForTesting
    internal fun search(text: String) {
        keepScroll()
        if (!model.search(text)) Toast.makeText(this, R.string.empty_search, Toast.LENGTH_SHORT).show()
    }

    /** Keeps [text] as typed in the search field; a folder of books is filtered by it. */
    @VisibleForTesting
    internal fun filter(text: String) {
        if (model.top.typed == text) return
        model.top.typed = text
        if (model.top.isFolder) render()
    }

    companion object {
        /** The catalog's share ID, the folder in it to open instead of its top, and the book to show there. */
        const val EXTRA_SHARE = "share"
        const val EXTRA_FOLDER = "folder"
        const val EXTRA_HIGHLIGHT = "highlight"

        /** A shared link to follow, as [ArchiveLink.packed] gives it. */
        const val EXTRA_LINK = "link"

        /** The narrowest a column may be. */
        private const val COLUMN_DP = 150

        /** Opens the catalog of [path], a folder in it or its top, showing the book at [highlight]. */
        fun open(context: Context, path: String, highlight: String? = null) = context.startActivity(intentOf(context, path, highlight))

        /**
         * What follows [link] in the Internet Archive, added as a library. Each is unlike any other by its
         * data: Android only shows a task again when asked to start what the task began with.
         */
        fun intentOf(context: Context, link: ArchiveLink): Intent =
            Intent(context, CatalogActivity::class.java).setData(Uri.fromParts("link", UUID.randomUUID().toString(), null))
                .putExtra(EXTRA_SHARE, ArchiveAddress.ID).putExtra(EXTRA_LINK, link.packed())

        /** What [open] starts. */
        fun intentOf(context: Context, path: String, highlight: String? = null): Intent {
            val folder = Remotes.relOf(path).substringBefore('/')
            return Intent(context, CatalogActivity::class.java).putExtra(EXTRA_SHARE, Remotes.idOf(path))
                .apply { if (folder.isNotEmpty()) putExtra(EXTRA_FOLDER, folder) }
                .apply { if (highlight != null) putExtra(EXTRA_HIGHLIGHT, highlight.substringAfterLast('/')) }
        }
    }
}
