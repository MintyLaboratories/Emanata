package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.text.InputType
import android.text.StaticLayout
import android.text.TextPaint
import android.text.format.Formatter
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.catalog.CatalogDownloads
import minty.emanata.R
import minty.emanata.compact.FlatNames
import minty.emanata.compact.PackFolders
import minty.emanata.data.Library
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.Node
import minty.emanata.files.Transfer
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.net.WriteBack
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import minty.emanata.util.Formats
import minty.emanata.util.asSentence
import minty.emanata.util.listed
import java.io.File
import java.util.Locale
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The file operations of the library's selection, on the device and on shares: Rename,
 * Delete, and Move or Copy, which pick the items up ([FileClipboard]) for a Paste bubble
 * to put into the folder browsed; for books, Compact, Make compatible and Repack as CBZ
 * ([FileJobs.rebuild]); for folders of loose images, Pack ([FileJobs.pack]); and for both,
 * Upscale ([FileJobs.upscale]). Each runs as one queued [FileWork], over its items one
 * at a time, going on past one that fails; its progress shows on its bubble, and its
 * outcome as a toast, saying how many were done when not all. Favorites, history,
 * bookmarks and all else kept for an item follow it when it moves or is renamed, and go
 * when it is deleted.
 */
internal class FileActions(
    private val activity: AppCompatActivity,
    private val library: Library,
    private val prefs: Prefs,
    /** Names the location a path is on: "Device", or the share's name. */
    private val placeOf: (String) -> String,
    /** Hears each finished operation, after its outcome was told. */
    private val onFinished: (FileWork.Outcome) -> Unit,
    /** Hears the picks waiting change. */
    private val onClipChanged: () -> Unit,
    /** Names the folder at a path, as its crumb does. */
    private val folderNameOf: (String) -> String = { File(it).name },
    /** Tells an outcome with a way to the new file on the device at a path; null to tell it as any other. */
    private val onSaved: ((text: String, path: String) -> Unit)? = null
) {
    /** Operations this screen saw unfinished, by id. */
    private val watching = HashSet<Long>()

    /** Picks whose Paste is being checked or asked about, by id: another tap on it waits. */
    private val pasting = HashSet<Long>()

    private val texts = OutcomeText(activity)

    private val notificationAsk = NotificationAsk(activity, prefs)

    /** The operations' work, holding nothing of this screen; lambdas queued take it as a local. */
    private val jobs = FileJobs(activity, library, prefs)

    /** What "Embed metadata" offers in the Embed dialog. */
    private val sources = EmbedSources(activity, library, prefs)

    /** The reviews under way, outliving this screen's rotation. */
    private val reviews by lazy { EmbedReviews.of(activity) }

    private val planning = ArrayList<Job>()

    /** Every planning of an operation this screen started (Pack, Paste and their questions), ended or not. */
    internal val launched: List<Job> get() = planning

    /** True while a planning of an operation started here still runs. */
    internal val busy: Boolean get() = planning.any { !it.isCompleted }

    /** For what was confirmed: ends with its work, not with the screen. */
    private val confirmed = CoroutineScope(SupervisorJob() + AppDispatchers.main)

    /** Runs [block] on the screen's scope, kept in [launched]. */
    private fun launchPlan(block: suspend CoroutineScope.() -> Unit): Job = activity.lifecycleScope.launch(block = block).also { planning += it }

    /** [launchPlan] for what was confirmed already: gone through with though the screen closes or is made anew before or meanwhile, up to a question ([asks]). */
    private fun launchConfirmed(block: suspend CoroutineScope.() -> Unit): Job = confirmed.launch(block = block).also { planning += it }

    /** Whether the screen is still there to ask on. */
    private val asks: Boolean get() = !activity.isDestroyed

    /** Looks books up for the Upscale sheet: another tap waits for it. */
    private var looking: Job? = null

    init {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { tellLeft() }
                FileWork.watch(::follow)
            }
        }
    }

    // ------------------------------------------------------------------ rename

    /** A dialog asking for a name, with its [input]: the new one of the item at [path], or that of a new folder in it when [inside]. */
    class Naming(val path: String, val inside: Boolean, private val dialog: AlertDialog, private val input: EditText) {
        /** What is typed by now; null once it was answered. */
        val typed: String? get() = input.text.toString().takeIf { dialog.isShowing }

        fun close() = dialog.dismiss()
    }

    /** The naming dialog opened last, for the screen to open again with what was typed as it is made anew. */
    var naming: Naming? = null

    /** Asks for a new name for [file]; [typed] is what was in the field already. */
    fun rename(file: File, typed: String? = null) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = activity.getString(R.string.page_info_name)
            if (typed != null) {
                setText(typed)
                setSelection(typed.length)
                return@apply
            }
            setText(file.name)
            // The name without its extension is picked, ready to type over.
            val dot = file.name.lastIndexOf('.')
            if (dot > 0 && !file.isDirectory) setSelection(0, dot) else selectAll()
        }
        val container = LinearLayout(activity).apply {
            setPadding(48, 24, 48, 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.menu_rename)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty() || name == file.name) return@setPositiveButton
                if (!FileUtils.isSafeName(name)) {
                    toast(activity.getString(R.string.invalid_name))
                    return@setPositiveButton
                }
                renameTo(file.absolutePath, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .showTyping(input)
        naming = Naming(file.absolutePath, inside = false, dialog, input)
    }

    private fun renameTo(path: String, name: String) {
        val jobs = this.jobs
        val chosen = jobs.look(listOf(path))
        start(FileWork.Kind.RENAME, File(path).name, listOf(path)) { jobs.rename(path, name, chosen) }
    }

    // ------------------------------------------------------------------ delete

    /**
     * Deletes [selected] once confirmed, asking once for all of them, but for those inside a
     * folder among them ([FileClipboard.outermost]); [onConfirmed] runs as the deleting is queued.
     */
    fun delete(selected: List<FileClipboard.Item>, onConfirmed: () -> Unit = {}) {
        val items = FileClipboard.outermost(selected)
        val first = items.firstOrNull() ?: return
        val place = items.map { placeOf(it.path) }.distinct().listed(activity)
        val res = activity.resources
        val (title, message) = if (items.size == 1) {
            activity.getString(R.string.delete_item_title, first.name) to
                activity.getString(if (first.isDir) R.string.delete_folder_msg else R.string.delete_file_msg, place)
        } else {
            res.getQuantityString(R.plurals.delete_items_title, items.size, items.size) to
                res.getQuantityString(
                    if (items.any { it.isDir }) R.plurals.delete_items_folders_msg else R.plurals.delete_items_msg,
                    items.size, items.size, place
                )
        }
        confirm(activity, title, message, R.string.delete) {
            onConfirmed()
            val jobs = this.jobs
            val chosen = jobs.look(items.map { it.path })
            val held = jobs.lookInside(items)
            val asked = FileJobs.WaitingDeletes.ask()
            val unrun = {
                FileJobs.WaitingDeletes.done(asked)
                0
            }
            start(FileWork.Kind.DELETE, first.name, items.map { it.path }, unrun = unrun) { p ->
                try {
                    jobs.delete(items, chosen, p, asked, held)
                } finally {
                    FileJobs.WaitingDeletes.done(asked)
                }
            }
        }
    }

    // ------------------------------------------------------------------ compact

    /** [rebuild] compacting the books at [paths], or with [compatible] making them compatible. */
    fun rebuild(paths: List<String>, compatible: Boolean, onConfirmed: () -> Unit = {}) =
        rebuild(paths, if (compatible) FileJobs.Rebuild.COMPATIBLE else FileJobs.Rebuild.COMPACT, onConfirmed)

    /**
     * Rebuilds the books at [paths] as [how] says once confirmed: compacts them losslessly,
     * makes their pages in formats few reader apps open ones every reader app opens, or repacks
     * them as CBZ. The dialog says how long it takes ([TimeText]), warns, and offers In place
     * (remembered, shared by all three), for Compact Skip hidden pages (off each time), for
     * books on shares Write back to share ([WriteBackRow]), without which nothing there is
     * replaced, and Embed metadata with Review ([EmbedRow]). What crosses a metered connection
     * follows "Actions I start on metered connections" ([weighed]).
     * One queued operation, a book at a time; [onConfirmed] runs as it is queued.
     */
    fun rebuild(paths: List<String>, how: FileJobs.Rebuild, onConfirmed: () -> Unit = {}) {
        val first = paths.firstOrNull() ?: return
        if (blocked(paths)) return
        val (one, many) = when (how) {
            FileJobs.Rebuild.COMPACT -> R.string.compact_title_one to R.plurals.compact_title
            FileJobs.Rebuild.COMPATIBLE -> R.string.compatible_title_one to R.plurals.compatible_title
            FileJobs.Rebuild.REPACK -> R.string.repack_title_one to R.plurals.repack_title
            FileJobs.Rebuild.UPSCALE -> throw IllegalArgumentException("Upscale needs its models: startUpscale")
        }
        val title = if (paths.size == 1) activity.getString(one, File(first).name) else activity.resources.getQuantityString(many, paths.size, paths.size)
        val message = when (how) {
            FileJobs.Rebuild.COMPACT -> R.string.compact_warning
            FileJobs.Rebuild.COMPATIBLE -> R.string.compatible_message
            FileJobs.Rebuild.REPACK, FileJobs.Rebuild.UPSCALE -> R.string.repack_message
        }
        val view = compactOptions(activity, prefs, skipHidden = how == FileJobs.Rebuild.COMPACT, message = activity.getText(message))
        val inPlace = view.findViewById<MaterialSwitch>(R.id.compact_in_place)
        val skip = view.findViewById<MaterialSwitch>(R.id.compact_skip_hidden)
        val embed = EmbedRow(activity, view, prefs, sources, paths)
        // Books are listed for it only while the dialog shows, or once confirmed.
        val asked = AtomicBoolean(true)
        val plans = jobs.plans(paths, how) { asked.get() }
        val savedIn = if (paths.any(Remotes::isRemote)) FolderPicker.describe(activity, OutputLocation.place(prefs).dir.path).toString() else ""
        var changed: () -> Unit = {}
        val writeBack = WriteBackRow(view, paths, ShareStore(activity), savedIn) { changed() }
        var forecast = jobs.forecast(plans, how, writeBack.writeBack())
        var telling = TimeText.show(view.findViewById(R.id.convert_estimate), activity.lifecycleScope, forecast)
        // Only what goes back to a share is replaced there.
        val nothingHere = paths.all(Remotes::isRemote)
        var replace = inPlace.isChecked
        fun offerInPlace() {
            val can = !nothingHere || writeBack.writeBack().isNotEmpty()
            if (inPlace.isEnabled) replace = inPlace.isChecked
            inPlace.isEnabled = can
            inPlace.isChecked = can && replace
        }
        offerInPlace()
        changed = {
            offerInPlace()
            telling.cancel()
            forecast = jobs.forecast(plans, how, writeBack.writeBack())
            telling = TimeText.show(view.findViewById(R.id.convert_estimate), activity.lifecycleScope, forecast)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(
                when (how) {
                    FileJobs.Rebuild.COMPACT -> R.string.more_compact
                    FileJobs.Rebuild.COMPATIBLE -> R.string.more_make_compatible
                    FileJobs.Rebuild.REPACK, FileJobs.Rebuild.UPSCALE -> R.string.more_repack
                }
            ) { _, _ ->
                if (inPlace.isEnabled) prefs.compactInPlace = inPlace.isChecked
                val back = writeBack.confirm()
                val embedding = embed.confirmed()
                val skipHidden = how == FileJobs.Rebuild.COMPACT && skip.isChecked
                weighed(paths, back, canceled = { asked.set(false) }) { largeOk ->
                    if (asks) onConfirmed()
                    startRebuild(jobs, paths, how, inPlace.isChecked, skipHidden, forecast, embedding, back, largeOk)
                    // Asked once, as the first operation starts: operations show their progress there while the app is away.
                    notificationAsk.once()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> asked.set(false) }
            .setOnCancelListener { asked.set(false) }
            .show()
    }

    /**
     * Runs [go], which converts the books at [paths], those on the shares [back] names written
     * back, asking first when what that moves over a metered connection weighs more than
     * [NetRules.largeBytes] (Convert anyway / Cancel, which runs [canceled]): each book, or
     * folder to pack, there once, and one written back twice more, uploaded and read back;
     * with [filled] once more where the Embed dialog has to fetch it whole to fill itself in.
     * [go] hears whether the user was asked and agreed.
     */
    private fun weighed(paths: List<String>, back: Set<String>, canceled: () -> Unit, filled: Boolean = false, go: (largeOk: Boolean) -> Unit) {
        val rules = prefs.netRules
        if (paths.none(Remotes::overNetwork) || NetPolicy.startNow(Long.MAX_VALUE, rules) != NetPolicy.Start.ASK) return go(false)
        launchConfirmed {
            val bytes = withContext(AppDispatchers.io) { MeteredTurn.converting(paths, back) { filled && sentWhole(it) } }
            if (NetPolicy.startNow(bytes, rules) != NetPolicy.Start.ASK) return@launchConfirmed go(false)
            if (!asks) return@launchConfirmed canceled()
            AlertDialog.Builder(activity)
                .setTitle(R.string.convert_large_title)
                .setMessage(activity.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(activity, bytes)))
                .setPositiveButton(R.string.convert_large_go) { _, _ -> go(true) }
                .setNegativeButton(R.string.cancel) { _, _ -> canceled() }
                .setOnCancelListener { canceled() }
                .show()
        }
    }

    /** True when the server of the book at [path] sends files only whole; false when it does not answer. Blocking. */
    private fun sentWhole(path: String): Boolean = runCatching { !Remotes.seekable(path) }.getOrDefault(false)

    /** True when nothing converted from [paths] may be fetched on this connection; said then. */
    private fun blocked(paths: List<String>): Boolean {
        val blocked = paths.any(Remotes::overNetwork) && NetPolicy.startNow(0, prefs.netRules) == NetPolicy.Start.BLOCK
        if (blocked) toast(activity.getString(R.string.convert_blocked), long = true)
        return blocked
    }

    /** Hands books' data on its way to new files on share [id] over, now that it answers ([FileJobs.recoverOn]). Blocking. */
    fun recoverOn(id: String) = jobs.recoverOn(id)

    // ------------------------------------------------------------------ upscale

    /**
     * Upscales the books at [paths] and the folders of loose images [folders], all on the
     * device, as one queued operation once confirmed in the sheet ([UpscaleSheet]); in place,
     * asks about the unusual files of folders as Pack does, since they go with the folder.
     * [onConfirmed] runs as the sheet is confirmed.
     */
    fun upscale(paths: List<String>, folders: List<File>, onConfirmed: () -> Unit = {}) {
        if (paths.isEmpty() && folders.isEmpty() || looking?.isActive == true) return
        val dirs = folders.map { it.absolutePath }
        looking = launchPlan {
            val books = withContext(AppDispatchers.io) { jobs.upscales.look(paths, dirs) }
            UpscaleSheet(activity, prefs, jobs, sources, books) { choice ->
                onConfirmed()
                fun plan(dir: File, unusual: List<File>, too: Boolean) =
                    FileJobs.PackPlan(dir.absolutePath, packName(dir), unusual = unusual.map { it.name }, unusualToo = too, keepFolder = !choice.inPlace)
                fun go(plans: List<FileJobs.PackPlan>) {
                    startUpscale(jobs, paths, choice.with, choice.inPlace, choice.skipHidden, choice.embed, plans)
                    notificationAsk.once()
                }
                if (!choice.inPlace || folders.isEmpty()) go(folders.map { plan(it, emptyList(), false) })
                else launchConfirmed { askUnusual(folders) { unusual, too -> go(folders.map { plan(it, unusual[it].orEmpty(), too) }) } }
            }.show()
        }
    }

    // ------------------------------------------------------------------ embed

    /**
     * "Convert › Embed metadata" for the books at [paths]: the ZIP ones step through the Embed
     * dialog, and those confirmed are written in place ([FileJobs.embedInPlace]); the others
     * (CBR, CB7, CBT) are pointed to Repack as CBZ, whose sheet embeds. One on a share is fetched
     * and uploaded whole, over a metered connection as "Actions I start on metered connections"
     * says, asked before the dialog reads any ([weighed]). One where no book can be replaced
     * ([WriteBack.whyAt]) is neither read nor asked about: the job refuses it, naming why.
     * [onConfirmed] runs as anything is queued or offered. After a rotation it goes on with [resumeEmbed].
     */
    fun embed(paths: List<String>, onConfirmed: () -> Unit = {}) {
        val (zips, others) = paths.partition { Formats.ext(File(it).name) in Formats.ZIP }
        if (zips.isEmpty()) return pointToRepack(others, onConfirmed)
        val fixed = zips.filterTo(HashSet()) { WriteBack.whyAt(it) != null }
        val open = zips - fixed
        if (open.isEmpty()) {
            WriteBack.whyAt(zips.first())?.let { toast(activity.getString(WriteBackRow.textOf(it))) }
            return pointToRepack(others, onConfirmed)
        }
        if (blocked(open)) return
        weighed(open, open.mapNotNullTo(HashSet()) { Remotes.idOf(it) }, canceled = {}, filled = true) { largeOk ->
            // Its dialogs need the screen.
            if (!asks) return@weighed
            val embedding = Embedding(zips, others, fixed, largeOk, EmbedReview.Asked(open))
            reviews.embedding = embedding
            review(embedding, onConfirmed)
        }
    }

    /** What [embed] was asked for: the books [asked] about, among [zips] with the [fixed] ones, which can't be replaced; [others] to be repacked; [largeOk] when the user agreed to the size. */
    class Embedding(val zips: List<String>, val others: List<String>, val fixed: Set<String>, val largeOk: Boolean, val asked: EmbedReview.Asked)

    /** Goes on with the books [embed] was asking about as the screen was made anew, as by a rotation; [onConfirmed] as there. */
    fun resumeEmbed(onConfirmed: () -> Unit) {
        reviews.embedding?.let { review(it, onConfirmed) }
    }

    private fun review(embedding: Embedding, onConfirmed: () -> Unit) = EmbedReview(activity, sources, rewrites = true).show(embedding.asked) { confirmed ->
        reviews.embedding = null
        if (confirmed.isNotEmpty()) {
            onConfirmed()
            val jobs = this.jobs
            val fixed = embedding.fixed
            val largeOk = embedding.largeOk
            val queued = embedding.zips.filter { it in confirmed || it in fixed }
            val chosen = jobs.look(queued)
            start(FileWork.Kind.EMBED, File(queued.first()).name, queued) { p -> jobs.embedInPlace(queued, confirmed, chosen, p, fixed, largeOk) }
        }
        pointToRepack(embedding.others, onConfirmed)
    }

    /** Offers to repack [others], whose formats can't take metadata as they are; nothing without any. */
    private fun pointToRepack(others: List<String>, onConfirmed: () -> Unit) {
        if (others.isEmpty()) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.embed_repack_title)
            .setMessage(activity.getString(R.string.embed_repack_message, others.joinToString("\n") { File(it).name }))
            .setPositiveButton(R.string.more_repack) { _, _ -> rebuild(others, FileJobs.Rebuild.REPACK, onConfirmed) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ pack

    /**
     * Packs [folders], each holding images only, into a `.cbz` beside it once confirmed: its
     * images as they are, or with [compacted] made smaller losslessly (warned as Compact is),
     * saying how long it takes ([TimeText]), with Embed metadata and Review ([EmbedRow]). For
     * folders on shares it offers Write back to share ([WriteBackRow]): without it a folder there
     * stays, its `.cbz` going to the device; over a metered connection it asks as [rebuild] does.
     * Asks once for all holding unusual files ([PackFolders.isUnusual]) whether to pack them
     * too, and once for all whose `.cbz` name is taken: Replace, Keep both, or Skip them. One
     * queued operation, a folder at a time; [onConfirmed] runs as the dialog is confirmed.
     */
    fun pack(folders: List<File>, compacted: Boolean, onConfirmed: () -> Unit = {}) {
        val first = folders.firstOrNull() ?: return
        val paths = folders.map { it.absolutePath }
        if (blocked(paths)) return
        val title = if (folders.size == 1) activity.getString(R.string.pack_title_one, first.name)
        else activity.resources.getQuantityString(R.plurals.pack_title, folders.size, folders.size)
        val view = compactOptions(activity, prefs, skipHidden = false, inPlace = false)
        val embed = EmbedRow(activity, view, prefs, sources, paths, paths.toSet())
        // Folders are listed for it only while the dialog shows.
        val asked = AtomicBoolean(true)
        val plans = jobs.folderPlans(paths, compacted) { asked.get() }
        val savedIn = if (paths.any(Remotes::isRemote)) FolderPicker.describe(activity, OutputLocation.place(prefs).dir.path).toString() else ""
        var changed: () -> Unit = {}
        val writeBack = WriteBackRow(view, paths, ShareStore(activity), savedIn, R.string.convert_saved_in_packed) { changed() }
        fun message(): String {
            val away = paths.all { stays(it, writeBack.writeBack()) }
            val text = if (folders.size == 1) if (away) R.string.pack_message_away_one else R.string.pack_message_one
            else if (away) R.string.pack_message_away else R.string.pack_message
            if (!compacted) return activity.getString(text)
            return listOf(text, R.string.compact_warning).joinToString("\n\n") { activity.getString(it).asSentence(activity) }
        }
        val told = view.findViewById<TextView>(R.id.dialog_message).apply { text = message() }
        fun tellTime() = TimeText.show(view.findViewById(R.id.convert_estimate), activity.lifecycleScope, jobs.forecastPack(plans, compacted, writeBack.writeBack()))
        var telling = tellTime()
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(if (compacted) R.string.more_pack_compacted else R.string.more_pack) { _, _ ->
                asked.set(false)
                val back = writeBack.confirm()
                val embedding = embed.confirmed()
                weighed(paths, back, canceled = {}) { largeOk ->
                    if (asks) onConfirmed()
                    launchConfirmed {
                        planPack(folders, back) { plans ->
                            startPack(jobs, plans, compacted, embedding, back, largeOk)
                            if (plans.isNotEmpty()) notificationAsk.once()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> asked.set(false) }
            .setOnCancelListener { asked.set(false) }
            .show()
        changed = {
            telling.cancel()
            telling = tellTime()
            told.text = message()
        }
    }

    /** True when the folder at [path] is on a share not among [back], so packing it leaves it there and puts its `.cbz` on the device. */
    private fun stays(path: String, back: Set<String>): Boolean = Remotes.idOf(path)?.let { it !in back } == true

    /** Gives [pack] the plans for [folders], asking first about the unusual files of those that then go, then about the `.cbz` names taken where they are to be; those on the shares [back] names are written back. */
    private suspend fun planPack(folders: List<File>, back: Set<String>, pack: (List<FileJobs.PackPlan>) -> Unit) =
        askUnusual(folders.filterNot { stays(it.path, back) }) { unusual, too -> planPack(folders, back, unusual, too, pack) }

    /** Gives [then] the unusual files of [folders], which are to go, and whether they are packed too, asked once for all when there are any. */
    private suspend fun askUnusual(folders: List<File>, then: suspend (unusual: Map<File, List<File>>, too: Boolean) -> Unit) {
        val unusual = withContext(AppDispatchers.io) { folders.associateWith { PackFolders.of(it).unusual } }
        if (unusual.values.all { it.isEmpty() }) return then(unusual, false)
        val list = withContext(AppDispatchers.io) {
            unusual.filterValues { it.isNotEmpty() }.entries.joinToString("\n") { (dir, files) ->
                val names = files.listed(activity) { unusualLabel(it) }
                if (folders.size > 1) activity.getString(R.string.pack_why_named, dir.name, names) else names
            }
        }
        if (!asks) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.pack_unusual_title)
            .setMessage(activity.getString(R.string.pack_unusual_message, list))
            .setPositiveButton(R.string.pack_unusual_yes) { _, _ -> launchConfirmed { then(unusual, true) } }
            .setNegativeButton(R.string.pack_unusual_no) { _, _ -> launchConfirmed { then(unusual, false) } }
            .setNeutralButton(R.string.cancel, null)
            .show()
    }

    /** How the unusual [file] shows in the question: a dot-folder, an empty file, or a dot-file. */
    private fun unusualLabel(file: File): String = when {
        file.isDirectory -> activity.getString(R.string.pack_unusual_folder, file.name)
        file.length() == 0L -> activity.getString(R.string.pack_unusual_empty, file.name)
        else -> activity.getString(R.string.pack_unusual_hidden, file.name)
    }

    /** Gives [pack] the plans for [folders] with their [unusual] files when [unusualToo], asking first about the `.cbz` names taken where they are to be. */
    private suspend fun planPack(folders: List<File>, back: Set<String>, unusual: Map<File, List<File>>, unusualToo: Boolean, pack: (List<FileJobs.PackPlan>) -> Unit) {
        fun plan(dir: File, name: String, replace: Boolean = false, over: Node? = null) =
            FileJobs.PackPlan(dir.absolutePath, name, replace, over, unusual[dir].orEmpty().map { it.name }, unusualToo && unusual[dir].orEmpty().isNotEmpty())
        // What has [name] where the `.cbz` of [dir] is to be; nothing when a share does not tell, as the packing then does.
        fun at(dir: File, name: String): Node? {
            val into = if (stays(dir.path, back)) OutputLocation.place(prefs).dir.path else dir.parent ?: ""
            return runCatching { FileSpaces.of(into).stat(Transfer.child(into, name)) }.getOrNull()
        }
        val there = withContext(AppDispatchers.io) { folders.associateWith { at(it, packName(it)) } }
        val plans = folders.filter { there[it] == null }.map { plan(it, packName(it)) }
        val clashes = folders.filter { there[it] != null }
        if (clashes.isEmpty()) return pack(plans)
        if (!asks) return
        fun keepBoth(dir: File) = Transfer.keepBothName(packName(dir), false) { at(dir, it) != null }
        AlertDialog.Builder(activity).apply {
            setTitle(
                if (clashes.size == 1) activity.getString(R.string.clash_title, packName(clashes[0]))
                else activity.resources.getQuantityString(R.plurals.clash_many_title, clashes.size, clashes.size)
            )
            // A folder of that name is never replaced: it would go, with everything in it.
            if (clashes.none { there[it]?.isDirectory == true }) {
                setPositiveButton(R.string.clash_replace) { _, _ ->
                    pack(plans + clashes.map { plan(it, packName(it), replace = true, over = there[it]) })
                }
            }
            setNeutralButton(R.string.clash_keep_both) { _, _ ->
                launchConfirmed {
                    val kept = withContext(AppDispatchers.io) { clashes.map { plan(it, keepBoth(it)) } }
                    pack(plans + kept)
                }
            }
            setNegativeButton(R.string.clash_skip) { _, _ -> pack(plans) }
        }.show()
    }

    /** The name of the `.cbz` folder [dir] is packed into. */
    private fun packName(dir: File) = FlatNames.packed(dir.name)

    // ------------------------------------------------------------------ move / copy

    /** Picks [items] up together, for a Paste bubble to move or copy; a folder among them takes along what is in it. */
    fun pickUp(items: List<FileClipboard.Item>, move: Boolean): FileClipboard.Clip? {
        if (items.isEmpty()) return null
        val clip = FileClipboard.Clip(FileClipboard.outermost(items), move)
        FileClipboard.add(clip)
        onClipChanged()
        return clip
    }

    /** Lets go of the pick [id]. */
    fun drop(id: Long) {
        FileClipboard.remove(id)
        onClipChanged()
    }

    /**
     * Pastes the items of pick [id] (the latest when null) into [dir], one at a time as one
     * queued operation, asking once for all whose names are taken there: Replace, Keep both,
     * or Skip them (the others are pasted all the same). A copy beside itself, or an item whose
     * name an earlier one takes, keeps both; so does one whose name is taken by its turn, or
     * whose Replace finds another item there than the one chosen. A pick is pasted once: its
     * Paste turns into the operation, newest in the stack, and only what a move failed at or
     * never reached comes back, as a new Paste.
     */
    fun paste(dir: File, id: Long? = null) {
        val clip = (if (id == null) FileClipboard.clips.value.lastOrNull() else FileClipboard[id])
            ?: return toast(activity.getString(R.string.paste_dropped))
        if (clip.id in pasting) return
        val targetDir = dir.absolutePath
        if (clip.items.any { Transfer.isWithin(targetDir, it.path, ignoreCase = true) }) return toast(activity.getString(R.string.paste_into_itself))
        // Moving what is already here leaves it where it is.
        val items = if (clip.move) clip.items.filter { Transfer.parentOf(it.path) != targetDir } else clip.items
        if (items.isEmpty()) return toast(activity.getString(R.string.paste_already_here))
        // To or from a share on a metered connection, as "Actions I start on metered connections" says.
        val rules = prefs.netRules
        val shared = Remotes.overNetwork(targetDir) || items.any { Remotes.overNetwork(it.path) }
        if (shared && NetPolicy.startNow(0, rules) == NetPolicy.Start.BLOCK) return toast(activity.getString(R.string.paste_blocked), long = true)
        val weigh = shared && NetPolicy.startNow(Long.MAX_VALUE, rules) == NetPolicy.Start.ASK
        pasting += clip.id
        launchPlan {
            try {
                plan(clip, targetDir, items, if (weigh) rules else null)
            } finally {
                pasting -= clip.id
            }
        }
    }

    /**
     * Pastes [items] of [clip] into [targetDir], asking first about the names taken there; with
     * [weigh], first whether to paste what moves between a share and elsewhere when it weighs
     * more than [NetRules.largeBytes] (Paste anyway / Cancel).
     */
    private suspend fun plan(clip: FileClipboard.Clip, targetDir: String, items: List<FileClipboard.Item>, weigh: NetRules?) {
        // Names are taken as the folder's storage tells: most storage ignores case.
        val found = withContext(AppDispatchers.io) {
            runCatching {
                val space = FileSpaces.of(targetDir)
                val sources = items.mapNotNull { item -> FileSpaces.of(item.path).let { from -> from.stat(item.path)?.let { Triple(item, from, it) } } }
                val there = sources.associate { (item) -> item to space.stat(Transfer.child(targetDir, item.name)) }
                val twins = there.keys.map { it.name.lowercase(Locale.ROOT) }.distinct().size < there.size
                val names = if (there.values.all { it == null } && !twins) emptySet() else space.list(targetDir).map { it.name.lowercase(Locale.ROOT) }.toSet()
                // Within one space a move renames and a copy is the server's own: nothing crosses the connection.
                val bytes = if (weigh == null) 0L else sources.filter { (_, from) -> !from.sameAs(space) }.sumOf { (item, from, node) -> Transfer.bytesOf(from, item.path, node, MeteredTurn::weightOf) }
                Triple(there, names, bytes)
            }
        }
        val (there, names, bytes) = found.getOrElse {
            tellWhole(activity.getString(R.string.file_failed, FileProblemText.of(activity, it)))
            return
        }
        if (there.isEmpty()) {
            toast(activity.getString(R.string.paste_gone, items.first().name))
            drop(clip.id)
            return
        }
        if (weigh != null && NetPolicy.start(metered = true, bytes = bytes, rules = weigh) == NetPolicy.Start.ASK) {
            val size = Formatter.formatShortFileSize(activity, bytes)
            AlertDialog.Builder(activity)
                .setTitle(R.string.paste_large_title)
                .setMessage(
                    if (there.size == 1) activity.getString(R.string.paste_large_msg, there.keys.first().name, size)
                    else activity.resources.getQuantityString(R.plurals.paste_large_many_msg, there.size, there.size, size)
                )
                .setPositiveButton(R.string.paste_large_go) { _, _ -> settle(clip, targetDir, there, items - there.keys, names, largeOk = true) }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        settle(clip, targetDir, there, items - there.keys, names, largeOk = false)
    }

    /** Pastes the items of [clip] found ([there], with what bears each name in [targetDir]) into it, and those [gone], which then fail and are told, asking first about the [names] taken there; [largeOk] when the user agreed to their size. */
    private fun settle(clip: FileClipboard.Clip, targetDir: String, there: Map<FileClipboard.Item, Node?>, gone: List<FileClipboard.Item>, names: Set<String>, largeOk: Boolean) {
        fun paste(plans: List<FileJobs.Plan>) = transfer(clip, targetDir, plans + gone.map { FileJobs.Plan(it, it.name) }, largeOk)
        // Canceled while asked about.
        if (FileClipboard[clip.id] == null) return
        val plans = ArrayList<FileJobs.Plan>()
        val clashes = ArrayList<FileClipboard.Item>()
        val claimed = HashSet<String>()
        for ((item, node) in there) {
            val first = claimed.add(item.name.lowercase(Locale.ROOT))
            when {
                // A copy beside itself is a second copy, as is an item whose name an earlier one takes.
                !first || (node != null && Transfer.parentOf(item.path) == targetDir) -> plans += FileJobs.Plan(item, "")
                node == null -> plans += FileJobs.Plan(item, item.name)
                else -> clashes += item
            }
        }
        val taken = (names + claimed).toHashSet()
        fun keepBoth(item: FileClipboard.Item) =
            Transfer.keepBothName(item.name, item.isDir) { it.lowercase(Locale.ROOT) in taken }.also { taken += it.lowercase(Locale.ROOT) }
        for (i in plans.indices) if (plans[i].name.isEmpty()) plans[i] = plans[i].copy(name = keepBoth(plans[i].item))
        if (clashes.isEmpty()) return paste(plans)
        AlertDialog.Builder(activity).apply {
            setTitle(
                if (clashes.size == 1) activity.getString(R.string.clash_title, clashes[0].name)
                else activity.resources.getQuantityString(R.plurals.clash_many_title, clashes.size, clashes.size)
            )
            // Folders are replaced whole, never merged.
            if (clashes.any { there[it]?.isDirectory == true }) setMessage(R.string.clash_folder)
            // Never replacing what holds an item: it would go with it. Only a folder there, holding an item from below this one, can.
            val inside = clashes.filter { Transfer.isWithin(it.path, targetDir, ignoreCase = true) }
            val over = if (inside.isEmpty()) emptyList() else clashes.filter { there[it]?.isDirectory == true }.map { Transfer.child(targetDir, it.name) }
            if (inside.none { item -> over.any { Transfer.isWithin(item.path, it, ignoreCase = true) } }) {
                setPositiveButton(R.string.clash_replace) { _, _ -> paste(plans + clashes.map { FileJobs.Plan(it, it.name, replace = true, over = there[it]) }) }
            }
            setNeutralButton(R.string.clash_keep_both) { _, _ -> paste(plans + clashes.map { FileJobs.Plan(it, keepBoth(it)) }) }
            // Skipping every one is the pick done with too.
            setNegativeButton(R.string.clash_skip) { _, _ -> if (plans.isNotEmpty()) paste(plans) else drop(clip.id) }
        }.show()
    }

    /**
     * Queues pasting [plans] of [clip] into [targetDir] in place of its Paste; what a move
     * failed at or never reached, canceled before it began too, is picked up again ([paste]).
     */
    private fun transfer(clip: FileClipboard.Clip, targetDir: String, plans: List<FileJobs.Plan>, largeOk: Boolean) {
        // Canceled while asked about.
        if (FileClipboard[clip.id] == null) return
        FileClipboard.remove(clip.id)
        onClipChanged()
        val move = clip.move
        val kind = if (move) FileWork.Kind.MOVE else FileWork.Kind.COPY
        val jobs = this.jobs
        val asked = FileWork.nextOrder()
        start(kind, plans.first().item.name, plans.map { it.item.path }, targetDir, { jobs.giveBack(clip, plans.map { it.item }, asked) }) { p ->
            jobs.transfer(clip, targetDir, plans, p, largeOk)
        }
    }

    // ------------------------------------------------------------------ download

    /**
     * Downloads the book of an online catalog at [path], as its server has it, into the folder
     * of the device [into] gives (asked off the main thread) as [name], queued like a copy: asks first on a metered connection, as
     * "Actions I start on metered connections" says, and about a file of that name there
     * (Replace, Keep both or Skip). One being downloaded already is left to it.
     */
    fun download(path: String, name: String, into: () -> File) {
        val rules = prefs.netRules
        if (NetPolicy.startNow(0, rules) == NetPolicy.Start.BLOCK) return toast(activity.getString(R.string.download_blocked), long = true)
        val weigh = NetPolicy.startNow(Long.MAX_VALUE, rules) == NetPolicy.Start.ASK
        launchConfirmed {
            val dir = withContext(AppDispatchers.io) { into() }
            val target = Transfer.child(dir.absolutePath, name)
            val (bytes, there) = withContext(AppDispatchers.io) {
                (if (weigh) runCatching { (Remotes.file(path) as RemoteFile).bytesToFetch() }.getOrDefault(0) else 0L) to runCatching { FileSpaces.of(target).stat(target) }.getOrNull()
            }
            if (!weigh || NetPolicy.start(metered = true, bytes = bytes, rules = rules) != NetPolicy.Start.ASK) return@launchConfirmed askClash(path, dir, name, there, largeOk = false)
            if (!asks) return@launchConfirmed
            AlertDialog.Builder(activity)
                .setTitle(R.string.download_large_title)
                .setMessage(activity.getString(R.string.download_large_msg, name, Formatter.formatShortFileSize(activity, bytes)))
                .setPositiveButton(R.string.download_large_go) { _, _ -> askClash(path, dir, name, there, largeOk = true) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** Queues the download, first asking what to do about [there], the file bearing its name; [largeOk] when the user agreed to its size. */
    private fun askClash(path: String, dir: File, name: String, there: Node?, largeOk: Boolean) {
        val item = FileClipboard.Item(path, false)
        if (there == null) return queueDownload(FileJobs.Plan(item, name), dir, largeOk)
        if (!asks) return
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.clash_title, name))
            .setPositiveButton(R.string.clash_replace) { _, _ -> queueDownload(FileJobs.Plan(item, name, replace = true, over = there), dir, largeOk) }
            // Its turn come, it finds the name taken, and a free one beside it.
            .setNeutralButton(R.string.clash_keep_both) { _, _ -> queueDownload(FileJobs.Plan(item, name), dir, largeOk) }
            .setNegativeButton(R.string.clash_skip, null)
            .show()
    }

    private fun queueDownload(plan: FileJobs.Plan, dir: File, largeOk: Boolean) {
        val path = plan.item.path
        if (!CatalogDownloads.begin(path)) return toast(activity.getString(R.string.download_twice, plan.name))
        val jobs = this.jobs
        val unrun = {
            CatalogDownloads.end(path)
            0
        }
        start(FileWork.Kind.COPY, plan.name, listOf(path), dir.absolutePath, unrun) { p ->
            try {
                jobs.download(plan, dir.absolutePath, p, largeOk)
            } finally {
                CatalogDownloads.end(path)
            }
        }
    }

    // ------------------------------------------------------------------ queue

    /** Queues [work] on the items at [paths], putting them into folder [into] if anywhere; see [FileWork.start]. */
    private fun start(
        kind: FileWork.Kind,
        name: String,
        paths: List<String>,
        into: String? = null,
        unrun: () -> Int = { 0 },
        work: (FileWork.Progress) -> FileWork.Outcome
    ) {
        FileWork.start(kind, name, paths.size, into?.let(folderNameOf), unrun, paths = paths + listOfNotNull(into), work = work)
        // Asked once, as the first operation starts: operations show their progress there while the app is away.
        notificationAsk.once()
    }

    // ------------------------------------------------------------------ outcomes

    /** Tells each operation's outcome once, then lets it go; lists again for one another screen told. */
    private fun follow(operations: List<FileWork.Status>) {
        val done = ArrayList<FileWork.Outcome>()
        val away = ArrayList<Pair<FileWork.Status, FileWork.Outcome>>()
        for (status in operations) {
            val outcome = status.outcome
            if (outcome == null) {
                // Also for operations started elsewhere (the reader's Repack), which leaves for this screen.
                if (watching.add(status.id)) notificationAsk.once()
                continue
            }
            watching -= status.id
            FileWork.acknowledge(status.id)
            if (OutcomeNotices.told(activity, status.id)) away += status to outcome else tell(status, outcome)
            done += outcome
        }
        if (away.size > 1) tellTogether(away.map { (status, outcome) -> texts.ended(status, outcome) })
        else for ((status, outcome) in away) tell(status, outcome, texts.about(status))
        for (outcome in done) {
            onClipChanged()
            onFinished(outcome)
        }
        val ids = operations.map { it.id }.toSet()
        val told = watching.filter { it !in ids }
        if (told.isNotEmpty()) {
            watching -= told.toSet()
            onClipChanged()
            onFinished(FileWork.Outcome.Done(null))
        }
    }

    /** Tells what [status] ended as, [outcome]; which operation it was, [about], when that was a while ago. */
    private fun tell(status: FileWork.Status, outcome: FileWork.Outcome, about: String? = null) {
        val text = texts.short(status.kind, outcome)
        val notes = texts.notes(status.kind, outcome, text)
        val main = notes.first()
        val saved = outcome.rebuilt?.onDevice?.files?.lastOrNull()
        if (main.title != null) tellIn(main)
        else if (saved != null && onSaved != null) onSaved(named(main.text, about), saved)
        else if (about != null || outcome is FileWork.Outcome.Failed || outcome.changed.isNotEmpty() || outcome.missing.isNotEmpty() || outcome.sourceLeft) tellWhole(main.text, about)
        else toast(main.text, long = main.text != text || outcome is FileWork.Outcome.Canceled && outcome.givenBack > 0)
        notes.drop(1).forEach(::tellIn)
    }

    /** Tells what operations came to that ended with no screen there, and the app after them ([OutcomeNotices.left]). */
    private suspend fun tellLeft() {
        val left = withContext(AppDispatchers.io) { OutcomeNotices.left(activity) }.filter { OutcomeNotices.take(activity, it) }.map { it.ended }
        if (left.size > 1) tellTogether(left)
        else for (ended in left) ended.notes.forEach { if (it.title == null) tellWhole(it.text, ended.about) else tellIn(it) }
    }

    /** Tells several operations that ended while away in one dialog: Android drops toasts past the first few. */
    private fun tellTogether(ended: List<OutcomeText.Ended>) =
        tellIn(OutcomeText.Note(activity.getString(R.string.file_work_channel), ended.joinToString("\n\n") { it.whole }))

    /** [text] under which operation it is [about], if told. */
    private fun named(text: String, about: String?) = if (about == null) text else "$about\n$text"

    /** Tells [text], and which operation it is [about], if told, in a toast, or in a dialog where a toast would cut it: from Android 12 on one shows [TOAST_LINES] lines. */
    private fun tellWhole(text: String, about: String? = null) {
        val line = named(text, about)
        if (fitsToast(activity, line)) toast(line, long = true) else tellIn(OutcomeText.Note(about, text))
    }

    private fun tellIn(note: OutcomeText.Note) = OutcomeDialog.show(activity, note.title, note.text)

    private fun toast(text: String, long: Boolean = false) = Toast.makeText(activity, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    companion object {
        /** The room a toast has for its text, the system's own icon and margins taken off. */
        private const val TOAST_LINES = 2
        private const val TOAST_WIDTH_DP = 240
        private const val TOAST_TEXT_SP = 14f

        /** True when a toast shows all of [text]. */
        internal fun fitsToast(context: Context, text: String): Boolean {
            val metrics = context.resources.displayMetrics
            val paint = TextPaint().apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TOAST_TEXT_SP, metrics) }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, (TOAST_WIDTH_DP * metrics.density).toInt()).build().lineCount <= TOAST_LINES
        }

        /**
         * The options of a Convert sheet under its [message]: when [inPlace] In place, as last chosen; when
         * [skipHidden] Skip hidden pages (off each time); each with its note; and the Embed
         * metadata row, for [EmbedRow] to wire.
         */
        @SuppressLint("InflateParams") // A dialog's content has no parent yet.
        fun compactOptions(activity: AppCompatActivity, prefs: Prefs, skipHidden: Boolean, inPlace: Boolean = true, message: CharSequence = ""): View {
            val view = activity.layoutInflater.inflate(R.layout.dialog_compact, null)
            view.findViewById<TextView>(R.id.dialog_message).text = message
            view.findViewById<MaterialSwitch>(R.id.compact_in_place).isChecked = prefs.compactInPlace
            if (!inPlace) {
                view.findViewById<View>(R.id.compact_in_place).visibility = View.GONE
                view.findViewById<View>(R.id.compact_in_place_hint).visibility = View.GONE
            }
            if (!skipHidden) {
                view.findViewById<View>(R.id.compact_skip_hidden).visibility = View.GONE
                view.findViewById<View>(R.id.compact_skip_hidden_hint).visibility = View.GONE
            }
            return view
        }

        /**
         * Queues rebuilding the books at [paths] as [how] says through [jobs], in place when
         * [inPlace], each book expected to take what [forecast] says (worked out as it starts without one),
         * embedding metadata as [embed] says, new files of books on the shares [writeBack] names written back;
         * [largeOk] when the user agreed to what that moves over a metered connection.
         */
        fun startRebuild(
            jobs: FileJobs,
            paths: List<String>,
            how: FileJobs.Rebuild,
            inPlace: Boolean,
            skipHidden: Boolean = false,
            forecast: Future<List<Double>>? = null,
            embed: FileJobs.Embed? = null,
            writeBack: Set<String> = emptySet(),
            largeOk: Boolean = false
        ) {
            val first = paths.firstOrNull() ?: return
            val chosen = jobs.look(paths)
            val asked = FileWork.nextOrder()
            val unrun = {
                FileJobs.WaitingDeletes.left(jobs.staying(paths, inPlace, writeBack), asked)
                0
            }
            FileWork.start(how.kind, File(first).name, paths.size, unrun = unrun, paths = paths) { p -> jobs.rebuild(paths, how, inPlace, skipHidden, chosen, p, forecast, embed, writeBack, largeOk) }
        }

        /** Queues packing as [plans] say through [jobs], in the order the folders were selected, those on the shares [writeBack] names written back; the rest as [startRebuild]. */
        fun startPack(
            jobs: FileJobs, plans: List<FileJobs.PackPlan>, compacted: Boolean, embed: FileJobs.Embed? = null, writeBack: Set<String> = emptySet(), largeOk: Boolean = false
        ) {
            val folders = plans.map { it.folder }
            val first = folders.firstOrNull() ?: return
            val chosen = jobs.look(folders)
            val asked = FileWork.nextOrder()
            val unrun = {
                FileJobs.WaitingDeletes.left(folders, asked)
                0
            }
            FileWork.start(FileWork.Kind.PACK, File(first).name, folders.size, unrun = unrun, paths = folders) { p -> jobs.pack(plans, compacted, chosen, p, embed, writeBack, largeOk) }
        }

        /** Queues upscaling the books at [paths] and the folders of loose images [folders] names through [jobs] as [upscale] says ([FileJobs.upscale]), to go on should the app stop ([UpscaleRuns]). */
        fun startUpscale(
            jobs: FileJobs, paths: List<String>, upscale: FileJobs.Upscale, inPlace: Boolean, skipHidden: Boolean = false, embed: FileJobs.Embed? = null,
            folders: List<FileJobs.PackPlan> = emptyList()
) = UpscaleRuns.start(jobs, paths, upscale, inPlace, skipHidden, embed, folders)
    }
}
