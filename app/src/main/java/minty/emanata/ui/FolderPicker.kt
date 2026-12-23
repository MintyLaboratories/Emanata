package minty.emanata.ui

import android.content.Context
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Picks a folder: the favorite folders first (labeled as in the Favorites tab),
 * then the storage roots, then "Other folder…" to browse for one in one dialog
 * ([FolderBrowser]) from the phone storage root. Folders are read in [scope] off the
 * main thread. [forLocation] marks picking a library's location ([FolderBrowser]);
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
    private val roots = offered()

    /** The roots now; an online catalog is no place to start in or keep files. */
    private fun offered(): List<StorageRoot> =
        listRoots().filter { it.kind != StorageRoot.Kind.CATALOG && !(deviceOnly && it.kind == StorageRoot.Kind.SHARE) }

    fun show() {
        scope.launch {
            val favorites = withContext(AppDispatchers.io) {
                LibraryOrder.favorites(context, Prefs(context), roots).filter { it.isDir && !(deviceOnly && Remotes.isRemote(it.path)) && !Remotes.isCatalog(it.path) }
            }
            val labels = ArrayList<CharSequence>()
            val actions = ArrayList<() -> Unit>()
            for (f in favorites) {
                labels.add(f.label?.let { LibraryOrder.labelText(context, it) } ?: f.name)
                actions.add { onPick(f.path) }
            }
            for (root in roots) {
                labels.add(root.name)
                actions.add { onPick(root.path) }
            }
            labels.add(context.getString(R.string.picker_other_folder))
            actions.add { browse(Remotes.file(roots.first().path)) }
            AlertDialog.Builder(context)
                .setTitle(title)
                .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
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
