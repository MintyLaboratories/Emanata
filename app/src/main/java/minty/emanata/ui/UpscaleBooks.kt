package minty.emanata.ui

import android.content.Context
import minty.emanata.ai.AiChain
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import minty.emanata.ai.PageTimes
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.FolderReader
import minty.emanata.compact.JxlCodec
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PackFolders
import minty.emanata.compact.UpscalePage
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.BookPlan
import minty.emanata.files.Container
import minty.emanata.files.ConvertEstimate
import minty.emanata.files.ConvertOp
import minty.emanata.files.ConvertRates
import minty.emanata.files.PagePlan
import minty.emanata.files.UpscaleJournal
import minty.emanata.files.UpscaleEstimate
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.NameCharset
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * A book on the device, or with [folder] a folder of loose images, to upscale: its [bytes],
 * the models it is read with ([picks], of the default chain [kind]), whether AI processing is
 * on or not, and its [hidden] pages. [done] when its mark says it was upscaled already. Its
 * [pages] once read ([UpscaleBooks.read]); none when it holds other archives.
 */
internal data class UpscaleBook(
    val path: String,
    val folder: Boolean,
    val bytes: Long,
    val picks: AiPicks,
    val kind: ChainKind,
    val hidden: Set<Int> = emptySet(),
    val done: Boolean = false,
    val pages: List<UpscalePage>? = null
) {
    /** Its models with [changed] laid over them, and the fallback set for books of its kind. */
    fun chain(prefs: Prefs, changed: Map<AiStep, String?> = emptyMap()): UpscaleChain = UpscaleChain.of(prefs, AiPicks(changed).over(picks), kind)

    /** The pages that go into the new book, its hidden ones left out with [skipHidden]; none before they are read. */
    fun pagesTo(skipHidden: Boolean): List<UpscalePage> = pages.orEmpty().let { all -> if (skipHidden) all.filterIndexed { i, _ -> i !in hidden } else all }
}

/**
 * What to expect of upscaling books: the [seconds] each takes; the bytes of those to upscale
 * ([before]) and of their new files ([after], null before any page is read); how many [pages]
 * were read, those of them [kept] as they are, some for their size alone ([tooLarge]), and
 * whether that is all of them ([complete]); and the models that must be there ([needs]).
 */
internal class UpscaleForecast(
    val seconds: List<Double>, val before: Long, val after: Long?, val pages: Int, val kept: Int, val tooLarge: Boolean, val complete: Boolean, val needs: List<AiModel>
)

/** Finds out about books to upscale before their pages are made. Everything here blocks. */
internal class UpscaleBooks(context: Context, private val library: Library, private val prefs: Prefs, private val jxl: () -> JxlCodec?) {
    private val app = context.applicationContext
    private val sources = EmbedSources(app, library, prefs)
    private val finished = UpscaledPages(UpscaledPages.dirIn(app.cacheDir))

    /** The runs queued or under way ([UpscaleRuns]). */
    val journal = UpscaleJournal(File(app.filesDir, "upscale-runs"))
    private val codec by lazy { runCatching(jxl).getOrNull() }

    /** What is known of the books at [paths], then of the folders of loose images at [folders], before their pages are read. */
    fun look(paths: List<String>, folders: List<String>): List<UpscaleBook> {
        val facts = sources.facts()
        return paths.map { look(it, false, facts) } + folders.map { look(it, true, facts) }
    }

    private fun look(path: String, folder: Boolean, facts: BookFactsCache): UpscaleBook {
        val file = File(path)
        val id = if (folder) null else BookIds.find(file)
        val holds = if (folder) path else file.parent
        val direction = (if (folder) sources.folder(path) else sources.book(path, id, emptyList(), facts)).direction?.dir
        val rightToLeft = if (direction != null) direction == ReadingDirection.RTL else prefs.readingDir == ReadingDirection.RTL.key
        val kind = ChainKind.resolve(id?.let(library::chainKind), holds?.let(library::folderChainKind), rightToLeft)
        return UpscaleBook(
            path, folder, if (folder) PackFolders.of(file).images.sumOf { it.length() } else file.length(),
            AiChain.picks(prefs, id?.let(library::aiPicks), kind, holds?.let(library::folderAiPicks)), kind,
            id?.let(library::hiddenPages).orEmpty(), !folder && OutputMarks.verified(file, BookIds.xxh3).upscaled
        )
    }

    /** [book] with its pages read by their headers; whole while pages of an earlier run are kept, to tell those finished. Throws [CancellationException] once not [alive]. */
    fun read(book: UpscaleBook, alive: () -> Boolean = { true }): UpscaleBook {
        if (book.pages != null || book.done) return book
        val whole = finished.keys().isNotEmpty()
        val pages = try {
            open(book).use { UpscalePage.readAll(it, codec, whole, alive) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not an archive, or damaged: its turn in the job says so.
            null
        }
        return book.copy(pages = pages.orEmpty())
    }

    private fun open(book: UpscaleBook): ArchiveReader {
        val file = File(book.path)
        if (book.folder) return FolderReader(PackFolders.of(file).images, file)
        return ArchiveReader.open(file, NameCharset.forBook(file, prefs.charset)) ?: throw IOException("Not an archive: ${file.name}")
    }

    /** What pages through [chain] at [quality] and [effort] take and come to here. */
    fun estimate(chain: UpscaleChain, quality: Int, effort: Int): UpscaleEstimate =
        UpscaleEstimate(ConvertRates.get(app), chain, quality, effort, PageTimes.of(app)::estimate, finished.keys())

    /** What to expect of [books], each through its chain in [chains]; those whose pages are not read are taken to be like the others, by bytes. */
    fun forecast(books: List<UpscaleBook>, chains: List<UpscaleChain>, quality: Int, effort: Int, skipHidden: Boolean): UpscaleForecast {
        val rates = ConvertRates.get(app)
        val estimates = HashMap<UpscaleChain, UpscaleEstimate>()
        var pages = 0
        var kept = 0
        var tooLarge = false
        var read = 0L
        var made = 0L
        val needs = LinkedHashMap<String, AiModel>()
        fun need(models: List<AiModel>) = models.forEach { needs.getOrPut(it.id) { it } }
        val plans = books.mapIndexed { i, book ->
            val container = Container.of(book.path, book.folder)
            if (book.done) return@mapIndexed BookPlan(book.bytes, container = container, done = true)
            val chain = chains[i]
            need(chain.models)
            if (book.pages == null) {
                // Its pages may need any of them.
                need(chain.alternates)
                return@mapIndexed BookPlan(book.bytes, container = container)
            }
            val estimate = estimates.getOrPut(chain) { estimate(chain, quality, effort) }
            val shown = book.pagesTo(skipHidden)
            val each = shown.map(estimate::of)
            for (p in shown) p.runIn(chain)?.let { run -> need(run.steps.map { it.first }) }
            pages += each.size
            kept += each.count { !it.enlarged }
            tooLarge = tooLarge || shown.indices.any { !each[it].enlarged && !shown[it].animated && shown[it].width > 0 }
            val others = (book.bytes - book.pages.sumOf { it.bytes }).coerceAtLeast(0)
            val after = each.sumOf { it.bytes } + others
            read += book.bytes
            made += after
            BookPlan(book.bytes, container = container, pages = shown.mapIndexed { k, p -> PagePlan(ConvertEstimate.formatOf(p.path), p.bytes, seconds = each[k].seconds) }, made = after)
        }
        val before = books.filterNot { it.done }.sumOf { it.bytes }
        return UpscaleForecast(
            ConvertEstimate(rates).forecast(ConvertOp.UPSCALE, plans), before, if (read > 0) (before.toDouble() * made / read).toLong() else null,
            pages, kept, tooLarge, books.all { it.done || it.pages != null }, needs.values.toList()
        )
    }
}
