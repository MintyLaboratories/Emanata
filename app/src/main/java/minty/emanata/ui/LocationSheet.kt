package minty.emanata.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.text.InputType
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.catalog.Catalogs
import minty.emanata.data.LocationSpace
import minty.emanata.data.Prefs
import minty.emanata.data.ShareRemoval
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.files.FileWork
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.DocTrees
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.ShareKind
import minty.emanata.net.ShareStore
import minty.emanata.util.AppDispatchers

/**
 * The location picker the app icon crumb opens: every storage root with its icon (a
 * cloud for a WebDAV share, a grid for a folder another app serves), name and free
 * space, the current one highlighted (or a drive just plugged in), then "Add location…":
 * a network share, a folder from another app (the system's folder picker, [DocTrees]), the
 * Internet Archive, which can only be removed, or an OPDS catalog ([CatalogDialog]).
 * A share says "Not reachable" (or why it failed) instead of its free space; tapping it
 * tries it again, a long press edits or removes it, or sets its Location
 * ([Prefs.locationStart]). A long press on the device sets its Location or renames it.
 * Tapping a root hands it to the [Host] activity. [update] redraws an open sheet as
 * drives and shares come and go; the sheet comes back after a rotation, with the name being typed. Free space
 * is read off the main thread and kept ([LocationSpace]): a share's shows as kept and
 * is asked over the network only when that is over an hour old. One known to fail ([Remotes.failed]) is asked anew, saying why it fails.
 */
class LocationSheet : BottomSheetDialogFragment() {
    /** The activity showing the sheet. */
    interface Host {
        /** The storage roots to list now. */
        val locationRoots: List<StorageRoot>

        fun onLocationPicked(root: StorageRoot)

        /** A share was added, edited or removed, or the device renamed. */
        fun onSharesChanged()
    }

    private var list: LinearLayout? = null

    /** Free space being asked for, a row each; tests wait on them. */
    internal val spaceJobs = ArrayList<Job>()

    /** The rows shown, for tests. */
    internal val shownRoots = ArrayList<StorageRoot>()

    /** The dialog asking for the device's name, and its field. */
    private var naming: Pair<AlertDialog, EditText>? = null

    /** What was typed there before the screen was made again, until it is asked for again. */
    private var typed: String? = null

    val isShowing: Boolean get() = dialog?.isShowing == true

    private val host: Host? get() = activity as? Host

    /** The system's folder picker; what it gives is added as a folder from another app. */
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> tree?.let { addTree(it) } }

    @SuppressLint("InflateParams") // A sheet's content has no parent yet.
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.sheet_locations, null)
        list = view.findViewById(R.id.locations_list)
        return BottomSheetDialog(requireContext(), theme).apply {
            setContentView(view)
            // Opens whole: in landscape the collapsed height showed only the first row.
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
            SheetExit.passTouchesWhileLeaving(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        typed = savedInstanceState?.getString(STATE_TYPED)
    }

    override fun onStart() {
        super.onStart()
        host?.let { fill(it.locationRoots) }
        typed?.let(::renameDevice)
        typed = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val now = naming?.takeIf { (dialog, _) -> dialog.isShowing }?.second?.text?.toString() ?: typed
        now?.let { outState.putString(STATE_TYPED, it) }
    }

    override fun onDestroyView() {
        cancelSpace()
        // The name goes on being asked for when only the sheet closes.
        if (!isRemoving) naming?.first?.dismiss()
        list = null
        super.onDestroyView()
    }

    /** Shows [roots] instead, when open. */
    fun update(roots: List<StorageRoot>) {
        if (list != null) fill(roots)
    }

    private fun cancelSpace() {
        spaceJobs.forEach { it.cancel() }
        spaceJobs.clear()
    }

    private fun fill(roots: List<StorageRoot>) {
        val container = list ?: return
        val context = requireContext()
        val current = arguments?.getString(ARG_CURRENT)
        container.removeAllViews()
        shownRoots.clear()
        shownRoots.addAll(roots)
        val details = ArrayList<TextView>()
        val inflater = LayoutInflater.from(context)
        for (root in roots) {
            val row = inflater.inflate(R.layout.item_location, container, false)
            val share = Remotes.idOf(root.path)
            val kind = share?.let { Remotes.share(it)?.kind }
            row.findViewById<ImageView>(R.id.location_icon).setImageResource(
                when (kind) {
                    ShareKind.WEBDAV -> R.drawable.ic_cloud
                    ShareKind.DOCUMENTS -> R.drawable.ic_apps
                    ShareKind.ARCHIVE -> R.drawable.ic_archive_org
                    else -> iconOf(root.kind)
                }
            )
            row.findViewById<TextView>(R.id.location_name).text = root.name
            val detail = row.findViewById<TextView>(R.id.location_detail)
            if (kind?.isCatalog == true) {
                detail.setText(R.string.catalog_address_lost)
                detail.visibility = if (Remotes.share(share)?.addressLost == true) View.VISIBLE else View.GONE
                row.setOnLongClickListener {
                    catalogMenu(share, root)
                    true
                }
            } else if (share != null) {
                detail.setText(R.string.share_connecting)
                detail.visibility = View.VISIBLE
                row.setOnLongClickListener {
                    shareMenu(share, root)
                    true
                }
            } else {
                detail.visibility = View.GONE
                if (root.kind == StorageRoot.Kind.DEVICE) {
                    row.setOnLongClickListener {
                        deviceMenu(root)
                        true
                    }
                }
            }
            details += detail
            row.isActivated = root.path == current
            row.isSelected = root.path == current
            row.setOnClickListener {
                val picked = host
                dismissAllowingStateLoss()
                picked?.onLocationPicked(root)
            }
            container.addView(row)
        }
        container.addView(addRow(inflater, container))
        cancelSpace()
        val spaces = LocationSpace(context)
        for ((i, root) in roots.withIndex()) {
            if (root.kind == StorageRoot.Kind.CATALOG) continue
            val share = Remotes.idOf(root.path)
            val kept = spaces.get(root.path).takeUnless { share != null && Remotes.failed(share) }
            if (kept != null) showSpace(details[i], kept.free, kept.total)
            if (share != null && !spaces.stale(kept)) continue
            spaceJobs += lifecycleScope.launch {
                val space = withContext(AppDispatchers.io) { runCatching { StorageRoots.space(root) } }
                space.fold(
                    onSuccess = { found ->
                        val (free, total) = found ?: run {
                            details[i].visibility = View.GONE
                            return@launch
                        }
                        spaces.put(root.path, free, total)
                        showSpace(details[i], free, total)
                    },
                    onFailure = {
                        details[i].text = context.getString(failureText(it, shareAt(root.path)))
                        details[i].visibility = View.VISIBLE
                    }
                )
            }
        }
    }

    private fun showSpace(detail: TextView, free: Long, total: Long) {
        val context = detail.context
        detail.text = context.getString(
            R.string.location_free,
            Formatter.formatShortFileSize(context, free),
            Formatter.formatShortFileSize(context, total)
        )
        detail.visibility = View.VISIBLE
    }

    /** The "Add location…" row. */
    private fun addRow(inflater: LayoutInflater, container: LinearLayout): View {
        val row = inflater.inflate(R.layout.item_location, container, false)
        row.findViewById<ImageView>(R.id.location_icon).setImageResource(R.drawable.ic_add)
        row.findViewById<TextView>(R.id.location_name).setText(R.string.location_add)
        row.findViewById<View>(R.id.location_detail).visibility = View.GONE
        row.id = R.id.location_add
        row.setOnClickListener { addLocation() }
        return row
    }

    /** Asks what to add: a network share, a folder from another app, the Internet Archive while it is not there, or an OPDS catalog. */
    private fun addLocation() {
        val choices = ArrayList<Pair<Int, () -> Unit>>()
        choices += R.string.share_add to { activity?.let { ShareDialog.show(it, null) } }
        choices += R.string.docs_add to ::pickFromApp
        if (Remotes.share(ArchiveAddress.ID) == null) choices += R.string.catalog_archive to ::addArchive
        choices += R.string.opds_add to { activity?.let { CatalogDialog.show(it, null) } }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.location_add)
            .setItems(choices.map { getString(it.first) }.toTypedArray()) { _, which -> choices[which].second() }
            .show()
    }

    /** Adds the Internet Archive, off the main thread, then tells the [Host]. Nothing is asked of it until it is opened. */
    private fun addArchive() {
        val owner = activity ?: return
        val share = Catalogs.archive(owner)
        val app = owner.applicationContext
        owner.lifecycleScope.launch {
            val added = withContext(NonCancellable + AppDispatchers.io) { runCatching { ShareStore(app).put(share) } }
            added.onSuccess { (owner as? Host)?.onSharesChanged() }.onFailure {
                Log.w(TAG, "Adding a catalog failed", it)
                Toast.makeText(owner, R.string.file_not_done, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun pickFromApp() {
        try {
            pickTree.launch(null)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.docs_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    /** Adds the folder [tree] the system's picker gave, off the main thread, then tells the [Host]. */
    private fun addTree(tree: Uri) {
        val owner = activity ?: return
        val app = owner.applicationContext
        owner.lifecycleScope.launch {
            val added = withContext(NonCancellable + AppDispatchers.io) { runCatching { DocTrees.add(app, tree) } }
            added.onSuccess { (owner as? Host)?.onSharesChanged() }.onFailure {
                Log.w(TAG, "Adding a folder from another app failed", it)
                Toast.makeText(owner, R.string.docs_add_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** The device's Location and name. */
    private fun deviceMenu(root: StorageRoot) {
        AlertDialog.Builder(requireContext())
            .setTitle(root.name)
            .setItems(arrayOf(startLabel(root), getString(R.string.location_rename))) { _, which -> if (which == 0) pickStart(root) else renameDevice() }
            .show()
    }

    /** Asks for the device's name; blank goes back to "Device". [typed] is what was in the field already. */
    private fun renameDevice(typed: String? = null) {
        val context = requireContext()
        val prefs = Prefs(context)
        val input = EditText(context).apply {
            id = R.id.location_name
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = context.getString(R.string.root_device)
            setText(typed ?: prefs.deviceName)
            if (typed == null) selectAll() else setSelection(length())
        }
        val pad = resources.getDimensionPixelSize(R.dimen.space_5)
        val container = LinearLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        naming = AlertDialog.Builder(context)
            .setTitle(R.string.menu_rename)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                prefs.deviceName = input.text.toString()
                host?.onSharesChanged()
            }
            .setNegativeButton(R.string.cancel, null)
            .showTyping(input) to input
    }

    /** "Location…", naming where [root] opens when that is not its top. */
    private fun startLabel(root: StorageRoot): String {
        val below = root.segments(Prefs(requireContext()).locationStart(root.path))
        return if (below.isEmpty()) getString(R.string.location_start_folder) else getString(R.string.location_start_folder_set, below.joinToString("/"))
    }

    /** Browses [root] for the folder it opens at from now on; choosing its top clears it. */
    private fun pickStart(root: StorageRoot) {
        val owner = activity ?: return
        val prefs = Prefs(owner)
        FolderPicker(owner, owner.lifecycleScope, forLocation = true) { picked ->
            prefs.setLocationStart(root.path, picked)
            // The output location may have moved with it.
            (owner as? ListActivity)?.refreshRoots()
            Toast.makeText(owner, owner.getString(R.string.location_start_set, FolderPicker.describe(owner, prefs.locationStart(root.path))), Toast.LENGTH_SHORT).show()
        }.browseFrom(prefs.locationStart(root.path))
    }

    /** Edit or remove the share [id] at [root], or set its Location. */
    private fun shareMenu(id: String, root: StorageRoot) {
        val context = requireContext()
        val name = root.name
        AlertDialog.Builder(context)
            .setTitle(name)
            .setItems(arrayOf(getString(R.string.share_edit), startLabel(root), getString(R.string.share_remove))) { _, which ->
                val owner = activity ?: return@setItems
                if (which == 0) {
                    ShareDialog.show(owner, id)
                } else if (which == 1) {
                    pickStart(root)
                } else {
                    confirmRemove(owner, id, root)
                }
            }
            .show()
    }

    /** Edits or removes the online catalog [id] at [root]; the Internet Archive has nothing to edit. */
    private fun catalogMenu(id: String, root: StorageRoot) {
        val choices = ArrayList<Pair<Int, (FragmentActivity) -> Unit>>()
        if (Remotes.share(id)?.kind == ShareKind.OPDS) choices += R.string.share_edit to { CatalogDialog.show(it, id) }
        choices += R.string.share_remove to { confirmRemove(it, id, root) }
        AlertDialog.Builder(requireContext())
            .setTitle(root.name)
            .setItems(choices.map { getString(it.first) }.toTypedArray()) { _, which -> activity?.let { choices[which].second(it) } }
            .show()
    }

    /**
     * Asks before removing share [id] at [root], offering to forget its favorites, history
     * and bookmarks too (not ticked). What is cached of it goes unasked, once the share is gone
     * from the screen. While a file operation works on the share, it only says so.
     */
    private fun confirmRemove(owner: FragmentActivity, id: String, root: StorageRoot) {
        val app = owner.applicationContext
        fun inUse() = Toast.makeText(owner, owner.getString(R.string.share_remove_in_use, root.name), Toast.LENGTH_LONG).show()
        if (FileWork.usesShare(id)) return inUse()
        val extra = LayoutInflater.from(owner).inflate(R.layout.dialog_check, null)
        extra.findViewById<TextView>(R.id.dialog_message).text = getString(R.string.share_remove_msg, root.name)
        val forget = extra.findViewById<CheckBox>(R.id.dialog_check).apply { setText(R.string.share_remove_library) }
        val share = Remotes.share(id)
        AlertDialog.Builder(owner)
            .setTitle(
                when {
                    share?.kind == ShareKind.DOCUMENTS -> R.string.docs_remove_title
                    share?.kind?.isCatalog == true -> R.string.catalog_remove_title
                    else -> R.string.share_remove_title
                }
            )
            .setView(extra)
            .setPositiveButton(R.string.share_remove) { _, _ ->
                val dropLibrary = forget.isChecked
                owner.lifecycleScope.launch {
                    // Finishes even when the screen closes meanwhile.
                    withContext(NonCancellable) {
                        val removed = withContext(AppDispatchers.io) { runCatching { ShareRemoval.remove(app, id) } }.getOrElse {
                            Log.w(TAG, "Removing a location failed", it)
                            Toast.makeText(app, R.string.file_not_done, Toast.LENGTH_SHORT).show()
                            return@withContext
                        }
                        when {
                            owner.isDestroyed -> Unit
                            removed -> (owner as? Host)?.onSharesChanged()
                            else -> inUse()
                        }
                        if (removed) {
                            if (dropLibrary) ShareRemoval.forgetLists(app, id)
                            withContext(AppDispatchers.io) { ShareRemoval.clearCaches(app, id) }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val TAG = "locations"
        private const val ARG_CURRENT = "current"
        private const val STATE_TYPED = "typed"

        /**
         * Opens the sheet over [activity], which must be a [Host], with [current] highlighted;
         * false when the activity's state is already saved and nothing opened.
         */
        fun show(activity: FragmentActivity, current: StorageRoot?): Boolean {
            val fm = activity.supportFragmentManager
            if (fm.isStateSaved) return false
            find(activity)?.dismiss()
            LocationSheet().apply { arguments = bundleOf(ARG_CURRENT to current?.path) }.show(fm, TAG)
            return true
        }

        /** The sheet open over [activity]; null when none is. */
        fun find(activity: FragmentActivity): LocationSheet? = activity.supportFragmentManager.findFragmentByTag(TAG) as? LocationSheet

        @DrawableRes
        fun iconOf(kind: StorageRoot.Kind): Int = when (kind) {
            StorageRoot.Kind.DEVICE -> R.drawable.ic_tablet
            StorageRoot.Kind.REMOVABLE -> R.drawable.ic_sd_card
            StorageRoot.Kind.USB -> R.drawable.ic_usb
            StorageRoot.Kind.SHARE -> R.drawable.ic_dns
            StorageRoot.Kind.CATALOG -> R.drawable.ic_public
        }

        /** The share holding [path]; null off shares. */
        fun shareAt(path: String): Share? = Remotes.idOf(path)?.let(Remotes::share)

        /** What [share]'s row says when asking it failed with [error]; without a user name, never that a sign-in was refused, and of one item its app refused, never that all access is gone. */
        fun failureText(error: Throwable, share: Share? = null): Int {
            val kind = share?.kind
            val docs = kind == ShareKind.DOCUMENTS
            return when ((error as? RemoteException)?.reason) {
                RemoteException.Reason.DENIED -> when {
                    docs -> if (error.lasting) R.string.docs_denied else R.string.docs_refused
                    kind == ShareKind.ARCHIVE -> R.string.catalog_closed
                    kind == ShareKind.OPDS && !error.lasting -> R.string.catalog_not_allowed
                    share?.addressLost == true -> R.string.catalog_address_lost
                    share?.account?.isEmpty() == true -> R.string.share_no_guest
                    else -> R.string.share_denied
                }
                RemoteException.Reason.BUSY -> R.string.catalog_busy
                RemoteException.Reason.NO_GUEST -> R.string.share_no_guest
                RemoteException.Reason.NO_ENCRYPTION -> R.string.share_no_encryption
                RemoteException.Reason.NO_SHARE -> if (docs) R.string.docs_missing else R.string.share_missing
                RemoteException.Reason.METERED -> R.string.share_metered
                else -> R.string.share_unreachable
            }
        }

        /** What stopped [share], by its name (one argument), when asking it failed with [error]; as [failureText]. */
        fun failureTextNamed(error: Throwable, share: Share? = null): Int {
            val kind = share?.kind
            val docs = kind == ShareKind.DOCUMENTS
            return when ((error as? RemoteException)?.reason) {
                RemoteException.Reason.DENIED -> when {
                    // The name is the location's, which can still be read.
                    docs -> if (error.lasting) R.string.docs_denied_named else R.string.docs_refused
                    kind == ShareKind.ARCHIVE -> R.string.catalog_closed_named
                    kind == ShareKind.OPDS && !error.lasting -> R.string.catalog_not_allowed_named
                    share?.addressLost == true -> R.string.catalog_address_lost_named
                    share?.account?.isEmpty() == true -> R.string.share_no_guest_named
                    else -> R.string.share_denied_named
                }
                RemoteException.Reason.BUSY -> R.string.catalog_busy_named
                RemoteException.Reason.UNLISTED -> R.string.catalog_unlisted_named
                RemoteException.Reason.NO_GUEST -> R.string.share_no_guest_named
                RemoteException.Reason.NO_ENCRYPTION -> R.string.share_no_encryption_named
                RemoteException.Reason.NO_SHARE -> if (docs) R.string.docs_missing_named else R.string.share_missing_named
                RemoteException.Reason.METERED -> R.string.share_metered_named
                else -> R.string.share_unreachable_named
            }
        }
    }
}
