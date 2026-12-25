package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.data.BookEntry
import minty.emanata.data.Prefs
import minty.emanata.data.ShareChoice
import minty.emanata.data.Thumbs
import minty.emanata.files.BookUris
import minty.emanata.files.SharingService
import minty.emanata.net.Remotes
import minty.emanata.reader.Fit
import minty.emanata.reader.Target
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import java.io.File
import java.io.IOException

/**
 * Shares a book or folder, or several in one action: a dialog of check boxes, each followed by what it sends (the
 * title, the cover, and for a book the file), starting from the last choice
 * ([Prefs.shareChoice]), then the system's share sheet. The cover shows as its row in the
 * list has it ([shownCover]); the whole cover sent is made only once its box is ticked, then
 * goes as a PNG through the app's FileProvider; the file goes in place, through
 * [minty.emanata.files.BookProvider], never copied first, and [SharingService]
 * keeps the app running while the app it went to may read it. Titles sent along with
 * covers or files are also copied to the clipboard ([copyTitles]): many apps drop the text
 * when an image comes with it. The first time the dialog opens, it asks to show
 * notifications ([NotificationAsk]).
 */
internal class BookShare(
    private val activity: AppCompatActivity,
    private val prefs: Prefs,
    private val shownCover: (BookEntry) -> Bitmap? = { null }
) {
    private val notifications = NotificationAsk(activity, prefs)

    /** Shares [entries] in one action ([showMany] for several); [onSent] runs once Share is tapped. */
    fun show(entries: List<BookEntry>, onSent: () -> Unit = {}) {
        if (entries.size == 1) show(entries[0], onSent) else if (entries.isNotEmpty()) showMany(entries, onSent)
    }

    fun show(entry: BookEntry, onSent: () -> Unit = {}) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_share_book, null)
        val title = titleOf(entry)
        val last = prefs.shareChoice
        val titleCheck = view.findViewById<CompoundButton>(R.id.share_title_check)
        val coverCheck = view.findViewById<CompoundButton>(R.id.share_cover_check)
        val fileCheck = view.findViewById<CompoundButton>(R.id.share_file_check)
        val coverImage = view.findViewById<ImageView>(R.id.share_cover_image)
        val coverProgress = view.findViewById<View>(R.id.share_cover_progress)
        val coverNote = view.findViewById<TextView>(R.id.share_cover_none)
        // A folder, or an online book of pages only, has no file to send: its title and cover only.
        val noFile = !hasFile(entry)
        if (noFile) view.findViewById<View>(R.id.share_file_row).visibility = View.GONE
        view.findViewById<TextView>(R.id.share_title_text).text = title
        view.findViewById<ImageView>(R.id.share_file_icon).apply {
            setImageResource(EntryIcons.iconFor(entry))
            imageTintList = ColorStateList.valueOf(EntryIcons.tintFor(activity, entry))
        }
        view.findViewById<TextView>(R.id.share_file_text).text =
            if (entry.size > 0) "${entry.name}\n${FileUtils.formatSize(activity, entry.size)}" else entry.name
        titleCheck.isChecked = last.title
        coverCheck.isChecked = last.cover
        fileCheck.isChecked = last.file && !noFile
        val rows = Rows(view)

        // The row's cover stands in until the one sent is made; without one, a note says what the box sends.
        val preview = runCatching { shownCover(entry) }.getOrNull()
        coverProgress.visibility = View.GONE
        if (preview != null) {
            coverImage.setImageBitmap(preview)
        } else {
            coverNote.setText(R.string.share_cover)
            coverNote.visibility = View.VISIBLE
        }

        val app = activity.applicationContext
        val charset = prefs.charset
        val style = prefs.coverStyle
        val target = Target(COVER_WIDTH, COVER_HEIGHT, Fit.SHRINK, linear = style.linear, scaling = style.scaling)
        var making: Deferred<Bitmap?>? = null
        var sending: Job? = null
        var coverFound = true
        // True once Share is tapped: what it sends is settled.
        var asked = false
        // True once the share goes ahead: the dialog closes for it, not to cancel.
        var sent = false

        notifications.once()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.file_op_share)
            .setView(view)
            .setPositiveButton(R.string.file_op_share, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        val send = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        fun picked() = ShareChoice(titleCheck.isChecked, coverCheck.isChecked && coverFound, fileCheck.isChecked)
        fun update() {
            send.isEnabled = !asked && picked().any
        }

        // The cover sent: made once, from the first time it is wanted, and shown when made.
        fun cover(): Deferred<Bitmap?> = making ?: activity.lifecycleScope.async(AppDispatchers.io) {
            runCatching { coverHold(); Thumbs.shareCover(app, entry, charset, target) }.getOrNull()
        }.also { made ->
            making = made
            coversMade++
            if (preview == null) {
                coverNote.visibility = View.GONE
                coverProgress.visibility = View.VISIBLE
            }
            activity.lifecycleScope.launch {
                val bitmap = runCatching { made.await() }.getOrNull()
                if (made.isCancelled) return@launch
                coverProgress.visibility = View.GONE
                if (bitmap != null) {
                    coverImage.setImageBitmap(bitmap)
                    coverNote.visibility = View.GONE
                } else {
                    coverFound = false
                    coverImage.setImageDrawable(null)
                    coverNote.setText(R.string.share_no_cover)
                    coverNote.visibility = View.VISIBLE
                    rows.lock(coverCheck)
                    coverCheck.isChecked = false
                }
                update()
            }
        }

        for (check in listOf(titleCheck, coverCheck, fileCheck)) {
            check.setOnCheckedChangeListener { _, checked ->
                if (check === coverCheck && checked) cover()
                update()
            }
        }
        if (coverCheck.isChecked) cover()
        update()
        // Cancel, even once Share was tapped, stops what is still being made and sends nothing.
        dialog.setOnDismissListener {
            if (sent) return@setOnDismissListener
            making?.cancel()
            sending?.cancel()
        }

        send.setOnClickListener {
            val choice = picked()
            if (!choice.any) return@setOnClickListener
            // A missing cover leaves the choice as it was for books that have one; a folder, the file's.
            prefs.shareChoice = choice.copy(cover = if (coverFound) choice.cover else last.cover, file = if (noFile) last.file else choice.file)
            asked = true
            send.isEnabled = false
            rows.lock()
            val coverMade = if (choice.cover) cover() else null
            sending = activity.lifecycleScope.launch {
                val coverUri = coverMade?.let { made ->
                    val bitmap = runCatching { made.await() }.getOrNull()
                    withContext(AppDispatchers.io) { runCatching { bitmap?.let { CoverFiles(dir()).write(it, title) } }.getOrNull() }
                }
                sent = true
                onSent()
                dialog.dismiss()
                val fileUri = if (!choice.file) null else withContext(AppDispatchers.io) { runCatching { BookUris.of(app, entry.path) } }.getOrElse { error ->
                    notSent(1, error)
                    return@launch
                }
                if (choice.cover && coverUri == null) {
                    val alone = !choice.title && !choice.file
                    Toast.makeText(activity, if (alone) R.string.share_cover_failed else R.string.share_cover_left_out, Toast.LENGTH_SHORT).show()
                    if (alone) return@launch
                }
                val intent = ShareIntents.of(title.takeIf { choice.title }, coverUri, fileUri, BookUris.mimeOf(entry.name)) ?: return@launch
                if (choice.title && (coverUri != null || fileUri != null)) copyTitles(listOf(title))
                // Started now, while the app is on screen: Android lets a foreground service start only then.
                if (fileUri != null) SharingService.start(activity)
                runCatching { activity.startActivity(Intent.createChooser(intent, null)) }
            }
        }
    }

    /**
     * Shares several items in one action: the same check boxes, the titles listed, the covers
     * counted and the books' files counted with their total size (folders send no file). Covers
     * are made only once Share is tapped, one at a time, each written and let go before the
     * next, counted as they are made; one that cannot be made is left out. Cancel stops them.
     */
    @SuppressLint("SetTextI18n") // Joins two translated lines.
    private fun showMany(entries: List<BookEntry>, onSent: () -> Unit) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_share_book, null)
        val res = activity.resources
        val titles = entries.map { titleOf(it) }
        val books = entries.filter(::hasFile)
        val last = prefs.shareChoice
        val titleCheck = view.findViewById<CompoundButton>(R.id.share_title_check)
        val coverCheck = view.findViewById<CompoundButton>(R.id.share_cover_check)
        val fileCheck = view.findViewById<CompoundButton>(R.id.share_file_check)
        val listed = titles.take(SHOWN_TITLES).joinToString("\n")
        val more = titles.size - SHOWN_TITLES
        view.findViewById<TextView>(R.id.share_title_text).apply {
            maxLines = SHOWN_TITLES + 1
            text = if (more > 0) listed + "\n" + res.getQuantityString(R.plurals.share_more_titles, more, more) else listed
        }
        view.findViewById<View>(R.id.share_cover_progress).visibility = View.GONE
        val coverNote = view.findViewById<TextView>(R.id.share_cover_none).apply {
            text = res.getQuantityString(R.plurals.share_covers, entries.size, entries.size)
            visibility = View.VISIBLE
        }
        if (books.isEmpty()) view.findViewById<View>(R.id.share_file_row).visibility = View.GONE
        view.findViewById<ImageView>(R.id.share_file_icon).setImageResource(R.drawable.ic_file)
        view.findViewById<TextView>(R.id.share_file_text).text =
            res.getQuantityString(R.plurals.share_files, books.size, books.size) + "\n" +
            FileUtils.formatSize(activity, books.sumOf { it.size.coerceAtLeast(0) })
        titleCheck.isChecked = last.title
        coverCheck.isChecked = last.cover
        fileCheck.isChecked = last.file && books.isNotEmpty()
        val rows = Rows(view)
        notifications.once()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.file_op_share)
            .setView(view)
            .setPositiveButton(R.string.file_op_share, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        val send = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        fun picked() = ShareChoice(titleCheck.isChecked, coverCheck.isChecked, fileCheck.isChecked && books.isNotEmpty())
        for (check in listOf(titleCheck, coverCheck, fileCheck)) check.setOnCheckedChangeListener { _, _ -> send.isEnabled = picked().any }
        send.isEnabled = picked().any
        val app = activity.applicationContext
        val charset = prefs.charset
        val style = prefs.coverStyle
        val target = Target(COVER_WIDTH, COVER_HEIGHT, Fit.SHRINK, linear = style.linear, scaling = style.scaling)
        var sending: Job? = null
        // True once the share goes ahead: the dialog closes for it, not to cancel.
        var sent = false
        dialog.setOnDismissListener { if (!sent) sending?.cancel() }
        // Stopped at the tap: the dialog closes later, and a cover done meanwhile must not begin the next.
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
            sending?.cancel()
            dialog.dismiss()
        }
        send.setOnClickListener {
            val choice = picked()
            if (!choice.any) return@setOnClickListener
            // Without books, the file choice stays as it was.
            prefs.shareChoice = choice.copy(file = if (books.isEmpty()) last.file else choice.file)
            send.isEnabled = false
            rows.lock()
            sending = activity.lifecycleScope.launch {
                val covers = ArrayList<Uri>()
                if (choice.cover) {
                    val files = withContext(AppDispatchers.io) { CoverFiles(dir()) }
                    for ((i, e) in entries.withIndex()) {
                        coverNote.text = res.getString(R.string.share_making_covers, i + 1, entries.size)
                        val uri = withContext(AppDispatchers.io) {
                            coversMade++
                            runCatching {
                                coverHold()
                                Thumbs.shareCover(app, e, charset, target)?.let { bitmap ->
                                    try {
                                        files.write(bitmap, titleOf(e))
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }
                            }.getOrNull()
                        }
                        uri?.let { covers += it }
                    }
                }
                sent = true
                onSent()
                dialog.dismiss()
                val files = if (!choice.file) emptyList() else withContext(AppDispatchers.io) {
                    runCatching { BookUris.all(app, books.map { it.path }) }
                }.getOrElse { error ->
                    notSent(books.size, error)
                    return@launch
                }
                if (choice.cover && covers.size < entries.size) {
                    val alone = !choice.title && !choice.file && covers.isEmpty()
                    Toast.makeText(activity, if (alone) R.string.share_cover_failed else R.string.share_cover_left_out, Toast.LENGTH_SHORT).show()
                    if (alone) return@launch
                }
                val streams = covers.map { it to ShareIntents.COVER_TYPE } + files.zip(books) { uri, e -> uri to BookUris.mimeOf(e.name) }
                val intent = ShareIntents.of(titles.joinToString("\n").takeIf { choice.title }, streams) ?: return@launch
                if (choice.title && streams.isNotEmpty()) copyTitles(titles)
                // Started now, while the app is on screen: Android lets a foreground service start only then.
                if (files.isNotEmpty()) SharingService.start(activity)
                runCatching { activity.startActivity(Intent.createChooser(intent, null)) }
            }
        }
    }

    /** The dialog's rows in [view], each a check box and what it sends: a tap anywhere on one turns its box. */
    private class Rows(view: View) {
        private val all = listOf(R.id.share_title_row to R.id.share_title_check, R.id.share_cover_row to R.id.share_cover_check, R.id.share_file_row to R.id.share_file_check)
            .map { (row, check) -> view.findViewById<View>(row) to view.findViewById<CompoundButton>(check) }

        init {
            for ((row, check) in all) row.setOnClickListener { if (check.isEnabled) check.toggle() }
        }

        /** Leaves the row of [box] as it is, or with none all of them. */
        fun lock(box: CompoundButton? = null) {
            for ((row, check) in all) if (box == null || check === box) {
                row.isEnabled = false
                check.isEnabled = false
            }
        }
    }

    /** True when [entry] is a book with a file: no folder, nor an online book of pages only. */
    private fun hasFile(entry: BookEntry): Boolean = !entry.isDir && Remotes.hasFile(entry.path)

    /** Says that the files of [count] books could not be shared, and why where [error] tells. */
    private fun notSent(count: Int, error: Throwable) {
        val what = activity.resources.getQuantityString(R.plurals.share_files_failed, count, count)
        Toast.makeText(activity, FileProblemText.failed(activity, what, error), Toast.LENGTH_LONG).show()
    }

    /**
     * Copies [titles] to the clipboard, one per line, and says to paste them: still sent as
     * text too, for the apps that keep it beside an image or file.
     */
    private fun copyTitles(titles: List<String>) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val copied = runCatching { clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.share_titles_label), titles.joinToString("\n"))) }
        if (copied.isSuccess) Toast.makeText(activity, R.string.share_titles_copied, Toast.LENGTH_LONG).show()
    }

    /** Where shared covers go: cache/shared, which the FileProvider serves. */
    private fun dir(): File = File(activity.cacheDir, COVER_DIR)

    /**
     * The covers of one share, written as PNGs into [dir] in place of those shared before
     * (cleared as it is made): each named after its title ([coverName]), with ` (2)` and on
     * after a name another took, else `cover.png` where that name cannot be written.
     */
    private inner class CoverFiles(private val dir: File) {
        private val taken = HashSet<String>()

        init {
            dir.mkdirs()
            dir.listFiles()?.forEach { runCatching { it.delete() } }
        }

        private fun free(base: String): String = generateSequence(1) { it + 1 }
            .map { if (it == 1) base else "$base ($it)" }
            .first { taken.add(it.lowercase()) }

        /** Writes [bitmap], the cover of [title]; its content URI. */
        fun write(bitmap: Bitmap, title: String): Uri {
            val out = runCatching { File(dir, "${free(coverName(title))}.png").also { write(bitmap, it) } }.getOrNull()
                ?: File(dir, "${free(FALLBACK_NAME)}.png").also { write(bitmap, it) }
            return FileProvider.getUriForFile(activity, "${activity.packageName}.files", out)
        }

        private fun write(bitmap: Bitmap, file: File) {
            try {
                file.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Not compressed") }
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        }
    }

    companion object {
        /** The box the shared cover is shrunk into, never enlarged. */
        const val COVER_WIDTH = 1200
        const val COVER_HEIGHT = 1800

        private const val COVER_DIR = "shared/cover"
        private const val FALLBACK_NAME = "cover"

        /** Titles listed when sharing several; the rest are counted. */
        private const val SHOWN_TITLES = 5

        /** The most a shared cover's name takes before `.png`, in UTF-8 bytes: file systems allow 255 with it. */
        const val MAX_NAME_BYTES = 246

        /** Covers begun for sending, ever; for tests. */
        @Volatile
        internal var coversMade = 0

        /** Runs off the main thread before each cover is made; tests hold covers back with it. */
        @Volatile
        internal var coverHold: () -> Unit = {}

        /**
         * The name a cover of a book titled [title] is sent under, without `.png`: the title cut to
         * [MAX_NAME_BYTES] UTF-8 bytes, between characters; `cover` when it cannot name a file.
         */
        fun coverName(title: String): String {
            var bytes = 0
            var end = 0
            while (end < title.length) {
                val cp = title.codePointAt(end)
                val n = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + n > MAX_NAME_BYTES) break
                bytes += n
                end += Character.charCount(cp)
            }
            return title.substring(0, end).trimEnd().takeIf { FileUtils.isSafeName(it) } ?: FALLBACK_NAME
        }

        /** What a book is shared as: its file name without the extension. */
        fun titleOf(entry: BookEntry): String = if (entry.isDir) entry.name else entry.name.substringBeforeLast('.').ifEmpty { entry.name }
    }
}
