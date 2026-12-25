package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.ComicFolders
import minty.emanata.data.Crumb
import minty.emanata.data.Crumbs
import minty.emanata.data.MissingFolder
import minty.emanata.data.RemovalNotices
import minty.emanata.data.StorageRoot
import minty.emanata.files.FileSpaces
import minty.emanata.files.Transfer
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import minty.emanata.util.NaturalOrder
import java.io.File

/**
 * The folder picker's one dialog: the folder shown as crumbs ("Storage" for the
 * phone storage root) with a house button to that root, then `..` and the folders
 * in it, suggested ones highlighted. Tapping a folder, `..` or a crumb, the house
 * or the back key (as `..`) changes the dialog in place; OK picks the folder shown,
 * New makes a folder in it and moves there. `..` at a device volume's root leads to
 * the volume list (phone storage, SD cards, USB drives), where OK and New are off;
 * at the phone storage root only while another volume is mounted. The roots are
 * [listRoots]'s, listed again whenever a volume comes or goes ([volumesChanged]). Folders are read
 * in [scope] off the main thread; the dialog shows once the first folder is read,
 * and each later one replaces the list when it is read, a newer move winning over
 * an older one still reading; going back up shows a list where it was left. [forLocation] marks picking a root's Location:
 * New then takes a warning color at a volume's root.
 */
class FolderBrowser(
    private val context: Context,
    private val scope: CoroutineScope,
    private val listRoots: () -> List<StorageRoot>,
    private val forLocation: Boolean = false,
    private val onPick: (String) -> Unit
) {
    @SuppressLint("InflateParams") // A dialog's content has no parent yet.
    private val view: View = LayoutInflater.from(context).inflate(R.layout.dialog_folder_picker, null)
    private val crumbBar: CrumbBar = view.findViewById(R.id.picker_crumbs)
    private val home: ImageButton = view.findViewById(R.id.picker_home)
    private val progress: View = view.findViewById(R.id.picker_progress)
    private val list: ListView = view.findViewById(R.id.picker_list)
    private val empty: TextView = view.findViewById(R.id.picker_empty)
    private val rows = RowAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val showProgress = Runnable { progress.visibility = View.VISIBLE }

    private var roots: List<StorageRoot> = listRoots()

    /** The roots as the crumbs name them: the phone storage root is "Storage". */
    private val crumbRoots: List<StorageRoot>
        get() = roots.map {
            if (it.kind == StorageRoot.Kind.DEVICE) it.copy(name = context.getString(R.string.picker_storage)) else it
        }

    /** The volume list: phone storage, then SD cards and USB drives. */
    private val volumes: List<StorageRoot> get() = crumbRoots.filter { it.kind != StorageRoot.Kind.SHARE }

    /** The phone storage root, where the house leads. */
    private val storage: String = roots.first().path

    /** The folder shown, which OK picks; null until the first one is read, and on the volume list. */
    var shown: File? = null
        private set

    /** True while the volume list is shown. */
    var atVolumes = false
        private set

    /** The folder moved to last, shown once it is read. */
    private var heading: File? = null

    /** Follows the volumes while the dialog is open. */
    private var watching: Job? = null

    /** Where `..` and the back key lead from what is shown; null at the top. */
    private var up: (() -> Unit)? = null

    /** Reads the folder moved to last, or makes the new folder. */
    @VisibleForTesting
    var reading: Job? = null
        private set

    /** Looks for books in the folders shown ([ComicFolders]). */
    @VisibleForTesting
    var suggesting: Job? = null
        private set

    /** Paths of the folders shown that are suggested. */
    private val suggested = HashSet<String>()

    /** Where the list is to be scrolled, from [scrollTo] until it is laid out there. */
    private var due: Place? = null

    /** The first row on screen, and how far down it starts. */
    private class Place(val row: Int, val top: Int)

    /** Where the list was as a folder in it was opened, by path: going back up shows it there. */
    private val left = HashMap<String, Place>()

    private var dialog: AlertDialog? = null

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            up?.invoke()
        }
    }

    init {
        crumbBar.showLocations = false
        crumbBar.onCrumbClick = { open(Remotes.file(it.path)) }
        home.setOnClickListener { open(Remotes.file(storage)) }
        list.adapter = rows
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> due = null }
        list.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.items[position]) {
                is Row.Up -> up?.invoke()
                is Row.Folder -> open(row.dir)
                is Row.Volume -> open(Remotes.file(row.root.path))
            }
        }
    }

    /** Scrolls the list to [place]; for null, to its first row. */
    private fun scrollTo(place: Place?) {
        val at = place ?: Place(0, 0)
        due = at
        list.setSelectionFromTop(at.row, at.top)
    }

    /** The place to show [dir] at, moving there from the folder shown: where it was left for one inside it, else none. */
    private fun placeOf(dir: File): Place? {
        val path = dir.absolutePath
        val from = shown?.absolutePath ?: return null
        if (from != path && Transfer.isWithin(path, from)) {
            left[from] = due ?: Place(list.firstVisiblePosition, (list.getChildAt(0)?.top ?: 0) - list.paddingTop)
        }
        return if (from != path && Transfer.isWithin(from, path)) left.remove(path) else null
    }

    /** Drops the read and the search under way. */
    private fun stop() {
        reading?.cancel()
        suggesting?.cancel()
        handler.removeCallbacks(showProgress)
    }

    /**
     * Moves to [dir]. A [dir] gone by then moves to its nearest existing parent instead,
     * saying so, or to the phone storage root when its whole root is gone. A share that
     * fails to list shows [dir] empty with the reason, so nothing on it is taken for gone.
     */
    fun open(dir: File) {
        stop()
        heading = dir
        if (dialog != null) handler.postDelayed(showProgress, PROGRESS_DELAY_MS)
        reading = scope.launch {
            val listed = withContext(AppDispatchers.io) { runCatching { foldersIn(dir) } }
            val failure = listed.exceptionOrNull()
            if (failure != null && dir is RemoteFile) {
                val name = StorageRoot.bound(dir.absolutePath, roots)?.name.orEmpty()
                show(dir, emptyList(), context.getString(LocationSheet.failureTextNamed(failure, LocationSheet.shareAt(dir.absolutePath)), name))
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
        val place = placeOf(dir)
        shown = dir
        atVolumes = false
        bindRows(dir, folders.map { Row.Folder(it) })
        scrollTo(place)
        empty.text = failure ?: context.getString(R.string.picker_empty)
        empty.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        crumbBar.show(Crumbs.of(path, crumbRoots))
        home.visibility = if (path == storage) View.GONE else View.VISIBLE
        if (dialog == null) {
            dialog = create().also { it.show() }
            watching = scope.launch { StorageWatcher.follow(context, ::volumesChanged) }
        }
        updateButtons()
        suggest(dir, folders)
    }

    /** Lists [folders] of [dir], under `..` where it has an [up]. */
    private fun bindRows(dir: File, folders: List<Row.Folder>) {
        val path = dir.absolutePath
        val root = StorageRoot.bound(path, roots)
        up = when {
            root == null -> null
            path != root.path -> dir.parentFile?.let { parent -> { open(Remotes.file(parent.absolutePath)) } }
            root.kind == StorageRoot.Kind.SHARE -> null
            path != storage || volumes.size > 1 -> ::showVolumes
            else -> null
        }
        back.isEnabled = up != null
        rows.items = listOfNotNull<Row>(up?.let { Row.Up }) + folders
    }

    /**
     * Lists the roots again: the volume list shows them, and `..` comes or goes at the phone
     * storage root. A folder shown or being read on a volume now gone gives way to the phone
     * storage root, saying so unless the screen below just did ([RemovalNotices]).
     */
    private fun volumesChanged() {
        val before = roots
        roots = listRoots()
        RemovalNotices.forget(roots)
        if (roots == before) return
        val at = heading.takeIf { reading?.isActive == true } ?: shown
        val gone = at?.let { StorageRoot.removed(it.absolutePath, before, roots) }
        when {
            gone != null -> {
                if (RemovalNotices.toTell(gone)) {
                    Toast.makeText(context, context.getString(R.string.location_removed, gone.name), Toast.LENGTH_SHORT).show()
                }
                newFolderDialog?.dismiss()
                open(Remotes.file(storage))
            }
            atVolumes -> rows.items = volumes.map { Row.Volume(it) }
            else -> shown?.let { bindRows(it, rows.items.filterIsInstance<Row.Folder>()) }
        }
    }

    /** Shows the volume list in place of a folder. */
    private fun showVolumes() {
        stop()
        progress.visibility = View.INVISIBLE
        shown = null
        atVolumes = true
        up = null
        back.isEnabled = false
        suggested.clear()
        rows.items = volumes.map { Row.Volume(it) }
        scrollTo(null)
        empty.visibility = View.GONE
        crumbBar.show(listOf(Crumb(context.getString(R.string.picker_volumes), "", isRoot = true)))
        home.visibility = View.VISIBLE
        updateButtons()
    }

    /** True when [dir] is the root of a device volume (phone storage, an SD card, a USB drive). */
    private fun atVolumeRoot(dir: File): Boolean {
        val root = StorageRoot.bound(dir.absolutePath, roots) ?: return false
        return root.kind != StorageRoot.Kind.SHARE && dir.absolutePath == root.path
    }

    /** OK and New work on a folder only; New warns at a volume's root when picking a root's Location. */
    private fun updateButtons() {
        val d = dialog ?: return
        val dir = shown
        d.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = dir != null
        val new = d.getButton(DialogInterface.BUTTON_NEUTRAL) ?: return
        new.isEnabled = dir != null
        val normal = new.getTag(R.id.picker_plain_color) as? ColorStateList
            ?: new.textColors.also { new.setTag(R.id.picker_plain_color, it) }
        val warn = forLocation && dir != null && atVolumeRoot(dir)
        new.setTextColor(if (warn) ColorStateList.valueOf(MaterialColors.getColor(new, com.google.android.material.R.attr.colorTertiary)) else normal)
    }

    /**
     * Highlights the suggested folders among [folders] of [dir]: those named like comics
     * at once, then those holding books, looked for breadth first (every folder's own
     * files before any folder below), on device storage only.
     */
    private fun suggest(dir: File, folders: List<File>) {
        suggested.clear()
        if (dir is RemoteFile) return
        folders.filter { ComicFolders.namedLikeComics(it.name) }.mapTo(suggested) { it.absolutePath }
        if (suggested.isNotEmpty()) rows.notifyDataSetChanged()
        val rest = folders.filter { it.absolutePath !in suggested }
        if (rest.isEmpty()) return
        suggesting = scope.launch {
            val budget = ComicFolders.Budget()
            val below = ArrayList<Pair<File, List<File>>>()
            for (f in rest) {
                val look = withContext(AppDispatchers.io) { budget.look(f) }
                if (look == null) {
                    if (budget.spent) break else continue
                }
                if (look.hasBooks) mark(f) else below.add(f to look.folders)
            }
            for ((f, subs) in below) {
                for (sub in subs) {
                    val look = withContext(AppDispatchers.io) { budget.look(sub) }
                    if (look == null) {
                        if (budget.spent) return@launch else continue
                    }
                    if (look.hasBooks) {
                        mark(f)
                        break
                    }
                }
            }
        }
    }

    private fun mark(folder: File) {
        suggested.add(folder.absolutePath)
        rows.notifyDataSetChanged()
    }

    /** Asks for a name and makes that folder in the folder shown; the name reads "Emanata" at a volume's root. */
    private fun askNewFolder() {
        val dir = shown ?: return
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = context.getString(R.string.new_folder_hint)
            if (atVolumeRoot(dir)) {
                setText(NEW_AT_ROOT)
                selectAll()
            }
        }
        val pad = context.resources.getDimensionPixelSize(R.dimen.space_5)
        val container = LinearLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        newFolderDialog = AlertDialog.Builder(context)
            .setTitle(R.string.menu_new_folder)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ -> makeFolder(dir, input.text.toString().trim()) }
            .setNegativeButton(R.string.cancel, null)
            .showTyping(input)
    }

    /** The name dialog last opened by New. */
    @VisibleForTesting
    var newFolderDialog: AlertDialog? = null
        private set

    /** Makes folder [name] in [dir], even when the dialog closes meanwhile, and moves into it; a newer move wins over it. */
    private fun makeFolder(dir: File, name: String) {
        if (name.isEmpty()) return
        if (!FileUtils.isSafeName(name)) {
            Toast.makeText(context, R.string.invalid_name, Toast.LENGTH_SHORT).show()
            return
        }
        stop()
        val path = Transfer.child(dir.absolutePath, name)
        reading = scope.launch {
            val failure = AskedWrites.make {
                val space = FileSpaces.of(path)
                when {
                    runCatching { space.stat(path) }.getOrNull() != null -> context.getString(R.string.file_exists)
                    else -> runCatching { space.mkdir(path) }.exceptionOrNull()?.let { newFolderFailure(context, it) }
                }
            }
            if (failure != null) {
                Toast.makeText(context, failure, Toast.LENGTH_SHORT).show()
                return@launch
            }
            open(Remotes.file(path))
        }
    }

    /** True from the first move until the dialog closes. */
    val isOpen: Boolean get() = dialog?.isShowing ?: (reading?.isActive == true)

    /** Closes the dialog, and the name New asks for, picking nothing. */
    fun close() {
        stop()
        newFolderDialog?.dismiss()
        dialog?.dismiss()
    }

    private fun create(): AlertDialog {
        val d = AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton(R.string.ok) { _, _ -> shown?.let { onPick(it.absolutePath) } }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.picker_new, null)
            .create()
        d.onBackPressedDispatcher.addCallback(back)
        d.setOnShowListener {
            // Set here, so New opens its question without closing the picker.
            d.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { askNewFolder() }
            updateButtons()
        }
        d.setOnDismissListener {
            stop()
            watching?.cancel()
        }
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

        /** A changed list keeps its scroll as last laid out, dropping one still [due], which is asked for again. */
        override fun notifyDataSetChanged() {
            super.notifyDataSetChanged()
            due?.let { list.setSelectionFromTop(it.row, it.top) }
        }

        override fun getCount() = items.size
        override fun getItem(position: Int): Row = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_picker_folder, parent, false)
            val icon = row.findViewById<ImageView>(R.id.picker_row_icon)
            val name = row.findViewById<TextView>(R.id.picker_row_name)
            val plain = name.getTag(R.id.picker_plain_color) as? ColorStateList
                ?: name.textColors.also { name.setTag(R.id.picker_plain_color, it) }
            var highlight = false
            when (val item = items[position]) {
                is Row.Up -> {
                    icon.setImageResource(R.drawable.ic_parent_folder)
                    name.text = context.getString(R.string.picker_parent)
                    row.contentDescription = context.getString(R.string.picker_parent_description)
                }
                is Row.Folder -> {
                    icon.setImageResource(R.drawable.ic_folder)
                    name.text = StorageRoot.folderName(item.dir.absolutePath, roots)
                    highlight = item.dir.absolutePath in suggested
                    row.contentDescription = if (highlight) context.getString(R.string.picker_suggested, name.text) else null
                }
                is Row.Volume -> {
                    icon.setImageResource(LocationSheet.iconOf(item.root.kind))
                    name.text = item.root.name
                    row.contentDescription = null
                }
            }
            val primary = MaterialColors.getColor(row, androidx.appcompat.R.attr.colorPrimary)
            val iconColor = if (highlight) primary else MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurfaceVariant)
            icon.imageTintList = ColorStateList.valueOf(iconColor)
            name.setTextColor(if (highlight) ColorStateList.valueOf(primary) else plain)
            return row
        }
    }

    companion object {
        /** How long a folder may take to read before the dialog shows it is reading. */
        const val PROGRESS_DELAY_MS = 300L

        /** The name New offers at a volume's root. */
        const val NEW_AT_ROOT = "Emanata"

        /** Why a new folder could not be made, [error] being what its space threw, for the user. */
        fun newFolderFailure(context: Context, error: Throwable): String =
            FileProblemText.reason(context, error) ?: context.getString(R.string.new_folder_failed)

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
