package minty.emanata.ui

import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.Crumb
import minty.emanata.data.Crumbs
import minty.emanata.data.MissingFolder
import minty.emanata.data.StorageRoot
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.util.AppDispatchers
import minty.emanata.util.NaturalOrder
import java.io.File

/**
 * The folder picker's one dialog: the folder shown as crumbs ("Storage" for the
 * phone storage root) with a house button to that root, then `..` and the folders
 * in it. Tapping a folder, `..` or a crumb, the house or the back key (as `..`)
 * changes the dialog in place; OK picks the folder shown. `..` at a device volume's
 * root leads to the volume list (phone storage, SD cards, USB drives), where OK is
 * off; at the phone storage root only while another volume is mounted. Folders are
 * read in [scope] off the main thread; the dialog shows once the first folder is
 * read, and each later one replaces the list when it is read, a newer move winning
 * over an older one still reading.
 */
class FolderBrowser(
    private val context: Context,
    private val scope: CoroutineScope,
    private val roots: List<StorageRoot>,
    private val onPick: (String) -> Unit
) {
    private val view: View = LayoutInflater.from(context).inflate(R.layout.dialog_folder_picker, null)
    private val crumbBar: CrumbBar = view.findViewById(R.id.picker_crumbs)
    private val home: ImageButton = view.findViewById(R.id.picker_home)
    private val progress: View = view.findViewById(R.id.picker_progress)
    private val list: ListView = view.findViewById(R.id.picker_list)
    private val empty: TextView = view.findViewById(R.id.picker_empty)
    private val rows = RowAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val showProgress = Runnable { progress.visibility = View.VISIBLE }

    /** The roots as the crumbs name them: the phone storage root is "Storage". */
    private val crumbRoots = roots.map {
        if (it.kind == StorageRoot.Kind.DEVICE) it.copy(name = context.getString(R.string.picker_storage)) else it
    }

    /** The volume list: phone storage, then SD cards and USB drives. */
    private val volumes = crumbRoots.filter { it.kind != StorageRoot.Kind.SHARE }

    /** The phone storage root, where the house leads. */
    private val storage: String = roots.first().path

    /** The folder shown, which OK picks; null until the first one is read, and on the volume list. */
    var shown: File? = null
        private set

    /** True while the volume list is shown. */
    var atVolumes = false
        private set

    /** Where `..` and the back key lead from what is shown; null at the top. */
    private var up: (() -> Unit)? = null

    /** Reads the folder moved to last. */
    @VisibleForTesting
    var reading: Job? = null
        private set

    private var dialog: AlertDialog? = null

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            up?.invoke()
        }
    }

    init {
        crumbBar.locationsButton.visibility = View.GONE
        crumbBar.onCrumbClick = { open(Remotes.file(it.path)) }
        home.setOnClickListener { open(Remotes.file(storage)) }
        list.adapter = rows
        list.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.items[position]) {
                is Row.Up -> up?.invoke()
                is Row.Folder -> open(row.dir)
                is Row.Volume -> open(Remotes.file(row.root.path))
            }
        }
    }

    /** Drops the read under way. */
    private fun stop() {
        reading?.cancel()
        handler.removeCallbacks(showProgress)
    }

    /**
     * Moves to [dir]. A [dir] gone by then moves to its nearest existing parent instead,
     * saying so, or to the phone storage root when its whole root is gone. A share that
     * fails to list shows [dir] empty with the reason, so nothing on it is taken for gone.
     */
    fun open(dir: File) {
        stop()
        if (dialog != null) handler.postDelayed(showProgress, PROGRESS_DELAY_MS)
        reading = scope.launch {
            val listed = withContext(AppDispatchers.io) { runCatching { foldersIn(dir) } }
            val failure = listed.exceptionOrNull()
            if (failure != null && dir is RemoteFile) {
                val name = StorageRoot.bound(dir.absolutePath, roots)?.name.orEmpty()
                show(dir, emptyList(), context.getString(LocationSheet.failureTextNamed(failure), name))
                return@launch
            }
            val folders = listed.getOrNull()
            if (folders == null) {
                val found = withContext(AppDispatchers.io) {
                    MissingFolder.nearest(dir.absolutePath, roots) { Remotes.file(it).isDirectory }?.let { Remotes.file(it) }
                        ?: Remotes.file(storage).takeIf { it.isDirectory }
                }
                Toast.makeText(context, R.string.folder_gone, Toast.LENGTH_SHORT).show()
                if (found != null && found != dir) {
                    open(found)
                } else {
                    handler.removeCallbacks(showProgress)
                    progress.visibility = View.INVISIBLE
                }
                return@launch
            }
            show(dir, folders, null)
        }
    }

    /** Shows [folders] of [dir], or [failure] in their place, and the dialog if not yet shown. */
    private fun show(dir: File, folders: List<File>, failure: String?) {
        handler.removeCallbacks(showProgress)
        progress.visibility = View.INVISIBLE
        val path = dir.absolutePath
        val root = StorageRoot.bound(path, roots)
        shown = dir
        atVolumes = false
        up = when {
            root == null -> null
            path != root.path -> dir.parentFile?.let { parent -> { open(Remotes.file(parent.absolutePath)) } }
            root.kind == StorageRoot.Kind.SHARE -> null
            path != storage || volumes.size > 1 -> ::showVolumes
            else -> null
        }
        back.isEnabled = up != null
        rows.items = listOfNotNull<Row>(up?.let { Row.Up }) + folders.map { Row.Folder(it) }
        list.setSelection(0)
        empty.text = failure ?: context.getString(R.string.picker_empty)
        empty.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        crumbBar.show(Crumbs.of(path, crumbRoots))
        home.visibility = if (path == storage) View.GONE else View.VISIBLE
        if (dialog == null) dialog = create().also { it.show() }
        updateButtons()
    }

    /** Shows the volume list in place of a folder. */
    private fun showVolumes() {
        stop()
        progress.visibility = View.INVISIBLE
        shown = null
        atVolumes = true
        up = null
        back.isEnabled = false
        rows.items = volumes.map { Row.Volume(it) }
        list.setSelection(0)
        empty.visibility = View.GONE
        crumbBar.show(listOf(Crumb(context.getString(R.string.picker_volumes), "", isRoot = true)))
        home.visibility = View.VISIBLE
        updateButtons()
    }

    /** OK works on a folder only. */
    private fun updateButtons() {
        val d = dialog ?: return
        d.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = shown != null
    }

    private fun create(): AlertDialog {
        val d = AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ -> shown?.let { onPick(it.absolutePath) } }
            .setNegativeButton(R.string.cancel, null)
            .create()
        d.onBackPressedDispatcher.addCallback(back)
        d.setOnDismissListener { stop() }
        return Immersive.follow(d)
    }

    /** A row: `..`, a folder to go into, or a volume on the volume list. */
    sealed class Row {
        object Up : Row()
        class Folder(val dir: File) : Row()
        class Volume(val root: StorageRoot) : Row()
    }

    inner class RowAdapter : BaseAdapter() {
        var items: List<Row> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        override fun getCount() = items.size
        override fun getItem(position: Int): Row = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_picker_folder, parent, false)
            val icon = row.findViewById<ImageView>(R.id.picker_row_icon)
            val name = row.findViewById<TextView>(R.id.picker_row_name)
            when (val item = items[position]) {
                is Row.Up -> {
                    icon.setImageResource(R.drawable.ic_parent_folder)
                    name.text = context.getString(R.string.picker_parent)
                    row.contentDescription = context.getString(R.string.picker_parent_description)
                }
                is Row.Folder -> {
                    icon.setImageResource(R.drawable.ic_folder)
                    name.text = item.dir.name
                    row.contentDescription = null
                }
                is Row.Volume -> {
                    icon.setImageResource(LocationSheet.iconOf(item.root.kind))
                    name.text = item.root.name
                    row.contentDescription = null
                }
            }
            return row
        }
    }

    companion object {
        /** How long a folder may take to read before the dialog shows it is reading. */
        const val PROGRESS_DELAY_MS = 300L

        /** The folders in [dir] by name, dot-folders left out; null when [dir] is gone. Throws when its share fails. Blocking. */
        fun foldersIn(dir: File): List<File>? {
            val all: List<File> = if (dir is RemoteFile) {
                try {
                    dir.entries()
                } catch (e: RemoteException) {
                    if (e.reason != RemoteException.Reason.MISSING) throw e
                    // The stat kept from its parent's listing would still call it a folder.
                    Remotes.forgetStat(dir.absolutePath)
                    return null
                }
            } else {
                if (!dir.isDirectory) return null
                dir.listFiles()?.toList().orEmpty()
            }
            return all.filter { it.isDirectory && !it.name.startsWith(".") }.sortedWith(compareBy(NaturalOrder) { it.name })
        }
    }
}
