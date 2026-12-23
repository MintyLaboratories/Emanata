package minty.emanata.catalog

import android.os.Environment
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.util.FileUtils
import java.io.File
import java.util.Collections

/**
 * Where books of online catalogs go when downloaded: folder [FOLDER] where the device's storage
 * opens ([Prefs.locationStart]), those listed as a run in a folder of their own there. Names are
 * made ones any storage takes.
 */
object CatalogDownloads {
    /** The folder's name on storage; lists show it as [minty.emanata.R.string.downloaded_folder]. */
    const val FOLDER = "!Downloaded"

    /** The folder all downloads go to, there or not. [device] is the top of the device's storage. */
    fun top(prefs: Prefs, device: File = Environment.getExternalStorageDirectory()): File = File(OutputLocation.start(prefs, device), FOLDER)

    /** The folder below [top] a book of [folder] goes to: one named after it when its books belong together, else [top] itself. */
    fun folderOf(top: File, folder: CatalogFolder?): File =
        if (folder == null || folder.follows == Follows.NOTHING || folder.whole && folder.books.size < 2) top else File(top, FileUtils.portableName(folder.title))

    /** The name [book]'s file gets. */
    fun nameOf(book: CatalogBook): String = FileUtils.portableName(book.name)

    /** The books waiting for their download or being downloaded, by path. */
    private val under: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** Notes that the book at [path] is to be downloaded; false when it is already. */
    fun begin(path: String): Boolean = under.add(path)

    /** The download of the book at [path] ended, or was given up. */
    fun end(path: String) {
        under -= path
    }
}
