package minty.emanata.ui

import android.content.Context
import android.widget.ArrayAdapter
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import minty.emanata.R
import minty.emanata.net.Remotes
import minty.emanata.data.Crumbs
import minty.emanata.data.FavoriteLabels
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.util.AppDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Picks a folder: the favorite folders first (labeled as in the Favorites tab),
 * then the storage roots, then "Other folder…" to browse for one in one dialog
 * ([FolderBrowser]) from the phone storage root. Drives plugged in or pulled out come and
 * go in the open list. Folders are read in [scope] off the main thread. [forLocation] marks picking a library's location ([FolderBrowser]);
 * [title] heads the first list; [deviceOnly] leaves out shares and favorites on them. Online
 * catalogs are never offered.
 */
class FolderPicker(
    private val context: Context,
    private val scope: CoroutineScope,
    private val forLocation: Boolean = false,
    private val listRoots: () -> List<StorageRoot> = { StorageRoots.list(context) },
    @StringRes private val title: Int = R.string.pref_startup_custom,
    private val deviceOnly: Boolean = false,
    private val onPick: (String) -> Unit
) {
    private var roots = offered()

    /** The roots now; an online catalog is no place to start in or keep files. */
    private fun offered(): List<StorageRoot> =
        listRoots().filter { it.kind != StorageRoot.Kind.CATALOG && !(deviceOnly && it.kind == StorageRoot.Kind.SHARE) }

    /** A row of the first list. */
    private class Offer(val label: CharSequence, val pick: () -> Unit)

    fun show() {
        scope.launch {
            var shown = offers(roots)
            val builder = AlertDialog.Builder(context)
            val rows = ArrayAdapter(builder.context, itemLayout(builder.context), android.R.id.text1, shown.mapTo(ArrayList()) { it.label })
            val dialog = builder
                .setTitle(title)
                .setAdapter(rows) { _, which -> shown[which].pick() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            val watching = scope.launch {
                var reading: Job? = null
                StorageWatcher.follow(context) {
                    val now = offered()
                    if (now == roots) return@follow
                    roots = now
                    reading?.cancel()
                    reading = launch {
                        shown = offers(now)
                        rows.setNotifyOnChange(false)
                        rows.clear()
                        rows.addAll(shown.map { it.label })
                        rows.notifyDataSetChanged()
                    }
                }
            }
            dialog.setOnDismissListener { watching.cancel() }
        }
    }

    /** The first list's rows with [roots]: the favorite folders, the roots, then "Other folder…". */
    private suspend fun offers(roots: List<StorageRoot>): List<Offer> {
        val favorites = withContext(AppDispatchers.io) {
            LibraryOrder.favorites(context, Prefs(context), roots).filter { it.isDir && !(deviceOnly && Remotes.isRemote(it.path)) && !Remotes.isCatalog(it.path) }
        }
        return favorites.map { f -> Offer(f.label?.let { LibraryOrder.labelText(context, it) } ?: f.name) { onPick(f.path) } } +
            roots.map { root -> Offer(root.name) { onPick(root.path) } } +
            Offer(context.getString(R.string.picker_other_folder)) { browse(Remotes.file(roots.first().path)) }
    }

    /** The row layout a dialog made with [context] gives its own items. */
    private fun itemLayout(context: Context): Int {
        val style = context.obtainStyledAttributes(null, intArrayOf(androidx.appcompat.R.attr.listItemLayout), androidx.appcompat.R.attr.alertDialogStyle, 0)
        return style.getResourceId(0, android.R.layout.simple_list_item_1).also { style.recycle() }
    }

    /** Lists each library's Location (the device's first, then the shares'), handed to [onLibrary], then "Other folder…" to browse for one. */
    fun showLibraries(onLibrary: (StorageRoot) -> Unit) {
        val prefs = Prefs(context)
        val libraries = roots.filter { it.kind == StorageRoot.Kind.DEVICE || it.kind == StorageRoot.Kind.SHARE }
        val labels = libraries.map { root -> Crumbs.of(prefs.locationStart(root.path), roots).joinToString(" / ") { it.label } }
        AlertDialog.Builder(context)
            .setTitle(R.string.pref_startup_location)
            .setItems((labels + context.getString(R.string.picker_other_folder)).toTypedArray()) { _, which ->
                libraries.getOrNull(which)?.let(onLibrary) ?: browse(Remotes.file(roots.first().path))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Browses for a folder from [path] ([FolderBrowser]), without the favorites and roots first. */
    fun browseFrom(path: String) = browse(Remotes.file(path))

    /** The browsing dialog last opened. */
    @VisibleForTesting
    var browser: FolderBrowser? = null
        private set

    private fun browse(dir: File) {
        browser = FolderBrowser(context, scope, ::offered, forLocation, onPick).also { it.open(dir) }
    }

    companion object {
        /** How [path] reads in a summary: its favorite label, else its crumbs. Touches no files. */
        fun describe(context: Context, path: String): CharSequence {
            val roots = StorageRoots.list(context)
            val favorites = Library(context).favorites()
            if (path in favorites) {
                FavoriteLabels.of(favorites, roots)[path]?.let { return LibraryOrder.labelText(context, it) }
            }
            return Crumbs.of(path, roots).joinToString(" / ") { it.label }
        }
    }
}
