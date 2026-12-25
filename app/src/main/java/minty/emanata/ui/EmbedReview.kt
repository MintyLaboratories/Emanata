package minty.emanata.ui

import android.content.Context
import android.text.format.Formatter
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.R
import minty.emanata.compact.Compactor
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PackFolders
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.ComicBookInfo
import minty.emanata.meta.EmbedAnswers
import minty.emanata.meta.EmbedChoices
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.net.NetPolicy
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveKind
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.NameCharset
import minty.emanata.util.AppDispatchers
import minty.emanata.util.FileUtils
import minty.emanata.util.listed
import java.io.File
import java.util.concurrent.CancellationException

/** What "Embed metadata" embeds for a book or folder of loose images, and where each value comes from. */
internal class EmbedSources(context: Context, private val library: Library, private val prefs: Prefs) {
    private val app = context.applicationContext

    /**
     * What the Embed dialog offers for one book or folder: the [best] values, pages named by
     * entry name; [names], the book's pages in book order; [embedded] when its direction was
     * read in from the file; [detected], how detection found it; [fields] converted from
     * ComicBookInfo in its comment; [folder] for a folder of loose images; [bytes], a book's size.
     */
    data class Proposal(
        val path: String,
        val best: BookMetadata,
        val folder: Boolean = false,
        val names: List<String> = emptyList(),
        val embedded: Boolean = false,
        val detected: DirectionDetection.Detected? = null,
        val fields: List<Pair<String, String>> = emptyList(),
        val bytes: Long = 0
    )

    /** What book [id] at [path], whose pages are [names] and whose file [said] something already, embeds unreviewed ([EmbedChoices.best]); [facts] are read now unless given. */
    fun book(path: String, id: BookId?, names: List<String>, facts: BookFactsCache = facts(), said: EmbeddedSeed? = null): BookMetadata =
        EmbedChoices.best(library, id, layoutFolder(path), names, detected(id, facts), said)

    /** What is known of the books opened or looked at before, as read now. Blocking. */
    fun facts(): BookFactsCache = BookFactsCache(app).apply { load() }

    /** What the folder of loose images at [path], [book] once packed, embeds then ([EmbedChoices.ofFolder]). */
    fun folder(path: String, book: Compactor.Embedding.Source? = null): BookMetadata =
        EmbedChoices.ofFolder(library, path, layoutFolder(path), book?.pages.orEmpty(), book?.embedded)

    /** The book the folder of loose images at [path] makes: its images' names, and what its ComicInfo.xml says of them. Blocking. */
    private fun packed(path: String): Compactor.Embedding.Source {
        val contents = PackFolders.of(Remotes.file(path))
        val info = contents.extras.firstOrNull { ComicInfo.isComicInfo(it.name) }?.takeIf { it.length() <= ComicInfo.MAX_BYTES }
        val names = contents.images.map { it.name }
        val said = info?.let { file ->
            runCatching {
                val bytes = (if (file is RemoteFile) Remotes.inputStream(file.path) else file.inputStream()).use { it.readBytes() }
                EmbeddedSeed.of(ComicInfo.parse(bytes), names, contents.images.mapIndexed { i, f -> ArchiveEntry(f.name, f.length(), i) }, BookIds.xxh3)
            }.getOrNull()
        }
        return Compactor.Embedding.Source(names, said)
    }

    /**
     * What the Embed dialog offers for the book, or with [folder] the folder of loose images, at
     * [path]; [asked] once the user agreed to fetch it over a metered connection ([whole]),
     * whose bytes done and total [progress] hears. Blocking; stops with [CancellationException] once no longer [alive].
     */
    fun proposal(path: String, folder: Boolean, asked: Boolean = false, alive: () -> Boolean = { true }, progress: (Long, Long) -> Unit = { _, _ -> }): Proposal {
        if (folder) return packed(path).let { book ->
            val said = book.embedded?.direction
            val best = folder(path, book)
            val embedded = said?.vetted == true && said.dir == best.direction?.dir && library.folderLayout(path)?.dirChosen != true
            Proposal(path, best, folder = true, names = book.pages, embedded = embedded, detected = said?.let(EmbedChoices::detectedIn))
        }
        val book = Remotes.file(path)
        val file = whole(book, asked, alive, progress) ?: book
        if (!alive()) throw CancellationException("Canceled")
        val id = BookIds.find(book)
        // A book never opened: what its file says is not in the library yet.
        val unread = id == null || !library.embedSeeded(id)
        val (names, said) = runCatching {
            ArchiveReader.open(file, NameCharset.forBook(id, prefs.charset))?.use { r ->
                val entries = r.entries
                val names = Compactor.pagesOf(entries.map { it.path to it.size }).map { entries[it].path }
                // Not where each file unpacks those before it: Emanata writes no such archive.
                val info = if (unread && r.randomAccess) ComicInfo.read(r) else null
                names to info?.let { EmbeddedSeed.of(it, names, entries, BookIds.xxh3) }
            }
        }.getOrNull() ?: (emptyList<String>() to null)
        val detected = detected(id) ?: said?.direction?.let(EmbedChoices::detectedIn)
        val best = EmbedChoices.best(library, id, layoutFolder(path), names, detected, said)
        val confirmed = if (unread) said?.direction?.takeIf { it.vetted }?.dir else id?.let(library::embeddedDirection)
        val embedded = confirmed != null && best.direction?.from == BookMetadata.From.BOOK && best.direction.dir == confirmed
        val zip = file is RemoteFile || file.isFile && ArchiveKind.sniff(file) == ArchiveKind.ZIP
        val fields = if (zip) ComicBookInfo.find(OutputMarks.commentOf(file))?.fields.orEmpty() else emptyList()
        return Proposal(path, best, names = names, embedded = embedded, detected = detected, fields = fields, bytes = if (asked && book is RemoteFile) book.weight() else book.length())
    }

    /**
     * The local copy of [book], fetched now, where its server sends files only whole; when that
     * is to be asked first and was not ([unasked]), only one kept already. Null elsewhere, and when there is none.
     */
    private fun whole(book: File, asked: Boolean, alive: () -> Boolean, progress: (Long, Long) -> Unit): File? {
        if (book !is RemoteFile) return null
        return runCatching {
            when {
                Remotes.seekable(book.path) -> null
                asked || unasked(book) -> RemoteCache.fetch(book, app.cacheDir, canceled = { !alive() }, progress)
                else -> RemoteCache.cached(book, app.cacheDir)
            }
        }.getOrNull()
    }

    /** True when [book] may be fetched on this connection without a question; false for one whose size nothing tells where large ones are asked about. */
    private fun unasked(book: RemoteFile): Boolean {
        val rules = prefs.netRules
        if (!Remotes.overNetwork(book.path) || NetPolicy.startNow(Long.MAX_VALUE, rules) == NetPolicy.Start.RUN) return true
        return NetPolicy.startNow(book.weight().takeIf { it > 0 } ?: Long.MAX_VALUE, rules) == NetPolicy.Start.RUN
    }

    /** What the user's choices embedded come from, as now: the same while the user changed none, for any book. */
    fun choices(): List<Any?> = library.embedDocuments() + prefs.perSeries

    /** The folder whose layout the reader applies to what is at [path]: its folder with "Per-folder layout" on, else none. */
    private fun layoutFolder(path: String): String? = if (prefs.perSeries) File(path).parent else null

    /** The reading direction found for book [id] when it was last opened or looked at; null when none was. */
    private fun detected(id: BookId?, cache: BookFactsCache = facts()): DirectionDetection.Detected? {
        val facts = cache.get(id) ?: return null
        return facts.slices?.found ?: facts.detected
    }
}

/** The reviews under way on a screen and the answers given in them, outliving its rotation. */
internal class EmbedReviews : ViewModel() {
    /** What "Convert › Embed metadata" asks about ([FileActions.embed]), until all is answered. */
    var embedding: FileActions.Embedding? = null

    /** What was answered in the Convert sheet open, or closed by a rotation, for the next one of the same books ([EmbedRow]). */
    var sheet: Sheet? = null

    /** The answers for [paths], those among [folders] being folders: the ones [reviewed], and those of the review under way. */
    class Sheet(val paths: List<String>, val folders: Set<String>) {
        val reviewed = LinkedHashMap<String, BookMetadata>()
        var asked: EmbedReview.Asked? = null

        /** What [EmbedSources.choices] was as the screen closed the sheet; null before. A choice made since is newer than the answers, which end with it. */
        var choices: List<Any?>? = null
    }

    companion object {
        fun of(activity: AppCompatActivity): EmbedReviews = ViewModelProvider(activity)[EmbedReviews::class.java]
    }
}

/**
 * The Embed dialog: for each book (or folder of loose images) in turn, the values "Embed
 * metadata" writes, pre-filled with the best ones, each saying where it comes from. The user
 * changes them or confirms as they are; confirmed values are vetted ([EmbedAnswers]). "Use
 * these answers for the rest" gives the books after it the same answers, unseen. With
 * [rewrites], for books written themselves, it says that one on a share travels here and back.
 * Books that take a while to read show how far that is, with Cancel.
 */
internal class EmbedReview(private val activity: AppCompatActivity, private val sources: EmbedSources, private val rewrites: Boolean = false) {
    /** A review of [paths], those among [folders] being folders of loose images: how far it is, and what was [confirmed], by path. */
    class Asked(val paths: List<String>, val folders: Set<String> = emptySet()) {
        val confirmed = LinkedHashMap<String, BookMetadata>()

        /** The book to ask about next. */
        var at = 0

        /** The answers for all from [at] on; null while each is asked about. */
        var rest: EmbedAnswers.Answer? = null
    }

    /**
     * Steps through the books of [asked] from where it is; [done] hears what was confirmed when
     * the last is answered or the dialog is canceled (those confirmed before it kept).
     */
    fun show(asked: Asked, done: (Map<String, BookMetadata>) -> Unit) {
        val paths = asked.paths
        val confirmed = asked.confirmed
        val i = asked.at
        if (i >= paths.size) return done(confirmed)
        asked.rest?.let { answer ->
            return read(paths, i until paths.size, asked.folders, { done(confirmed) }) { others ->
                for (p in others) confirmed[p.path] = EmbedAnswers.confirmed(p.best, answer, seen = false)
                done(confirmed)
            }
        }
        read(paths, i..i, asked.folders, { done(confirmed) }) { (proposal) ->
            ask(proposal, i, paths.size, { done(confirmed) }) { answer, rest ->
                confirmed[proposal.path] = EmbedAnswers.confirmed(proposal.best, answer)
                asked.at = i + 1
                if (rest) asked.rest = answer
                show(asked, done)
            }
        }
    }

    /** Book [index] is being read, [done] of [total] bytes of it fetched (0 when it is read in place). */
    private class Reading(val index: Int, val done: Long = 0, val total: Long = 0)

    /** Reads those of [paths] at [which]; [then] hears what to offer for all of them, unless the user cancels: then [canceled] runs instead. */
    private fun read(paths: List<String>, which: IntRange, folders: Set<String>, canceled: () -> Unit, then: (List<EmbedSources.Proposal>) -> Unit) {
        val at = MutableStateFlow(Reading(which.first))
        activity.lifecycleScope.launch {
            val work = coroutineContext.job
            // Most books take a moment; one its server sends only whole, long enough to say so.
            val slow = launch {
                delay(SLOW_MS)
                tell(paths, at, work, canceled)
            }
            val found = which.map { i ->
                at.value = Reading(i)
                withContext(AppDispatchers.io) {
                    sources.proposal(paths[i], paths[i] in folders, rewrites, { isActive }) { done, total -> at.value = Reading(i, done, total) }
                }
            }
            slow.cancel()
            then(found)
        }
    }

    /** Shows how far reading [paths] is ([at]) until canceled itself; Cancel ends [work] and runs [canceled]. */
    private suspend fun tell(paths: List<String>, at: StateFlow<Reading>, work: Job, canceled: () -> Unit) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_import_progress, null)
        val text = view.findViewById<TextView>(R.id.import_progress_text)
        val bar = view.findViewById<LinearProgressIndicator>(R.id.import_progress).apply { max = STEPS }
        fun stop() {
            // A tap may come through once all is read.
            if (!work.isActive) return
            work.cancel()
            canceled()
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title(at.value.index, paths.size))
            .setView(view)
            .setNegativeButton(R.string.cancel) { _, _ -> stop() }
            .setOnCancelListener { stop() }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        try {
            at.collect { now ->
                dialog.setTitle(title(now.index, paths.size))
                val name = activity.getString(R.string.embed_reading, File(paths[now.index]).name)
                text.text = if (now.total <= 0) name
                else name + "\n" + activity.getString(R.string.file_amount, FileUtils.formatSize(activity, now.done), FileUtils.formatSize(activity, now.total))
                if (now.total > 0) bar.setProgressCompat((now.done * STEPS / now.total).toInt(), true)
                else if (!bar.isIndeterminate) bar.setProgressCompat(0, false)
            }
        } finally {
            dialog.dismiss()
        }
    }

    /** The dialog's title for book [index] of [count]. */
    private fun title(index: Int, count: Int): String =
        if (count > 1) activity.getString(R.string.embed_title_of, index + 1, count) else activity.getString(R.string.embed_title)

    /** Asks about [proposal], book [index] of [count]; [answered] hears the answer and whether it goes for the rest. */
    private fun ask(proposal: EmbedSources.Proposal, index: Int, count: Int, canceled: () -> Unit, answered: (EmbedAnswers.Answer, Boolean) -> Unit) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_embed, null)
        view.findViewById<TextView>(R.id.embed_book).text = File(proposal.path).name
        val note = view.findViewById<TextView>(R.id.embed_share_note)
        note.text = activity.getString(R.string.embed_share_note, Formatter.formatShortFileSize(activity, proposal.bytes))
        show(rewrites && Remotes.isRemote(proposal.path), note)
        val best = proposal.best
        val offered = best.direction?.dir
        view.findViewById<TextView>(R.id.embed_direction_source).text = offered?.let {
            activity.getString(R.string.direction_info, activity.getString(label(it)), source(proposal))
        } ?: activity.getString(R.string.embed_source_none)
        val group = view.findViewById<RadioGroup>(R.id.embed_direction)
        group.check(idOf(offered))
        val cover = view.findViewById<MaterialSwitch>(R.id.embed_cover)
        val coverAt = best.cover?.let { proposal.names.indexOf(it) }?.takeIf { it >= 0 }
        if (coverAt != null) cover.text = activity.getString(R.string.embed_cover, coverAt + 1)
        show(coverAt != null, cover, view.findViewById(R.id.embed_cover_source))
        val spreads = view.findViewById<MaterialSwitch>(R.id.embed_spreads)
        val res = activity.resources
        val parts = listOfNotNull(
            best.firstAlone?.let { activity.getString(if (it) R.string.embed_spreads_first_alone else R.string.embed_spreads_first_paired) },
            best.alone.size.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.embed_spreads_alone, it, it) },
            best.pairedWithNext.size.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.embed_spreads_paired, it, it) }
        )
        if (parts.isNotEmpty()) spreads.text = activity.getString(R.string.embed_spreads, parts.listed(activity))
        show(parts.isNotEmpty(), spreads, view.findViewById(R.id.embed_spreads_source))
        val fields = view.findViewById<TextView>(R.id.embed_fields)
        fields.text = activity.getString(R.string.embed_fields, proposal.fields.joinToString("\n") { (k, v) -> activity.getString(R.string.embed_field, k, v) })
        show(proposal.fields.isNotEmpty(), fields)
        val rest = view.findViewById<MaterialCheckBox>(R.id.embed_rest)
        show(index + 1 < count, rest)
        var answered = false
        AlertDialog.Builder(activity)
            .setTitle(title(index, count))
            .setView(view)
            .setPositiveButton(R.string.embed_confirm) { _, _ ->
                answered = true
                val picked = directionOf(group.checkedRadioButtonId)
                answered(EmbedAnswers.Answer(picked, picked != offered, cover.isChecked, spreads.isChecked), rest.isChecked)
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { if (!answered) canceled() }
            .show()
    }

    /** Where [proposal]'s direction comes from, as the reader sheet says it. */
    private fun source(proposal: EmbedSources.Proposal): String {
        val direction = proposal.best.direction ?: return ""
        return when (direction.from) {
            BookMetadata.From.BOOK -> activity.getString(
                when {
                    proposal.embedded -> R.string.direction_source_embedded
                    proposal.folder -> R.string.direction_source_folder
                    else -> R.string.direction_source_book
                }
            )
            BookMetadata.From.FOLDER -> activity.getString(if (proposal.folder) R.string.embed_source_parent else R.string.direction_source_folder)
            BookMetadata.From.DETECTED -> activity.getString(R.string.embed_source_detected, proposal.detected?.let(::detectedFrom).orEmpty())
        }
    }

    private fun detectedFrom(found: DirectionDetection.Detected): String = when (found.source) {
        DirectionDetection.Source.COMIC_INFO -> activity.getString(R.string.direction_from_comic_info)
        DirectionDetection.Source.COVER -> activity.getString(R.string.direction_from_cover)
        DirectionDetection.Source.PUBLISHER -> activity.getString(R.string.direction_from_publisher, found.detail.orEmpty())
        DirectionDetection.Source.SHAPE -> activity.getString(R.string.direction_from_shape)
        DirectionDetection.Source.SEAMS -> activity.getString(R.string.direction_from_seams)
        DirectionDetection.Source.EMBEDDED, DirectionDetection.Source.EMBEDDED_UNVETTED -> activity.getString(R.string.direction_from_embedded)
    }

    private fun show(visible: Boolean, vararg views: View) {
        for (v in views) v.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private companion object {
        /** How long reading a book may take unsaid. */
        const val SLOW_MS = 1_500L

        /** The progress bar's steps. */
        const val STEPS = 1_000

        fun label(dir: ReadingDirection): Int = when (dir) {
            ReadingDirection.LTR -> R.string.reading_ltr
            ReadingDirection.RTL -> R.string.reading_rtl
            ReadingDirection.TTB -> R.string.reading_ttb
        }

        fun idOf(dir: ReadingDirection?): Int = when (dir) {
            ReadingDirection.LTR -> R.id.embed_ltr
            ReadingDirection.RTL -> R.id.embed_rtl
            ReadingDirection.TTB -> R.id.embed_ttb
            null -> R.id.embed_none
        }

        fun directionOf(id: Int): ReadingDirection? = when (id) {
            R.id.embed_ltr -> ReadingDirection.LTR
            R.id.embed_rtl -> ReadingDirection.RTL
            R.id.embed_ttb -> ReadingDirection.TTB
            else -> null
        }
    }
}

/**
 * The Embed metadata row of a Convert sheet [view] for [paths], those among [folders] being folders of loose images:
 * checked as last confirmed ([Prefs.embedMetadata]); "Review…" opens the Embed dialog on top
 * and checks the box once anything was confirmed. A rotation closes the sheet: the next one for
 * the same books has the answers given, and its review goes on from there ([EmbedReviews]),
 * unless the user's choices for books changed in between.
 */
internal class EmbedRow(
    activity: AppCompatActivity,
    view: View,
    private val prefs: Prefs,
    sources: EmbedSources,
    paths: List<String>,
    folders: Set<String> = emptySet()
) {
    private val box = view.findViewById<MaterialCheckBox>(R.id.convert_embed).apply { isChecked = prefs.embedMetadata }
    private val reviews = EmbedReviews.of(activity)
    private val answers = reviews.sheet?.takeIf { it.paths == paths && it.folders == folders && it.choices == sources.choices() } ?: EmbedReviews.Sheet(paths, folders)

    init {
        reviews.sheet = answers
        answers.asked?.let { answers.reviewed.putAll(it.confirmed) }
        if (answers.reviewed.isNotEmpty()) box.isChecked = true
        view.findViewById<View>(R.id.convert_embed_review).setOnClickListener {
            val asked = answers.asked ?: EmbedReview.Asked(paths, folders).also { answers.asked = it }
            EmbedReview(activity, sources).show(asked) { confirmed ->
                answers.asked = null
                answers.reviewed.putAll(confirmed)
                if (confirmed.isNotEmpty()) box.isChecked = true
            }
        }
        val closing = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                answers.choices = sources.choices()
            }
        }
        activity.lifecycle.addObserver(closing)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            /** Closed by the user, the sheet takes its answers with it. */
            override fun onViewDetachedFromWindow(v: View) {
                activity.lifecycle.removeObserver(closing)
                if (!activity.isChangingConfigurations && reviews.sheet === answers) reviews.sheet = null
            }
        })
    }

    /** As the sheet is confirmed: the box remembered, and what to embed; null when unchecked. */
    fun confirmed(): FileJobs.Embed? {
        prefs.embedMetadata = box.isChecked
        return if (box.isChecked) FileJobs.Embed(answers.reviewed.toMap()) else null
    }
}
