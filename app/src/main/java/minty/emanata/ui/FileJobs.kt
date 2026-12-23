package minty.emanata.ui

import android.content.Context
import minty.emanata.BuildConfig
import minty.emanata.ai.AiPicks
import minty.emanata.ai.JobAi
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.PageUpscaler
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.AndroidImages
import minty.emanata.compact.CompactWorkers
import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.compact.FolderReader
import minty.emanata.compact.Handovers
import minty.emanata.compact.InPlaceEmbed
import minty.emanata.compact.JxlCodec
import minty.emanata.compact.LibJxl
import minty.emanata.compact.LossyJxl
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PackFolders
import minty.emanata.compact.PageWork
import minty.emanata.compact.SidesFiles
import minty.emanata.compact.UpscaleStopped
import minty.emanata.compact.UpscaleWork
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookCaches
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.FreeSpace
import minty.emanata.data.Library
import minty.emanata.data.LikenessStore
import minty.emanata.data.OpenBooks
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.files.BookDelivery
import minty.emanata.files.BookMeter
import minty.emanata.files.BookPlan
import minty.emanata.files.Container
import minty.emanata.files.ConvertEstimate
import minty.emanata.files.ConvertOp
import minty.emanata.files.ConvertRates
import minty.emanata.files.DeviceSpace
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.Node
import minty.emanata.files.PagePlan
import minty.emanata.files.ShareUpload
import minty.emanata.files.Transfer
import minty.emanata.files.UpscaleEstimate
import minty.emanata.files.UpscaleJournal
import minty.emanata.files.WorkRates
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.EmanataData
import minty.emanata.net.ChangeRefused
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetWork
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveJunk
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.NameCharset
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSources
import minty.emanata.reader.PreviewStore
import minty.emanata.reader.SpreadSeams
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Formats
import kotlinx.coroutines.asExecutor
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.time.LocalDate
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.Locale
import java.util.zip.ZipFile

/**
 * The work of queued file operations ([FileWork]): it holds the application, never a
 * screen, so a long queue keeps no screen alive. Favorites, history, bookmarks and all
 * else kept for an item follow it when it moves or is renamed, and go when it is deleted.
 */
internal class FileJobs(
    context: Context,
    private val library: Library,
    private val prefs: Prefs,
    /** The AI models of one Upscale run, closed with it. Tests stand in their own. */
    private val upscaler: (Context) -> PageUpscaler = JobAi::of,
    /** What encodes upscaled pages; null where libjxl is missing. Tests stand in their own. */
    private val jxl: () -> JxlCodec? = ::platformJxl,
    /** The room for files made. Tests stand in their own. */
    space: (Context) -> FreeSpace = FreeSpace::of,
    /** What makes pages anew for Compact and Make compatible; null where libjxl is missing. Tests stand in their own. */
    private val pageWork: () -> PageWork? = ::platformPages
) {
    private val app = context.applicationContext
    private val space by lazy { space(app) }

    /** What "Embed metadata" embeds unreviewed. */
    private val sources = EmbedSources(app, library, prefs)

    /** What is known of books to upscale before the work. */
    val upscales = UpscaleBooks(app, library, prefs, jxl)

    /** Books' data on its way to their rebuilt files ([recover]). */
    internal val handovers = Handovers(File(app.filesDir, HANDOVERS))

    /** Hears each step of writing a book in place ([InPlaceEmbed.Step]); tests throw from it as if the app stopped there. */
    internal var embedSteps: (InPlaceEmbed.Step) -> Unit = {}

    /**
     * An item to paste under [name], over what has that name there when [replace]: the item
     * [over], found there as the user chose to replace it.
     */
    data class Plan(val item: FileClipboard.Item, val name: String, val replace: Boolean = false, val over: Node? = null)

    /**
     * The folder at [folder] to pack into [name] beside it, over the file there when
     * [replace]: the one [over], found there as the user chose to replace it. Its [unusual]
     * files and dot-folders (names, as asked about) go in too when [unusualToo]; left out,
     * they are deleted with the folder. With [keepFolder] the folder stays as it is.
     */
    data class PackPlan(
        val folder: String,
        val name: String,
        val replace: Boolean = false,
        val over: Node? = null,
        val unusual: List<String> = emptyList(),
        val unusualToo: Boolean = false,
        val keepFolder: Boolean = false
    )

    /**
     * "Embed metadata" for a Convert run: what was confirmed in the Embed dialog, by the path
     * of each book or folder reviewed, embedded as vetted; the rest embed what [EmbedSources]
     * gives: the user's choices as they are and, without a direction chosen, the one detected, unvetted.
     */
    class Embed(val reviewed: Map<String, BookMetadata> = emptyMap())

    /**
     * What is at each of [paths] as they are chosen, looked up at once beside the queue: a
     * queued operation then acts only on what was chosen ([changed]). Null where nothing is,
     * a failure where the lookup failed.
     */
    fun look(paths: List<String>): Future<List<Result<Node?>>> =
        CompletableFuture.supplyAsync({ paths.map { runCatching { FileSpaces.of(it).stat(it) } } }, Looks.executor)

    /** Where [look] runs: the I/O threads; tests may stand in another. */
    internal object Looks {
        @Volatile
        var executor: Executor = AppDispatchers.io.asExecutor()
    }

    /**
     * Why [path] is no longer what was [chosen] there: gone, or changed or replaced; null when it
     * is, or when either lookup failed (the operation then fails or not on its own).
     */
    private fun changed(path: String, chosen: Result<Node?>?): FileProblem? {
        val now = runCatching { FileSpaces.of(path).stat(path) }.getOrElse { return null }
        val name = File(path).name
        if (now == null) return FileProblem(FileProblem.Kind.GONE, name)
        if (chosen == null || chosen.isFailure) return null
        return if (same(chosen.getOrNull(), now)) null else FileProblem(FileProblem.Kind.ALTERED, name)
    }

    /** True when [was] and [now] look like the same item, unchanged; a size not known then may be now. */
    private fun same(was: Node?, now: Node?): Boolean =
        was != null && now != null && was.isDirectory == now.isDirectory && (was.size == now.size || was.size < 0) && was.modified == now.modified

    /**
     * [plan] as things are now in [targetDir], whose names [taken] (lowercase) holds once
     * listed: a name taken since it was planned keeps both, as does a Replace when what it
     * would replace is no longer what the user chose to replace.
     */
    private fun settle(plan: Plan, targetDir: String, taken: Lazy<MutableSet<String>>): Plan {
        val space = FileSpaces.of(targetDir)
        // Unknown: the transfer finds out, and fails as it would.
        val there = runCatching { space.stat(Transfer.child(targetDir, plan.name)) }.getOrElse { return plan }
        if (there == null) return plan.copy(replace = false)
        if (plan.replace && same(plan.over, there)) return plan
        val name = Transfer.keepBothName(plan.item.name, plan.item.isDir) { it.lowercase(Locale.ROOT) in taken.value }
        return plan.copy(name = name, replace = false)
    }

    /**
     * The shares one operation found unreachable: its items left on them are not tried, so
     * a share going away mid-operation stops them at once, with one failure told.
     */
    internal class Down {
        private val ids = HashSet<String>()

        /** Notes the shares of [paths] unreachable when [error] says one is: those that count as such now, else all of them. */
        fun heard(error: Throwable?, vararg paths: String) {
            if (!unreachable(error)) return
            val shares = paths.mapNotNull { Remotes.idOf(it) }.distinct()
            val now = shares.filter { Remotes.unreachable(it) }
            ids += now.ifEmpty { shares }
        }

        /** True when any of [paths] is on a share found unreachable. */
        fun blocks(vararg paths: String): Boolean = paths.any { p -> Remotes.idOf(p)?.let { it in ids } == true }

        private fun unreachable(error: Throwable?): Boolean =
            generateSequence(error) { it.cause }.take(8).any { it is RemoteException && it.reason == RemoteException.Reason.UNREACHABLE }
    }

    /** The lookups of [chosen] once done, none when they failed. */
    private fun settled(chosen: Future<List<Result<Node?>>>): List<Result<Node?>>? = runCatching { chosen.get() }.getOrNull()

    /** Renames [path] to [name], unless it is no longer what was [chosen] ([look]). */
    fun rename(path: String, name: String, chosen: Future<List<Result<Node?>>>): FileWork.Outcome {
        val target = Transfer.child(Transfer.parentOf(path), name)
        changed(path, settled(chosen)?.firstOrNull())?.let { throw it }
        Transfer().rename(path, name)
        followMove(path, target)
        return FileWork.Outcome.Done(target, gone = listOf(path))
    }

    /**
     * Deletes [items] one at a time, going on past one that fails; one no longer what was
     * [chosen] ([look]) is left alone, and said.
     */
    fun delete(items: List<FileClipboard.Item>, chosen: Future<List<Result<Node?>>>, p: FileWork.Progress): FileWork.Outcome {
        val seen = settled(chosen)
        val gone = ArrayList<String>()
        val down = Down()
        var done = 0
        var failure: Exception? = null
        for ((i, item) in items.withIndex()) {
            val path = item.path
            if (down.blocks(path)) continue
            if (items.size > 1) {
                if (!p.alive) return FileWork.Outcome.Canceled(done, items.size, gone)
                p.item(item.name, i, items.size)
            }
            changed(path, seen?.getOrNull(i))?.let {
                if (failure == null) failure = it
                continue
            }
            val space = FileSpaces.of(path)
            val error = attempt { space.delete(path) }
            // Even a partial failure may have removed it.
            val removed = runCatching { space.stat(path) == null }.getOrDefault(false)
            if (removed) {
                forget(path)
                gone += path
            }
            if (error is CancellationException) return FileWork.Outcome.Canceled(done + (if (removed) 1 else 0), items.size, gone)
            if (error == null || removed) done++ else if (failure == null) failure = error
            down.heard(error, path)
        }
        return failure?.let { FileWork.Outcome.Failed(it, done, items.size, gone) } ?: FileWork.Outcome.Done(null, gone = gone, count = done)
    }

    /**
     * Pastes [plans] of [clip] into [targetDir] one at a time, going on past one that fails;
     * what a move failed at or never reached is picked up again ([giveBack]).
     */
    fun transfer(clip: FileClipboard.Clip, targetDir: String, plans: List<Plan>, p: FileWork.Progress): FileWork.Outcome {
        val move = clip.move
        val taken = lazy { FileSpaces.of(targetDir).list(targetDir).mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) } }
        var first: String? = null
        var sourceLeft = false
        val gone = ArrayList<String>()
        // Sources not pasted (yet).
        val unsettled = plans.map { it.item.path }.toHashSet()
        val down = Down()
        var done = 0
        var failure: Exception? = null
        fun ended(outcome: FileWork.Outcome): FileWork.Outcome {
            val back = giveBack(clip, plans.map { it.item }.filter { it.path in unsettled })
            return if (outcome is FileWork.Outcome.Canceled) outcome.copy(givenBack = back) else outcome
        }
        for ((i, planned) in plans.withIndex()) {
            if (down.blocks(planned.item.path, targetDir)) continue
            if (plans.size > 1) {
                if (!p.alive) return ended(FileWork.Outcome.Canceled(done, plans.size, gone))
                p.item(planned.item.name, i, plans.size)
            }
            val plan = try {
                settle(planned, targetDir, taken)
            } catch (e: Exception) {
                if (failure == null) failure = e
                down.heard(e, planned.item.path, targetDir)
                continue
            }
            if (taken.isInitialized()) taken.value += plan.name.lowercase(Locale.ROOT)
            if (first == null) first = Transfer.child(targetDir, plan.name)
            val source = plan.item.path
            val target = Transfer.child(targetDir, plan.name)
            val result = try {
                Transfer(alive = { p.alive }, progress = p::report, stoppable = p::stoppable)
                    .run(source, targetDir, plan.name, move, plan.replace)
            } catch (e: CancellationException) {
                return ended(FileWork.Outcome.Canceled(done, plans.size, gone))
            } catch (e: Exception) {
                if (failure == null) failure = e
                down.heard(e, source, targetDir)
                continue
            }
            done++
            unsettled -= source
            // What was kept for a replaced item goes with it.
            if (plan.replace) library.removePathsUnder(target)
            if (move) {
                if (result.sourceLeft) {
                    sourceLeft = true
                } else {
                    followMove(source, target)
                    gone += source
                }
            }
        }
        return ended(failure?.let { FileWork.Outcome.Failed(it, done, plans.size, gone) } ?: FileWork.Outcome.Done(first, sourceLeft, gone, done))
    }

    /**
     * Downloads the catalog book [plan] names into folder [targetDir] of the device, made when it
     * is not there, as [transfer] copies a book. The copy and the book read online are one book
     * from then on ([sameBook]).
     */
    fun download(plan: Plan, targetDir: String, p: FileWork.Progress): FileWork.Outcome {
        val book = Remotes.file(plan.item.path) as RemoteFile
        val dir = File(targetDir)
        val missing = generateSequence(dir) { it.parentFile }.takeWhile { !it.exists() }.toList()
        val near = missing.lastOrNull()?.parentFile ?: dir
        if (!FreeSpace.of(app).claim(near, book.bytesToFetch())) throw ChangeRefused(ChangeRefused.Why.FULL)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Could not make ${dir.name}")
        val outcome = transfer(FileClipboard.Clip(listOf(plan.item), move = false), targetDir, listOf(plan), p)
        val copy = (outcome as? FileWork.Outcome.Done)?.path
        if (copy == null) {
            // Only the folders made for it, and only while nothing else is in them.
            missing.forEach { it.delete() }
            return outcome
        }
        // Downloaded all the same when its data cannot follow.
        attempt { sameBook(book, File(copy)) }
        return outcome.copy(summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(targetDir, listOf(copy))))
    }

    /**
     * Makes [copy], just downloaded, and catalog book [book] one: read online it goes by the
     * copy's Book ID from now on, and what was kept for it under the ID its catalog's record stood
     * for ([BookIds.standIn]) goes over to it, page by page, joining what the copy had.
     */
    private fun sameBook(book: RemoteFile, copy: File) {
        val id = BookIds.of(copy)
        val old = BookIds.standIn(book)
        val listed = Remotes.pageCount(book.path)
        Remotes.copied(book.path, id)
        book.fresh()?.let { BookIds.ofCopy(book, it.size, it.modified, copy) }
        val ref = BookRef(id, copy.path)
        if (old == null || old == id || !library.hasData(old)) return library.seen(ref)
        carryOnline(old, ref, listed) { runCatching { PageSources.open(copy, prefs.charset, app.cacheDir).use { it.pageCount } }.getOrDefault(0) }
    }

    /**
     * Hands catalog book [book], opened with [count] pages and the ID [id] of its own file, what was
     * kept for it under the ID standing for it ([BookIds.standIn]) while that file was refused. Blocking.
     */
    fun fileReadable(book: RemoteFile, id: BookId, count: Int) {
        val old = BookIds.standIn(book)
        if (old == null || old == id || !library.hasData(old)) return
        carryOnline(old, BookRef(id, book.path), Remotes.pageCount(book.path)) { count }
    }

    /** Hands [to], which has the pages [count] tells (0: not known), what was kept for the same book read online as [old], of [listed] pages: page by page, joining what it had. */
    private fun carryOnline(old: BookId, to: BookRef, listed: Int, count: () -> Int) {
        val pages = count().takeIf { it > 0 } ?: listed.takeIf { it > 0 } ?: return
        library.carryOver(old, to, IntArray(maxOf(pages, listed)) { if (it < pages) it else -1 }, pages, merge = true)
    }

    /** What a rebuild makes of each book, the operation it runs as, the word naming a new file beside it, the mark it leaves, and its action as rates know it. */
    enum class Rebuild(val kind: FileWork.Kind, val suffix: String, val mark: OutputMarks.Operation, val op: ConvertOp) {
        /** Pages made smaller losslessly. */
        COMPACT(FileWork.Kind.COMPACT, SUFFIX_COMPACTED, OutputMarks.Operation.COMPACT, ConvertOp.COMPACT),

        /** Pages in formats few readers open made ones every reader opens. */
        COMPATIBLE(FileWork.Kind.COMPATIBLE, SUFFIX_COMPATIBLE, OutputMarks.Operation.COMPATIBLE, ConvertOp.COMPATIBLE),

        /** Every file copied as it is into a CBZ: a solid archive made quick to open at any page. */
        REPACK(FileWork.Kind.REPACK, SUFFIX_REPACKED, OutputMarks.Operation.REPACK, ConvertOp.REPACK),

        /** Pages enlarged by AI models ([upscale]). */
        UPSCALE(FileWork.Kind.UPSCALE, SUFFIX_UPSCALED, OutputMarks.Operation.UPSCALE, ConvertOp.UPSCALE);

        /** True when [done] says a book had this done already, at the current version. */
        fun doneIn(done: OutputMarks.Done): Boolean = when (this) {
            COMPACT -> done.compactedBy != null
            COMPATIBLE -> done.compatible
            REPACK -> done.repacked
            UPSCALE -> done.upscaled
        }
    }

    /**
     * What an Upscale run makes pages with: each book's models by its path ([chains]), then lossy
     * JPEG XL at [quality] and [effort]. [books]: what was read of them before ([UpscaleBooks.read]);
     * the run reads the rest itself.
     */
    class Upscale(
        val chains: Map<String, UpscaleChain>, val quality: Int = LossyJxl.QUALITY, val effort: Int = LossyJxl.EFFORT, val books: List<UpscaleBook> = emptyList()
    )

    /**
     * Upscales the books at [paths] on the device one at a time, as [rebuild] rebuilds them:
     * every page through its book's models at their full output size ([UpscaleWork]), into
     * `<name> (upscaled).cbz` beside the book, or [inPlace]. Pages finished are kept until their
     * book is in place, so a run stopped goes on from there when asked again; a page not
     * enlarged stays byte for byte and is named ([FileWork.Summary.failed]). Where the models or
     * the encoder failed on some ([FileWork.Summary.broken]), the original stays also [inPlace]. A book already
     * upscaled is left as it is, as is one on a share. One open in the reader is worked on all
     * the same, and waited for before the new file takes its place. The new book starts without AI.
     * Then the folders of loose images [folders] names, [chosenFolders] being what was at each,
     * become new books the same way ([packAll]): `<name> (upscaled).cbz` beside a folder kept
     * ([PackPlan.keepFolder]), else the plan's name, the folder removed. [kept] hears how far it is.
     */
    fun upscale(
        paths: List<String>, upscale: Upscale, inPlace: Boolean, skipHidden: Boolean, chosen: Future<List<Result<Node?>>>, p: FileWork.Progress, embed: Embed? = null,
        folders: List<PackPlan> = emptyList(), chosenFolders: Future<List<Result<Node?>>> = look(folders.map { it.folder }), kept: UpscaleJournal.Job? = null
    ): FileWork.Outcome = UpscaledPages.using {
        val dirs = folders.map { it.folder }
        val count = paths.size + dirs.size
        val codec = jxl() ?: return@using FileWork.Outcome.Failed(IOException("JPEG XL is not available"), 0, count)
        Upscaling(upscale, codec, inPlace, skipHidden, p, kept).use { upscaling ->
            try {
                upscaling.plan(paths, dirs)
            } catch (e: CancellationException) {
                return@using FileWork.Outcome.Canceled(0, count)
            }
            fun books(p: FileWork.Progress) = rebuildAll(paths, Rebuild.UPSCALE, inPlace, skipHidden, chosen, p, embed = embed, upscaling = upscaling)
            fun packs(p: FileWork.Progress) = packAll(folders, false, chosenFolders, p, embed, upscaling)
            if (dirs.isEmpty()) return@using books(p)
            if (paths.isEmpty()) return@using packs(p)
            val first = books(Part(p, paths, 0, count))
            if (first is FileWork.Outcome.Canceled) first.copy(count = count) else FileWork.Outcome.both(first, packs(Part(p, dirs, paths.size, count)), count)
        }
    }

    /** Tells [p] of [items], those from [first] on of an operation on [all]. */
    private class Part(private val p: FileWork.Progress, items: List<String>, private val first: Int, private val all: Int) : FileWork.Progress by p {
        init {
            // Work on one item names none.
            if (items.size == 1) p.item(File(items[0]).name, first, all)
        }

        override fun item(name: String, index: Int, count: Int) = p.item(name, first + index, all)
    }

    /**
     * What is known of the books at [paths] for [how] without decoding anything: each book's
     * size; for as long as [markMs] lasts, whether its mark says it had this done (only the
     * archive's end is read); and for as long as [listMs] lasts, the pages its archive lists.
     * A share is read for that only where background hashing may read it ([NetWork.HASHING]),
     * and only its ZIP books, whose end tells both. Stops reading once not [alive]. Blocking.
     */
    fun planBooks(paths: List<String>, how: Rebuild, alive: () -> Boolean = { true }, listMs: Long = PLAN_MS, markMs: Long = MARK_MS): List<BookPlan> {
        val start = System.nanoTime()
        fun within(ms: Long) = System.nanoTime() - start <= ms * 1_000_000
        return paths.map { path ->
            val book = Remotes.file(path)
            val unread = BookPlan(book.length(), ConvertRates.location(path), Container.of(book.name, false), done = null)
            if (!within(markMs) || !alive()) return@map unread
            if (book is RemoteFile && (unread.container != Container.ZIP || !NetPolicy.mayAt(NetWork.HASHING, path))) return@map unread
            if (how.doneIn(OutputMarks.verified(book, BookIds.xxh3))) return@map unread.copy(done = true)
            val plan = unread.copy(done = false)
            if (!within(listMs) || !alive()) return@map plan
            runCatching {
                ArchiveReader.open(book, NameCharset.forBook(book, prefs.charset))?.use { reader ->
                    val entries = reader.entries
                    // Left as it is: its pages are in archives inside it.
                    if (entries.any { Formats.isArchiveName(it.path) && !ArchiveJunk.isJunk(it.path, it.size) }) return@use plan.copy(done = true)
                    val pages = entries.filter { Formats.isImageName(it.path) && !ArchiveJunk.isJunk(it.path, it.size) }
                    // Only where reading a page unpacks no other.
                    val lossy = if (how.op.step != null && reader.randomAccess) ConvertEstimate.lossyPages(pages.map { it.path }) { i -> reader.read(pages[i]) { head(it) } } else emptySet()
                    plan.copy(pages = pages.map { pagePlan(it.path, it.size, lossy) })
                } ?: plan
            }.getOrDefault(plan)
        }
    }

    /**
     * What is known of the folders at [folders] to pack, [compacted] or not: for as long as
     * [listMs] lasts, their images and the files packed with them; past it, only the bytes of
     * the files in them. Stops reading once not [alive]. Blocking.
     */
    fun planFolders(folders: List<String>, compacted: Boolean = false, alive: () -> Boolean = { true }, listMs: Long = PLAN_MS): List<BookPlan> {
        val start = System.nanoTime()
        return folders.map { path ->
            val location = ConvertRates.location(path)
            when {
                !alive() -> BookPlan(0, location, Container.FOLDER, done = null)
                System.nanoTime() - start > listMs * 1_000_000 ->
                    BookPlan(File(path).listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L, location, Container.FOLDER)
                else -> planFolder(path, compacted)
            }
        }
    }

    /** What is known of the folder at [path] to pack, [compacted] or not: its images and the files packed with them. */
    private fun planFolder(path: String, compacted: Boolean): BookPlan {
        val contents = PackFolders.of(File(path))
        val files = contents.images + contents.extras
        val lossy = if (compacted) ConvertEstimate.lossyPages(contents.images.map { it.name }) { i -> contents.images[i].inputStream().use(::head) } else emptySet()
        val pages = contents.images.map { pagePlan(it.name, it.length(), lossy) }
        return BookPlan(files.sumOf { it.length() }, ConvertRates.location(path), Container.FOLDER, pages)
    }

    /** A page named [name] of [size] bytes, lossy when its format is among those the book's sampled pages say are ([lossy]). */
    private fun pagePlan(name: String, size: Long, lossy: Set<ImageKind>): PagePlan {
        val format = ConvertEstimate.formatOf(name)
        return PagePlan(format, size, format in lossy)
    }

    /** The first bytes of [input] that [ConvertEstimate.lossy] reads. */
    private fun head(input: InputStream): ByteArray {
        val buf = ByteArray(ConvertEstimate.HEAD_BYTES)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }

    /** The seconds rebuilding each of [paths] as [how] takes ([ConvertEstimate]), worked out beside the queue, listing while [alive]. */
    fun forecast(paths: List<String>, how: Rebuild, alive: () -> Boolean = { true }): CompletableFuture<List<Double>> = forecast(plans(paths, how, alive), how)

    /** What is known of the books at [paths] for [how] ([planBooks]), read beside the queue while [alive]. */
    fun plans(paths: List<String>, how: Rebuild, alive: () -> Boolean = { true }): CompletableFuture<List<BookPlan>> =
        CompletableFuture.supplyAsync({ planBooks(paths, how, alive) }, AppDispatchers.io.asExecutor())

    /** The seconds rebuilding each of [plans] as [how] takes, the new files of books on the shares [writeBack] names going back there. */
    fun forecast(plans: CompletableFuture<List<BookPlan>>, how: Rebuild, writeBack: Set<String> = emptySet()): CompletableFuture<List<Double>> =
        plans.thenApplyAsync({ ConvertEstimate(ConvertRates.get(app)).forecast(how.op, goingBack(it, writeBack)) }, AppDispatchers.io.asExecutor())

    /** The seconds packing each of [folders] takes, [compacted] or not, worked out beside the queue, listing while [alive]. */
    fun forecastPack(folders: List<String>, compacted: Boolean, alive: () -> Boolean = { true }): CompletableFuture<List<Double>> =
        CompletableFuture.supplyAsync({ ConvertEstimate(ConvertRates.get(app)).forecast(packOp(compacted), planFolders(folders, compacted, alive)) }, AppDispatchers.io.asExecutor())

    /** Tells [p] the plan [forecast] gives, else the one [make] works out now, and returns it; null, telling nothing, when neither can. */
    private fun plan(p: FileWork.Progress, forecast: Future<List<Double>>?, make: () -> List<Double>): List<Double>? =
        (forecast?.let { runCatching { it.get() }.getOrNull() } ?: runCatching(make).getOrNull())?.also(p::plan)

    /** [plans], those of books on the shares [writeBack] names with their new files going back there. */
    private fun goingBack(plans: List<BookPlan>, writeBack: Set<String>): List<BookPlan> = plans.map { it.copy(back = WorkRates.shareId(it.location) in writeBack) }

    /** [rebuild] compacting books, or with [compatible] making them compatible. */
    fun rebuild(
        paths: List<String>,
        compatible: Boolean,
        inPlace: Boolean,
        skipHidden: Boolean,
        chosen: Future<List<Result<Node?>>>,
        p: FileWork.Progress,
        embed: Embed? = null
    ): FileWork.Outcome = rebuild(paths, if (compatible) Rebuild.COMPATIBLE else Rebuild.COMPACT, inPlace, skipHidden, chosen, p, embed = embed)

    /**
     * Rebuilds the books at [paths] one at a time ([Compactor]) as [how] says; one on a share is
     * fetched whole first, and its new file written back there when its share's id is in
     * [writeBack], else put into the device's Output location, the book on the share staying.
     * Goes on past one that fails; one no longer what was [chosen] ([look]) is left alone, as
     * is one whose mark says it had this done already ([OutputMarks]) unless pages are left
     * out. Everything kept for each book follows its new file, which takes the book's place
     * when [inPlace]; [skipHidden] leaves its hidden pages out; [embed] embeds metadata. Tells the seconds each book
     * is expected to take as [forecast] says (worked out now without one), and learns this
     * device's speeds from each book it works through ([ConvertRates]). A share that stops
     * answering ends its books' turn. A new file that cannot be written back is kept in the
     * Output location, the book's data staying with the book.
     */
    fun rebuild(
        paths: List<String>,
        how: Rebuild,
        inPlace: Boolean,
        skipHidden: Boolean,
        chosen: Future<List<Result<Node?>>>,
        p: FileWork.Progress,
        forecast: Future<List<Double>>? = null,
        embed: Embed? = null,
        writeBack: Set<String> = emptySet()
    ): FileWork.Outcome = rebuildAll(paths, how, inPlace, skipHidden, chosen, p, forecast, embed, writeBack, null)

    /** [rebuild]; Upscale runs with [upscaling], which told its plan. */
    private fun rebuildAll(
        paths: List<String>,
        how: Rebuild,
        inPlace: Boolean,
        skipHidden: Boolean,
        chosen: Future<List<Result<Node?>>>,
        p: FileWork.Progress,
        forecast: Future<List<Double>>? = null,
        embed: Embed? = null,
        writeBack: Set<String> = emptySet(),
        upscaling: Upscaling? = null
    ): FileWork.Outcome {
        require((how == Rebuild.UPSCALE) == (upscaling != null)) { "Upscale runs with its models" }
        // Repacking copies every file as it is: no page is made anew.
        val pages = if (how == Rebuild.REPACK || upscaling != null) null
        else pageWork() ?: return FileWork.Outcome.Failed(IOException("JPEG XL is not available"), 0, paths.size)
        val rates = ConvertRates.get(app)
        val planned = if (upscaling != null) null else plan(p, forecast) { ConvertEstimate(rates).forecast(how.op, goingBack(planBooks(paths, how, alive = { p.alive }), writeBack)) }
        recover(paths.mapNotNullTo(HashSet()) { Remotes.idOf(it) })
        val seen = settled(chosen)
        // One operation at a time: whatever is there was left by one that ended early.
        val scratch = File(app.cacheDir, SCRATCH).apply { deleteRecursively(); mkdirs() }
        val rebuilder = Rebuilder(how, inPlace, skipHidden, embed, writeBack, p, pages, rates, scratch, upscaling)
        val down = Down()
        var done = 0
        var unchanged = 0
        var nested = 0
        var already = 0
        var saved = 0L
        var last: String? = null
        val gone = ArrayList<String>()
        val reencoded = LinkedHashMap<String, List<String>>()
        val failedPages = LinkedHashMap<String, List<String>>()
        val infoKept = ArrayList<String>()
        val onDevice = ArrayList<String>()
        var instead = 0
        val originalsKept = ArrayList<String>()
        val broken = LinkedHashMap<String, List<String>>()
        val stopped = ArrayList<Exception>()
        var failure: Exception? = null
        fun summary() = FileWork.Summary(
            saved, unchanged, reencoded, failedPages, nested, already = already, infoKept = infoKept,
            onDevice = rebuilder.place?.takeIf { onDevice.isNotEmpty() }?.let { FileWork.OnDevice(it.dir.absolutePath, onDevice, instead, it.fellBack) },
            originalsKept = originalsKept, broken = broken, stopped = stopped
        )
        try {
            for ((i, path) in paths.withIndex()) {
                if (!p.alive) return FileWork.Outcome.Canceled(done, paths.size, gone, summary())
                if (down.blocks(path)) continue
                val name = File(path).name
                if (paths.size > 1) p.item(name, i, paths.size)
                changed(path, seen?.getOrNull(i))?.let {
                    if (failure == null) failure = it
                    continue
                }
                // The reader would go on saving progress for its old file. Upscaling takes hours: it waits for the reader at its end alone.
                if (upscaling == null && OpenBooks.isOpen(path)) {
                    if (failure == null) failure = ChangeRefused(ChangeRefused.Why.IN_READER)
                    continue
                }
                // Only on the device: a share's book is never upscaled.
                if (upscaling != null && Remotes.isRemote(path)) {
                    if (failure == null) failure = ChangeRefused(ChangeRefused.Why.READ_ONLY)
                    continue
                }
                try {
                    val made = if (Remotes.isRemote(path)) rebuilder.onShare(path, planned?.getOrNull(i)) else rebuilder.onDevice(path)
                    when (val result = made?.result) {
                        null -> {
                            unchanged++
                            already++
                        }
                        is Compactor.Result.Unchanged -> {
                            unchanged++
                            if (result.why == Compactor.Why.NESTED) nested++
                            if (result.failed.isNotEmpty()) failedPages[name] = result.failed
                            if (result.broken.isNotEmpty()) broken[name] = result.broken
                        }
                        is Compactor.Result.Rebuilt -> {
                            val new = made.path ?: result.file.absolutePath
                            val newName = File(new).name
                            done++
                            saved += result.before - result.after
                            last = new
                            made.gone?.let { gone += it }
                            if (Remotes.isRemote(path) && !Remotes.isRemote(new)) onDevice += new
                            if (made.originalKept) originalsKept += name
                            if (result.reencoded.isNotEmpty()) reencoded[newName] = result.reencoded
                            if (result.failed.isNotEmpty()) failedPages[newName] = result.failed
                            if (result.broken.isNotEmpty()) broken[newName] = result.broken
                            if (result.infoKept) infoKept += newName
                        }
                    }
                } catch (e: CancellationException) {
                    return FileWork.Outcome.Canceled(done, paths.size, gone, summary())
                } catch (e: NotWrittenBack) {
                    if (failure == null) failure = e.why
                    onDevice += e.kept
                    instead++
                    down.heard(e.why, path)
                } catch (e: Compactor.Stop) {
                    if (failure == null) failure = e.why
                    if (e.why is UpscaleStopped) stopped += e.why
                } catch (e: Exception) {
                    if (failure == null) failure = e
                    down.heard(e, path)
                } catch (e: OutOfMemoryError) {
                    if (failure == null) failure = IOException("Out of memory", e)
                }
            }
        } finally {
            scratch.deleteRecursively()
            ConvertRates.save(app)
        }
        return failure?.let { FileWork.Outcome.Failed(it, done + unchanged, paths.size, gone, summary()) }
            ?: FileWork.Outcome.Done(last, gone = gone, count = done, summary = summary())
    }

    /** What rebuilding one book came to: its new file at [path], where that is not where the compactor put it; [gone], the book's own file when that went; [originalKept] when it should have and did not. */
    private class Made(val result: Compactor.Result, val path: String? = null, val gone: String? = null, val originalKept: Boolean = false)

    /** The new file of a book on a share could not be written back, because of [why], and is [kept] on the device; the book and its data stay as they were. */
    private class NotWrittenBack(val kept: String, val why: Exception) : IOException(why)

    /**
     * What sets an Upscale run apart from the other rebuilds: its models ([upscale]), which one
     * page at a time goes through; the pages it keeps until their book is in place; how long
     * they take, foretold and learned ([UpscaleEstimate]); and, as a
     * book takes hours, what may have happened to it and its folder by the time it does.
     */
    private inner class Upscaling(
        private val upscale: Upscale, private val codec: JxlCodec, private val inPlace: Boolean, private val skipHidden: Boolean, private val p: FileWork.Progress,
        private val kept: UpscaleJournal.Job?
    ) : AutoCloseable {
        private val ai = upscaler(app)
        private val finished = UpscaledPages(UpscaledPages.dirIn(app.cacheDir), space::free)

        /** The work on the current book: its path, its pages, and the book as it was when they began. */
        private var path = ""
        private var work: UpscaleWork? = null
        private var was: Node? = null

        /** What is known of the books, by path. */
        private val books = HashMap<String, UpscaleBook>().apply { for (b in upscale.books) put(b.path, b) }

        /** How many times larger than the book its new pages may come out: the models' scale, as pixels grow by its square and take about that much less each (assumed). */
        var growth = Compactor.GROWTH
            private set

        /** Bytes of the current book's pages finished before. */
        var ready = 0L
            private set

        /** How long each file of the current book takes beside the others: its pages as foretold, those finished before next to nothing. */
        var weigh: (ArchiveEntry) -> Double = { UpscaleEstimate.GLANCE }
            private set

        /**
         * Tells the seconds each of the books at [paths], then of the folders at [folders], is
         * expected to take, reading the pages of those not read yet for [UPSCALE_PLAN_MS] at
         * most. Nothing when it cannot be told; throws [CancellationException] once canceled.
         */
        fun plan(paths: List<String>, folders: List<String>) {
            val start = System.nanoTime()
            try {
                // A book on a share has no turn.
                val here = paths.filterNot(Remotes::isRemote)
                for (book in upscales.look(here.filter { it !in books }, folders.filter { it !in books })) books[book.path] = book
                val all = (here + folders).map(books::getValue).map { book ->
                    (if (System.nanoTime() - start > UPSCALE_PLAN_MS * 1_000_000) book else upscales.read(book) { p.alive }).also { books[book.path] = it }
                }
                val seconds = upscales.forecast(all, all.map { upscale.chains[it.path] ?: UpscaleChain(emptyList()) }, upscale.quality, upscale.effort, skipHidden).seconds
                val byPath = all.indices.associate { all[it].path to seconds[it] }
                p.plan((paths + folders).map { byPath[it] ?: 0.0 })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Each book's own turn tells what is wrong with it.
            }
        }

        /** Starts on the book, or the folder of loose images, at [path], its new file going into [dir]: what makes its pages. */
        fun begin(path: String, dir: File): (ByteArray) -> PageWork.Made? {
            val name = File(path).name
            fun stop(why: UpscaleStopped.Why): Nothing = throw Compactor.Stop(UpscaleStopped(why, name))
            val chain = upscale.chains[path] ?: stop(UpscaleStopped.Why.MODEL_MISSING)
            if (!chain.enlarges) stop(UpscaleStopped.Why.NO_UPSCALER)
            this.path = path
            tryFile(dir, name)
            was = DeviceSpace.stat(path)
            growth = chain.scale
            val estimate = upscales.estimate(chain, upscale.quality, upscale.effort)
            val book = books[path]?.let { upscales.read(it) { p.alive } }
            val seconds = book?.pages.orEmpty().associate { it.path to estimate.of(it).seconds }
            val recipe = UpscaleWork.recipeOf(chain, upscale.quality, upscale.effort)
            ready = finished.bytes(book?.pagesTo(skipHidden).orEmpty().mapNotNullTo(HashSet()) { page -> page.content?.let { UpscaledPages.keyOf(it, recipe) } })
            weigh = { entry -> seconds[entry.path] ?: UpscaleEstimate.GLANCE }
            val work = UpscaleWork(
                ai, codec, finished, chain, upscale.quality, upscale.effort, { p.alive }, ::paused, downloading = { ModelDownloads.job(it) != null },
                made = { page, file, took ->
                    kept?.pageMade()
                    runCatching { Decoders.size(page) }.getOrNull()?.let { estimate.learn(it[0], it[1], page.size.toLong(), file.size.toLong(), took) }
                },
                book = name
            )
            this.work = work
            return work::make
        }

        private fun paused(why: FileWork.Pause?) {
            kept?.waits(why != null)
            p.paused(why)
        }

        /** The current book's new file, book [id], is about to be put at [target]. */
        fun placing(target: String, id: BookId) {
            kept?.placing(path, target, id)
        }

        /** Keeps the sides of [page], a page of the current book as read, for the seams of the new one ([Compactor.Request.sides]). */
        fun sides(page: ByteArray): () -> SpreadSeams.Sides? = work!!.sides(page)

        /** Learns how fast the files of a book in [container] are read and written; its pages teach by themselves ([UpscaleEstimate.learn]), and its whole time, waits and all, nothing. */
        fun meter(container: Container): Compactor.Meter {
            val meter = BookMeter(ConvertRates.get(app), ConvertOp.UPSCALE, WorkRates.DEVICE, container)
            return object : Compactor.Meter {
                override fun read(bytes: Long, seconds: Double) = meter.read(bytes, seconds)

                override fun written(bytes: Long, seconds: Double) = meter.written(bytes, seconds)
            }
        }

        /** The new file of the current book took its place, or it needs none: its pages are kept no longer, unless some are [broken] and asking again is to make those alone. */
        fun placed(broken: List<String>) {
            kept?.done(path)
            if (broken.isEmpty()) work?.let { finished.forget(it.keys) }
            ConvertRates.save(app)
        }

        /** Throws where the new file for [name] could not be made in [dir], told now, not hours later: tried with one named as it is while written ([Compactor.sweep]). */
        private fun tryFile(dir: File, name: String) {
            val probe = File(dir, ".$name.${System.nanoTime()}.part")
            try {
                probe.createNewFile()
            } catch (e: IOException) {
                throw if (dir.canWrite()) e else ChangeRefused(ChangeRefused.Why.READ_ONLY)
            } finally {
                probe.delete()
            }
        }

        /** Where [book] goes beside itself: `<name> (upscaled).cbz`, or the next free name. */
        fun beside(book: File): File {
            val dir = book.parentFile ?: throw IOException("No folder")
            return File(dir, FlatNames.suffixed(book.name, SUFFIX_UPSCALED) { File(dir, it).exists() })
        }

        /**
         * Runs [place], which puts the new file where [result] says, once the reader has [book]
         * closed, keeping it from opening meanwhile. In place it never goes over a book that
         * changed since its pages were read, nor where one went, nor anywhere over a file come since;
         * and where pages are broken ([Compactor.Result.Rebuilt.broken]) it goes beside the book,
         * which stays for another try.
         */
        fun place(book: File, result: Compactor.Result.Rebuilt, place: () -> Unit) =
            whenClosed({ OpenBooks.isOpen(book.path) }, { OpenBooks.unlessOpen(book.path, it) }) {
                val now = DeviceSpace.stat(book.path)
                if (inPlace && !same(was, now)) throw FileProblem(if (now == null) FileProblem.Kind.GONE else FileProblem.Kind.ALTERED, book.name)
                if (inPlace && result.broken.isNotEmpty()) {
                    result.removed = null
                    result.file = beside(book)
                } else if (result.file != book && result.file.exists()) result.file = beside(book)
                place()
            }

        /** Runs [place] through [claim], which keeps the reader from opening what it replaces and refuses while that [isOpen], once it is not. */
        fun whenClosed(isOpen: () -> Boolean, claim: (() -> Unit) -> Unit, place: () -> Unit) {
            // The models are done with: a wait for the reader holds none.
            ai.letGo()
            while (true) {
                if (isOpen()) paused(FileWork.Pause.BOOK_OPEN)
                // Asked outside the lock that closing the book takes.
                while (isOpen()) {
                    if (!p.alive) throw CancellationException("Canceled")
                    Thread.sleep(UpscaleWork.POLL_MS)
                }
                paused(null)
                var began = false
                try {
                    return claim {
                        began = true
                        place()
                    }
                } catch (e: ChangeRefused) {
                    // Opened again just then.
                    if (began) throw e
                }
            }
        }

        override fun close() = ai.close()
    }

    /** Rebuilds one book after another for one [rebuild]: on the device where it is, on a share through a copy fetched into [scratch] ([BookDelivery]). */
    private inner class Rebuilder(
        private val how: Rebuild,
        private val inPlace: Boolean,
        private val skipHidden: Boolean,
        private val embed: Embed?,
        private val writeBack: Set<String>,
        private val p: FileWork.Progress,
        private val pages: PageWork?,
        private val rates: WorkRates,
        private val scratch: File,
        private val upscaling: Upscaling? = null
    ) {
        // An upscaled page, its models and its encoder take hundreds of megabytes: one at a time.
        private val compactor = (if (upscaling != null) 1 else CompactWorkers.max()).let { workers ->
            Compactor(scratch, workers, CompactWorkers.limit(app, workers), CompactWorkers.threads, free = space::free, claim = space::claim)
        }

        private val convert: ((ByteArray) -> PageWork.Made?)? = when (how) {
            Rebuild.COMPACT -> pages!!::compact
            Rebuild.COMPATIBLE -> pages!!::compatible
            // Each book through its own models ([Upscaling.begin]).
            Rebuild.REPACK, Rebuild.UPSCALE -> null
        }

        /** The sides of the current book's pages, until the next: a share takes the new file after it is made. */
        private val sides = SidesFiles(File(scratch, SIDES))

        /** True when pages may be made anew: each still shows its picture. */
        private val remade = upscaling != null || pages != null

        /** Gives the new file of book [id], book [newId], what holds of the pictures its pages show still, with [facts] the book's too; only caches, so nothing fails for it. */
        private fun carryPictures(id: BookId, newId: BookId, result: Compactor.Result.Rebuilt, facts: Boolean) {
            if (remade && id != newId) runCatching { BookCaches.carryPictures(app, id, pageNames(listed), newId, result.pages.names, result.moves, facts) }
        }

        /** The files of the current book as its reader lists them, kept once the compactor opens it. */
        private var listed: List<ArchiveEntry> = emptyList()

        /** How far the current book on a share is. */
        private var journey = Journey(p, 0, 0.0, 1.0, 0.0)

        private val delivery = BookDelivery(app, prefs, object : BookDelivery.Hears {
            override val alive: Boolean get() = p.alive

            override fun report(back: Boolean, done: Long, total: Long) = if (back) journey.delivered(done, total) else journey.fetched(done, total)

            override fun stoppable(can: Boolean) = p.stoppable(can)
        })

        /** Where on the device new files of books on shares went; null when none did. */
        val place: OutputLocation.Place? get() = delivery.place

        /** The pages of book [id] to leave out. */
        private fun hiddenOf(id: BookId?): Set<Int> = if (skipHidden && id != null) library.hiddenPages(id) else emptySet()

        /** True when the mark in [file], book [id], says it had this done already and no page is to be left out; for Upscale, never done twice, either way. */
        private fun done(file: File, id: BookId?): Boolean = (upscaling != null || hiddenOf(id).isEmpty()) && how.doneIn(OutputMarks.verified(file, BookIds.xxh3))

        /** Rebuilds the book at [path] on the device; null when it had this done already. */
        fun onDevice(path: String): Made? {
            val book = File(path)
            val id = BookIds.find(book)
            if (done(book, id)) return null
            // Not opened meanwhile: the reader waits while the new file takes the book's place and its data follows.
            val placer = Compactor.Placer { result, part, swap ->
                fun put() {
                    val newId = BookIds.peek(part)
                    val target = result.file.absolutePath
                    val removed = result.removed != null
                    // Read while the book is still there.
                    val same = sameAs(part, result, id, newId)
                    // Kept on the device until the data has followed, should the app stop in between.
                    val handover = id?.takeIf { it != newId }
                        ?.let { handovers.add(Handovers.Entry(it, newId, path, target, removed, result.moves, result.pageCount, same, noAi = upscaling != null)) }
                    // What is embedded may tell another direction than the book's facts.
                    if (id != null) carryPictures(id, newId, result, facts = upscaling != null && embed == null)
                    upscaling?.placing(target, newId)
                    swap()
                    follow(path, id, newId, target, removed, result.moves, result.pageCount, same)
                    if (upscaling != null) library.setAiPicks(BookRef(newId, target), AiPicks.NONE)
                    if (remade) keepPages(newId, result)
                    handover?.let(handovers::remove)
                }
                if (upscaling != null) upscaling.place(book, result, ::put) else OpenBooks.unlessOpen(path, ::put)
            }
            val result = run(book, path, id, placer = placer, report = p::report)
            upscaling?.placed((result as? Compactor.Result.Rebuilt)?.broken.orEmpty())
            return Made(result, gone = (result as? Compactor.Result.Rebuilt)?.removed?.absolutePath)
        }

        /**
         * Rebuilds the book at [path] on a share, expected to take [seconds]; null when it had
         * this done already. Its new file is written back where the share is among [writeBack],
         * else put on the device, the book then staying as it is. Whether the share takes it is
         * known before anything is fetched.
         */
        fun onShare(path: String, seconds: Double?): Made? {
            val book = Remotes.file(path) as RemoteFile
            val back = Remotes.idOf(path) in writeBack
            val replaces = back && inPlace
            var id = BookIds.find(book)
            // A server sending files only whole tells neither ID nor mark before the book is here.
            if ((id != null || !skipHidden) && done(book, id)) return null
            val location = ConvertRates.location(path)
            if (back) delivery.check(path, book.length(), replaces)
            journey = journey(book, back, seconds)
            val fetching = System.nanoTime()
            // What a book is replaced by is made from the book as it is now, never from an earlier copy.
            val fetched = delivery.fetch(book, File(scratch, "fetched"), reuse = !replaces)
            if (fetched.bytes > 0) rates.fetched(location, fetched.bytes, secondsSince(fetching))
            if (id == null) id = BookIds.ofCopy(book, fetched.original.size, fetched.original.modified, fetched.file)
            if (done(fetched.file, id)) return null
            val folder = File(scratch, "made").apply { mkdirs() }
            val result = run(fetched.file, path, id, folder = folder) { done, total -> journey.converted(done, total) }
            if (result !is Compactor.Result.Rebuilt) return Made(result)
            fetched.file.delete()
            val made = result.file
            try {
                val placer = placer(path, made, result, id)
                if (!back) return Made(result, delivery.toDevice(made, path, how.suffix, placer).path)
                val uploading = System.nanoTime()
                val bytes = made.length()
                val placed = try {
                    delivery.toShare(made, path, fetched.original, replaces, how.suffix, placer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw notWrittenBack(made, path, e)
                }
                rates.uploaded(location, bytes, secondsSince(uploading))
                return Made(result, placed.path, path.takeIf { placed.removed }, originalKept = replaces && placed.path != path && !placed.removed)
            } finally {
                made.delete()
            }
        }

        /** What to throw when [made], from the book at [path], could not be written back because of [why]: [why] itself when the device could not take it either. */
        private fun notWrittenBack(made: File, path: String, why: Exception): Exception = try {
            NotWrittenBack(delivery.toDevice(made, path, how.suffix).path, why)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            why
        }

        /** Hands the data of book [id] at [path] to [made], its new file, as that takes its place on a share or the device. */
        private fun placer(path: String, made: File, result: Compactor.Result.Rebuilt, id: BookId): BookDelivery.Placer {
            val newId = BookIds.peek(made)
            val same = sameAs(made, result, id, newId)
            return BookDelivery.Placer { target, removes, put ->
                OpenBooks.unlessOpen(path) {
                    val handover = if (id == newId) null else handovers.add(Handovers.Entry(id, newId, path, target, removes, result.moves, result.pageCount, same))
                    val removed = try {
                        put()
                    } catch (e: Throwable) {
                        // With the share gone it may be in place all the same: told once the share is back ([recoverOn]).
                        if (handover != null) if (e is FileWork.NameTaken || delivery.settled) handovers.remove(handover) else handovers.release(handover)
                        throw e
                    }
                    try {
                        carryPictures(id, newId, result, facts = false)
                        follow(path, id, newId, target, removed, result.moves, result.pageCount, same)
                        if (remade) keepPages(newId, result)
                        handover?.let(handovers::remove)
                    } catch (e: Exception) {
                        // The new file is in place: its data follows at the next recovery.
                        handover?.let(handovers::release)
                    }
                    if (Remotes.isRemote(target)) remember(target, made)
                    removed
                }
            }
        }

        /** Remembers the Book ID of the new file at [target] on a share, as [made], the same file here, has it. */
        private fun remember(target: String, made: File) {
            val file = Remotes.file(target) as RemoteFile
            runCatching { file.fresh()?.let { BookIds.ofCopy(file, it.size, it.modified, made) } }
        }

        /** The pages of the current book, [id], that came out byte-identical in [new], ID [newId]. */
        private fun sameAs(new: File, result: Compactor.Result.Rebuilt, id: BookId?, newId: BookId): BookCaches.SamePages? =
            if (id != null && id != newId) runCatching { samePages(listed, new, result.moves, result.copied) }.getOrNull() else null

        /** Rebuilds [book], the book [id] at [path] or its copy here, into [folder] (its own when null), and learns how long it took. */
        private fun run(
            book: File,
            path: String,
            id: BookId?,
            folder: File? = null,
            placer: Compactor.Placer = Compactor.Placer { _, _, swap -> swap() },
            report: (Long, Long) -> Unit
        ): Compactor.Result {
            listed = emptyList()
            sides.clear()
            val container = Container.of(book.name, false)
            val meter = if (upscaling == null) BookMeter(rates, how.op, WorkRates.DEVICE, container) else null
            val bytes = book.length()
            val request = Compactor.Request(
                book, upscaling?.begin(path, book.parentFile ?: throw IOException("No folder")) ?: convert, inPlace && folder == null, how.suffix, hiddenOf(id), smallerOnly = how == Rebuild.COMPACT,
                cost = pages?.let { it::memoryFor } ?: { it.size.toLong() }, placer = placer, folder = folder,
                target = if (inPlace) null else upscaling?.beside(book),
                always = how == Rebuild.REPACK, madeOnly = upscaling != null, mustConvert = { upscaling != null || how == Rebuild.COMPATIBLE && PageWork.needsCompatible(it) }, marks = listOf(how.mark),
                meter = meter ?: upscaling!!.meter(container),
                embed = embed?.let { e ->
                    embedding(Remotes.file(path)) { names -> e.reviewed[path] ?: sources.book(path, id, names) }
                },
                carry = stamp(), growth = upscaling?.growth ?: Compactor.GROWTH, ready = upscaling?.ready ?: 0,
                weigh = upscaling?.weigh, convertShare = if (upscaling != null) UPSCALE_SHARE else Compactor.CONVERT_SHARE,
                sides = upscaling?.let { it::sides } ?: pages?.let { work -> { page -> sides.keep(work.sides(page)) } }
            )
            val open = {
                (ArchiveReader.open(book, NameCharset.forBook(id, prefs.charset)) ?: throw IOException("Not an archive: ${File(path).name}"))
                    .also { listed = it.entries }
            }
            val progress = object : Compactor.Progress {
                override val alive: Boolean get() = p.alive

                override fun report(done: Long, total: Long) = report.invoke(done, total)
            }
            val began = System.nanoTime()
            val result = compactor.run(request, open, progress)
            // A book holding archives was only listed.
            if (!(result is Compactor.Result.Unchanged && result.why == Compactor.Why.NESTED)) meter?.book(bytes, secondsSince(began))
            return result
        }

        /** The way of [book] on a share, going [back] or not, expected to take [seconds] in all. */
        private fun journey(book: RemoteFile, back: Boolean, seconds: Double?): Journey {
            val plan = BookPlan(book.length(), ConvertRates.location(book.path), Container.of(book.name, false), back = back)
            val (fetch, deliver) = ConvertEstimate(rates).travel(how.op, plan)
            // Never nothing: a book taken to be done already may convert after all.
            val work = ((seconds ?: 0.0) - fetch - deliver).coerceAtLeast((fetch + deliver) / 10)
            return Journey(p, plan.bytes, fetch, work, deliver)
        }

        private fun secondsSince(start: Long): Double = (System.nanoTime() - start) / 1e9
    }

    /** Tells [p] how far a book of [bytes] on a share is: its fetching, converting and delivering each count as the seconds they are expected to take. */
    private class Journey(private val p: FileWork.Progress, bytes: Long, private val fetch: Double, private val work: Double, private val deliver: Double) {
        private val total = bytes.coerceAtLeast(1)
        private val all = (fetch + work + deliver).takeIf { it > 0 } ?: 1.0
        private var told = 0L

        fun fetched(done: Long, of: Long) = report(0.0, fetch, done, of)

        fun converted(done: Long, of: Long) = report(fetch, work, done, of)

        fun delivered(done: Long, of: Long) = report(fetch + work, deliver, done, of)

        @Synchronized
        private fun report(before: Double, step: Double, done: Long, of: Long) {
            val part = if (of > 0) (done.toDouble() / of).coerceIn(0.0, 1.0) else 0.0
            told = maxOf(told, (total * ((before + step * part) / all).coerceIn(0.0, 1.0)).toLong())
            p.report(told, total)
        }
    }

    /**
     * Packs the folders of loose images [plans] name, on the device, one at a time: each
     * into a stored `.cbz` beside it of its images as they are, or with [compacted] made
     * smaller losslessly ([PageWork.compact]). Once the new file is written and checked, it
     * takes what was kept for the folder and its images ([Library.carryFolder]), and the
     * folder goes. Goes on past one that fails; one no longer what was [chosen] ([look]), or
     * holding more than images now, is left alone.
     */
    fun pack(plans: List<PackPlan>, compacted: Boolean, chosen: Future<List<Result<Node?>>>, p: FileWork.Progress, embed: Embed? = null): FileWork.Outcome =
        packAll(plans, compacted, chosen, p, embed, null)

    /**
     * [pack]; with [upscaling] the images are enlarged instead ([upscale]): the book of a folder
     * kept always says it is upscaled, a folder none of whose images is enlarged is left as it
     * is, and one open in the reader is waited for.
     */
    private fun packAll(plans: List<PackPlan>, compacted: Boolean, chosen: Future<List<Result<Node?>>>, p: FileWork.Progress, embed: Embed?, upscaling: Upscaling?): FileWork.Outcome {
        val pages = if (compacted) pageWork() ?: return FileWork.Outcome.Failed(IOException("JPEG XL is not available"), 0, plans.size) else null
        val rates = ConvertRates.get(app)
        val op = packOp(compacted)
        if (upscaling == null) plan(p, null) { ConvertEstimate(rates).forecast(op, planFolders(plans.map { it.folder }, compacted, alive = { p.alive })) }
        val seen = settled(chosen)
        val scratch = File(app.cacheDir, SCRATCH).apply { deleteRecursively(); mkdirs() }
        val sides = SidesFiles(File(scratch, SIDES))
        val workers = if (upscaling != null) 1 else CompactWorkers.max()
        val compactor = Compactor(scratch, workers, CompactWorkers.limit(app, workers), CompactWorkers.threads, free = space::free, claim = space::claim)
        // Pages kept as they are stream from where they are, never read whole.
        val convert: ((ByteArray) -> PageWork.Made?)? = pages?.let { it::compact }
        val cost: (ByteArray) -> Long = pages?.let { it::memoryFor } ?: { it.size.toLong() }
        val progress = object : Compactor.Progress {
            override val alive: Boolean get() = p.alive

            override fun report(done: Long, total: Long) = p.report(done, total)
        }
        var done = 0
        var unchanged = 0
        var saved = 0L
        var last: String? = null
        val gone = ArrayList<String>()
        val failedPages = LinkedHashMap<String, List<String>>()
        val keptBoth = ArrayList<String>()
        val infoKept = ArrayList<String>()
        val broken = LinkedHashMap<String, List<String>>()
        val stopped = ArrayList<Exception>()
        var failure: Exception? = null
        fun summary() = FileWork.Summary(saved, unchanged, failed = failedPages, keptBoth = keptBoth, infoKept = infoKept, broken = broken, stopped = stopped)
        try {
            for ((i, plan) in plans.withIndex()) {
                if (!p.alive) return FileWork.Outcome.Canceled(done, plans.size, gone, summary())
                val dir = File(plan.folder)
                if (plans.size > 1) p.item(dir.name, i, plans.size)
                sides.clear()
                changed(plan.folder, seen?.getOrNull(i))?.let {
                    if (failure == null) failure = it
                    continue
                }
                try {
                    val contents = PackFolders.of(dir)
                    // Unusual files not asked about are never packed or deleted.
                    if (contents.why != null || !plan.keepFolder && !plan.unusual.containsAll(contents.unusual.map { it.name })) throw FileProblem(FileProblem.Kind.ALTERED, dir.name)
                    val files = contents.packed(dir, plan.unusualToo)
                    // What the folder may lose of its unusual files: only those there now.
                    val unusualFiles = contents.unusualFiles().toHashSet()
                    val images = contents.images.toHashSet()
                    val stats = files.map { it.length() to it.lastModified() }
                    // Found as for any book: an image never seen here may share what an identical copy keeps.
                    val ids = files.map { if (it in images) BookIds.find(it) else null }
                    val parent = dir.parentFile ?: throw IOException("No folder")
                    // `<name> (upscaled).cbz` where the folder stays; null for the name planned.
                    val beside: (() -> File)? = if (upscaling != null && plan.keepFolder) ({ upscaling.beside(File(parent, "${dir.name}.cbz")) }) else null
                    val (target, replace) = beside?.let { it() to false } ?: packTarget(plan, parent)
                    var removed = false
                    // Also one with broken images: it stays for another try.
                    var keep = plan.keepFolder
                    val placer = Compactor.Placer { result, part, swap ->
                        keep = keep || result.broken.isNotEmpty()
                        // Images with copies elsewhere keep their favorites and bookmarks there.
                        val shared = BookIds.elsewhere(ids.filterNotNull().toSet(), plan.folder).keys
                        fun put() {
                            // Images took hours: a folder goes only as it was read.
                            if (upscaling != null && !keep && !holds(dir, files, stats, plan.unusualToo)) throw FileProblem(FileProblem.Kind.ALTERED, dir.name)
                            OpenBooks.unlessOpen(target.absolutePath) {
                                val newId = BookIds.peek(part)
                                // Over only the file the user chose to replace; never over one put there since.
                                if (replace) DeviceSpace.stat(target.absolutePath)?.let { if (!same(plan.over, it)) throw FileProblem(FileProblem.Kind.ALTERED, target.name) }
                                upscaling?.placing(result.file.absolutePath, newId)
                                try {
                                    swap()
                                } catch (e: FileAlreadyExistsException) {
                                    throw FileProblem(FileProblem.Kind.ALTERED, target.name)
                                }
                                if (replace) BookCaches.deleted(app, library, target.absolutePath)
                                val folderPages = Compactor.pagesOf(files.map { PackFolders.pathIn(dir, it) to it.length() })
                                val byPage = arrayOfNulls<BookRef>(result.pageCount)
                                folderPages.forEachIndexed { k, at ->
                                    val ref = ids[at]?.let { BookRef(it, files[at].absolutePath) }
                                    result.moves.getOrNull(k)?.takeIf { it in byPage.indices }?.let { byPage[it] = ref }
                                }
                                val book = BookRef(newId, result.file.absolutePath)
                                library.carryFolder(plan.folder, byPage.toList(), book, result.pageCount, shared, keep = keep)
                                if (upscaling != null) library.setAiPicks(book, AiPicks.NONE)
                                if (upscaling != null || pages != null) keepPages(newId, result)
                            }
                        }
                        // Neither an image nor the file replaced open meanwhile: the reader waits.
                        if (upscaling == null) OpenBooks.unlessOpenIn(plan.folder, ::put)
                        else upscaling.whenClosed({ OpenBooks.isOpenIn(plan.folder) }, { OpenBooks.unlessOpenIn(plan.folder, it) }, ::put)
                        // Past the reader's wait: the folder holds nothing the library still needs.
                        if (!keep) removed = removeFolder(dir, files, stats, contents.unusual.toSet(), unusualFiles)
                    }
                    val meter = if (upscaling == null) BookMeter(rates, op, ConvertRates.location(plan.folder), Container.FOLDER) else null
                    val request = Compactor.Request(
                        dir, upscaling?.begin(plan.folder, parent) ?: convert, inPlace = false, suffix = "", cost = cost, placer = placer, target = target, replace = replace,
                        always = upscaling == null, mustConvert = { upscaling != null }, dotFolders = plan.unusualToo, keepBoth = { beside?.invoke() ?: keepBoth(it) },
                        // Compacted as Compact would: not offered Compact again.
                        marks = listOfNotNull(OutputMarks.Operation.PACK, OutputMarks.Operation.COMPACT.takeIf { compacted }, OutputMarks.Operation.UPSCALE.takeIf { upscaling != null }),
                        meter = meter ?: upscaling!!.meter(Container.FOLDER), growth = upscaling?.growth ?: Compactor.GROWTH, ready = upscaling?.ready ?: 0,
                        weigh = upscaling?.weigh, convertShare = if (upscaling != null) UPSCALE_SHARE else Compactor.CONVERT_SHARE,
                        embed = embed?.let { e ->
                            embedding(null) { e.reviewed[plan.folder] ?: sources.folder(plan.folder) }
                        },
                        carry = stamp(), sides = upscaling?.let { it::sides } ?: pages?.let { work -> { page -> sides.keep(work.sides(page)) } }
                    )
                    val began = System.nanoTime()
                    val result = when (val made = compactor.run(request, { FolderReader(files, dir) }, progress)) {
                        is Compactor.Result.Rebuilt -> made
                        is Compactor.Result.Unchanged -> {
                            if (upscaling == null) throw IOException("Not packed: ${dir.name}")
                            unchanged++
                            if (made.failed.isNotEmpty()) failedPages[dir.name] = made.failed
                            if (made.broken.isNotEmpty()) broken[dir.name] = made.broken
                            continue
                        }
                    }
                    upscaling?.placed(result.broken)
                    meter?.book(stats.sumOf { it.first }, (System.nanoTime() - began) / 1e9)
                    if (upscaling == null && result.file.name != plan.name) keptBoth += result.file.name
                    done++
                    saved += result.before - result.after
                    last = result.file.absolutePath
                    if (result.failed.isNotEmpty()) failedPages[result.file.name] = result.failed
                    if (result.broken.isNotEmpty()) broken[result.file.name] = result.broken
                    if (result.infoKept) infoKept += result.file.name
                    if (removed) {
                        forget(plan.folder)
                        gone += plan.folder
                    } else if (!keep && failure == null) {
                        failure = IOException("Could not remove ${dir.name}")
                    }
                } catch (e: CancellationException) {
                    return FileWork.Outcome.Canceled(done, plans.size, gone, summary())
                } catch (e: Compactor.Stop) {
                    if (failure == null) failure = e.why
                    if (e.why is UpscaleStopped) stopped += e.why
                } catch (e: Exception) {
                    if (failure == null) failure = e
                } catch (e: OutOfMemoryError) {
                    if (failure == null) failure = IOException("Out of memory", e)
                }
            }
        } finally {
            scratch.deleteRecursively()
            ConvertRates.save(app)
        }
        return failure?.let { FileWork.Outcome.Failed(it, done + unchanged, plans.size, gone, summary()) }
            ?: FileWork.Outcome.Done(last, gone = gone, count = done, summary = summary())
    }

    /** Keeps what is known of the pages of new book [id] from making them ([result]), its hidden ones as the library has them now: only caches, so nothing fails for them. */
    private fun keepPages(id: BookId, result: Compactor.Result.Rebuilt) {
        runCatching { BookCaches.keep(app, id, result.pages, library.hiddenPages(id), prefs.hideScannerTags) }
    }

    /** True when folder [dir] holds what is packed of it still, and nothing more to pack: [files], each as it was ([stats], size and time). */
    private fun holds(dir: File, files: List<File>, stats: List<Pair<Long, Long>>, unusualToo: Boolean): Boolean =
        PackFolders.of(dir).let { it.why == null && it.packed(dir, unusualToo) == files } && files.indices.all { files[it].length() to files[it].lastModified() == stats[it] }

    /**
     * "Convert › Embed metadata": embeds in place, one at a time, what [reviewed] says for each
     * ZIP book on the device at its path ([InPlaceEmbed]): its pages untouched, its tail written
     * anew. Goes on past one that fails; one no longer what was [chosen] ([look]), open in the
     * reader, on a share or served by another app is left alone. Everything kept for each book
     * follows its new Book ID, its own charset and the caches of every page too. A book whose
     * ComicInfo.xml cannot be read is left as it is and named ([FileWork.Summary.infoKept]).
     */
    fun embedInPlace(paths: List<String>, reviewed: Map<String, BookMetadata>, chosen: Future<List<Result<Node?>>>, p: FileWork.Progress): FileWork.Outcome {
        recover()
        val seen = settled(chosen)
        val embedder = InPlaceEmbed(File(app.filesDir, EMBED_JOURNALS), step = embedSteps)
        var done = 0
        var unchanged = 0
        var last: String? = null
        val infoKept = ArrayList<String>()
        var failure: Exception? = null
        fun summary() = FileWork.Summary(0, unchanged, infoKept = infoKept)
        for ((i, path) in paths.withIndex()) {
            if (!p.alive) return FileWork.Outcome.Canceled(done, paths.size, summary = summary())
            val book = File(path)
            if (paths.size > 1) p.item(book.name, i, paths.size)
            // Only files on the device: a share's or another app's are never written in place.
            if (Remotes.isRemote(path)) {
                if (failure == null) failure = ChangeRefused(ChangeRefused.Why.READ_ONLY)
                continue
            }
            changed(path, seen?.getOrNull(i))?.let {
                if (failure == null) failure = it
                continue
            }
            if (OpenBooks.isOpen(path)) {
                if (failure == null) failure = ChangeRefused(ChangeRefused.Why.IN_READER)
                continue
            }
            if (!book.canWrite()) {
                if (failure == null) failure = ChangeRefused(ChangeRefused.Why.READ_ONLY)
                continue
            }
            try {
                val id = BookIds.find(book)
                val plan = (ArchiveReader.open(book, NameCharset.forBook(book, prefs.charset)) ?: throw InPlaceEmbed.Refused(InPlaceEmbed.Why.NOT_ZIP, book.name)).use { reader ->
                    embedder.plan(book, reader, embedding(book) { names -> reviewed[path] ?: sources.book(path, id, names) })
                }
                // Every page stays byte for byte, under its name and in its place.
                val count = plan.pages.size
                val moves = IntArray(count) { it }
                val same = if (count > 0) BookCaches.SamePages(moves.copyOf(), plan.pages, plan.pages) else null
                OpenBooks.unlessOpen(path) {
                    val newId = embedder.newId(plan)
                    // Kept on the device until the data has followed, should the app stop in between.
                    val handover = id?.takeIf { it != newId }?.let { handovers.add(Handovers.Entry(it, newId, path, path, false, moves, count, same, namesKept = true)) }
                    embedder.write(plan)
                    follow(path, id, newId, path, false, moves, count, same, namesKept = true)
                    handover?.let(handovers::remove)
                }
                done++
                last = path
            } catch (e: InPlaceEmbed.Refused) {
                if (e.why == InPlaceEmbed.Why.INFO_KEPT) {
                    unchanged++
                    infoKept += book.name
                } else if (failure == null) {
                    failure = e
                }
            } catch (e: CancellationException) {
                return FileWork.Outcome.Canceled(done, paths.size, summary = summary())
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        return failure?.let { FileWork.Outcome.Failed(it, done + unchanged, paths.size, summary = summary()) }
            ?: FileWork.Outcome.Done(last, count = done, summary = summary())
    }

    /**
     * "Embed metadata" written by this app today, embedding what [metadata] gives for a book's
     * page names, and the seam verdicts stored for [book] ([knownSeams]).
     */
    private fun embedding(book: File?, metadata: (List<String>) -> BookMetadata) =
        stamp().let { s ->
            Compactor.Embedding(s.tool, s.written, seams = { names -> book?.let { knownSeams(it, names) }.orEmpty() }, metadata = metadata)
        }

    /** This app and version, and today: who writes an Emanata element now. */
    private fun stamp() = Compactor.Stamp("Emanata " + BuildConfig.VERSION_NAME, LocalDate.now().toString())

    /**
     * The seam verdicts stored for [book] whose pages are [names] (book order, hidden ones
     * included), between each page and the next, both directions checked; none when they were
     * stored for another page list, as while some pages are hidden. Blocking.
     */
    private fun knownSeams(book: File, names: List<String>): List<EmanataData.Seam> {
        val found = runCatching { PageSeams(PageSeams.dirIn(app.cacheDir)).read(PreviewStore.bookId(book), names) }.getOrNull() ?: return emptyList()
        val ltr = found.of(rightToLeft = false)
        val rtl = found.of(rightToLeft = true)
        return (0 until names.size - 1).mapNotNull { i ->
            val l = ltr.getOrNull(i) ?: return@mapNotNull null
            val r = rtl.getOrNull(i) ?: return@mapNotNull null
            EmanataData.Seam(names[i], names[i + 1], l, r)
        }
    }

    /**
     * Where [plan]'s new file goes in [parent], and whether over the file there: as planned,
     * unless that name was taken since, or what is there is no longer what the user chose
     * to replace; then beside it under a free name ("Keep both").
     */
    private fun packTarget(plan: PackPlan, parent: File): Pair<File, Boolean> {
        val there = File(parent, plan.name)
        val now = DeviceSpace.stat(there.absolutePath) ?: return there to false
        if (plan.replace && !now.isDirectory && same(plan.over, now)) return there to true
        return keepBoth(there) to false
    }

    /** A free name beside [taken] for a new file whose name is taken ("Keep both"). */
    private fun keepBoth(taken: File): File {
        val parent = taken.parentFile ?: throw IOException("No folder")
        return File(parent, Transfer.keepBothName(taken.name, false) { File(parent, it).exists() })
    }

    /**
     * Removes folder [dir] once packed: its [files] packed, each still as it was ([stats],
     * size and time), its litter (junk files, junk folders whole) and the [unusual] files and
     * dot-folders asked about, a dot-folder with only the files it held when the work began
     * ([unusualFiles]), then the folder itself. False, and nothing removed, when a packed
     * file changed or anything else is in it now; false, the folder left, when a file in it
     * could not be deleted.
     */
    private fun removeFolder(dir: File, files: List<File>, stats: List<Pair<Long, Long>>, unusual: Set<File>, unusualFiles: Set<File>): Boolean {
        if (files.indices.any { files[it].length() != stats[it].first || files[it].lastModified() != stats[it].second }) return false
        val children = dir.listFiles() ?: return false
        val packed = files.toHashSet()
        val litter = children.filter { it !in packed }
        if (litter.any { it !in unusual && if (it.isFile) !PackFolders.isJunk(it.name) else !PackFolders.isJunkFolder(it.name) }) return false
        val dotFolders = litter.filter { it in unusual && it.isDirectory }.toHashSet()
        fun known(f: File) = f.isDirectory || f in packed || f in unusualFiles
        if (dotFolders.any { d -> !d.walkTopDown().all(::known) }) return false
        for (f in files) if (!f.delete() && f.exists()) return false
        for (f in litter) {
            if (f !in dotFolders) {
                if (!f.deleteRecursively() && f.exists()) return false
                continue
            }
            // Files first, then each folder once empty; one come since stays, and the folder with it.
            for (x in f.walkBottomUp()) if (!known(x) || (!x.delete() && x.exists())) return false
        }
        return dir.delete()
    }

    /**
     * Hands the data of books whose new file took their place, the app stopping before
     * their data followed it, to those files; each once. New files on a share not among
     * [shares] are left for later, asking the network nothing. Run by a job itself, or before any.
     */
    fun recover(shares: Set<String> = emptySet()) = synchronized(RECOVERY) {
        // Writes in place first: a book put back as it was keeps its old Book ID, so its data stays.
        // One still waiting to be put back keeps its data, and its handover, until it is.
        val waiting = InPlaceEmbed.recover(File(app.filesDir, EMBED_JOURNALS))
        for (e in handovers.entries()) {
            if (e.target in waiting) continue
            val share = Remotes.idOf(e.target)
            if (share == null || share in shares) handOver(e)
        }
    }

    /** [recover] for new files on share [id] alone, now that it answers; what a job is placing now is left to it. */
    fun recoverOn(id: String) {
        if (!handovers.any()) return
        synchronized(RECOVERY) {
            for (e in handovers.entries()) if (Remotes.idOf(e.target) == id && !handovers.busy(e)) handOver(e)
        }
    }

    /** [recover] for the new file at [path] on a share alone, before the reader opens it; asks the share nothing when no data waits for it. Blocking. */
    fun recoverAt(path: String) {
        fun waits(e: Handovers.Entry) = e.target == path && !handovers.busy(e)
        if (!Remotes.isRemote(path) || !handovers.any() || handovers.entries().none(::waits)) return
        synchronized(RECOVERY) { handovers.entries().filter(::waits).forEach(::handOver) }
    }

    /**
     * Hands the data [e] tells of to its new file when that is in place, joined to what is kept
     * for that by now, then forgets [e]; keeps [e] while its share does not tell.
     */
    private fun handOver(e: Handovers.Entry) {
        val placed = if (Remotes.isRemote(e.target)) placedOnShare(e) ?: return
        else File(e.target).isFile && runCatching { BookIds.peek(File(e.target)) }.getOrNull() == e.new
        if (placed) {
            // On a share the book goes last: the app may have stopped before it did.
            val removed = e.removed && !(Remotes.isRemote(e.book) && (isThere(e.book) ?: return))
            if (library.mayHaveData(e.old)) follow(e.book, e.old, e.new, e.target, removed, e.moves, e.pageCount, e.same, e.namesKept, merge = library.mayHaveData(e.new))
            else followCaches(e.book, e.old, e.new, e.target, removed, e.moves, e.same)
            if (e.noAi) library.setAiPicks(BookRef(e.new, e.target), AiPicks.NONE)
        }
        handovers.remove(e)
    }

    /**
     * True when the new file of [item] is in place, the app having stopped before the run was told
     * so; it is then read without AI, as the run would have seen to. Its data follows by [recover].
     */
    fun upscaledAt(item: UpscaleJournal.Item): Boolean {
        val placed = item.placed ?: return false
        val file = File(placed.target)
        if (!file.isFile || runCatching { BookIds.peek(file) }.getOrNull() != placed.id) return false
        if (library.aiPicks(placed.id) == null) library.setAiPicks(BookRef(placed.id, placed.target), AiPicks.NONE)
        return true
    }

    /** Whether anything is at [path]; null when its share does not tell. */
    private fun isThere(path: String): Boolean? = try {
        FileSpaces.of(path).stat(path) != null
    } catch (e: IOException) {
        null
    }

    /** Whether the new file [e] tells of is in place on its share, what its upload left there put right first; null when the share does not tell. */
    private fun placedOnShare(e: Handovers.Entry): Boolean? = try {
        val journal = ShareUpload.journalIn(app)
        ShareUpload.recover(journal, FileSpaces.of(e.target), Transfer.parentOf(e.target))
        if (journal.entries().any { it.target == e.target }) {
            null
        } else {
            val file = Remotes.file(e.target) as RemoteFile
            file.fresh() != null && BookIds.peek(file) == e.new
        }
    } catch (x: IOException) {
        null
    }

    /**
     * Hands everything kept for the book at [path] (Book ID [old]) to its rebuilt file at
     * [target] (Book ID [new]): book page `i` is now page [moves]`[i]` of [pageCount], its own
     * charset dropped (the new file names its pages in UTF-8) unless [namesKept] (written in
     * place, its names as they were), and what is cached for its pages [same] finds identical
     * ([followCaches]). It replaces what is kept for the new file, or with [merge] joins it
     * ([Library.carryOver]). When the book's own file went ([removed]), picks waiting follow the new file.
     */
    private fun follow(path: String, old: BookId?, new: BookId, target: String, removed: Boolean, moves: IntArray, pageCount: Int, same: BookCaches.SamePages?, namesKept: Boolean = false, merge: Boolean = false) {
        val replaced = followCaches(path, old, new, target, removed, moves, same)
        if (replaced) BookIds.removed(path)
        val ref = BookRef(new, target)
        if (old != null && old != ref.id && !library.mayHaveData(old) && library.mayHaveData(new)) {
            // The same new file was made from this book before, and has its data.
            library.seen(ref)
        } else if (old != null && old != ref.id) {
            library.carryOver(old, ref, moves, pageCount, merge)
            if (!namesKept) library.setNameCharset(ref, null)
            if (replaced) LikenessStore(app).remove(listOf(old))
        } else {
            library.seen(ref)
        }
        if (removed) FileClipboard.edit { items -> items.map { if (it.path == path) it.copy(path = target) else it } }
    }

    /**
     * Hands what is cached for the pages of book [old] at [path] that [same] finds identical
     * in its rebuilt file at [target] (Book ID [new]) to that file, book page `i` as page
     * [moves]`[i]`. When the book's own file went ([removed]) or was replaced, they move and
     * the rest of what is cached for it goes, unless a copy elsewhere keeps it all; else they
     * are copied. True when the book's own file went or was replaced.
     */
    private fun followCaches(path: String, old: BookId?, new: BookId, target: String, removed: Boolean, moves: IntArray, same: BookCaches.SamePages?): Boolean {
        val replaced = removed || target == path
        val drop = replaced && old != null && BookIds.elsewhere(setOf(old), path).isEmpty()
        if (old != null && old != new && same != null) BookCaches.carry(app, old, new, moves, same, move = drop)
        if (drop) BookCaches.forget(app, old)
        return replaced
    }

    /** Picks [items] of a move's [clip] up again, as a new pick; a copy's are let go. Returns how many were picked up. */
    fun giveBack(clip: FileClipboard.Clip, items: List<FileClipboard.Item>): Int {
        if (!clip.move || items.isEmpty()) return 0
        FileClipboard.add(clip.copy(items = items, id = FileWork.nextOrder()))
        return items.size
    }

    /** Re-points everything kept for [old] and inside it to [new]: the library, the Locations and the picks waiting. */
    private fun followMove(old: String, new: String) {
        library.replacePath(old, new)
        prefs.followPath(old, new)
        FileClipboard.edit { items -> items.map { if (Transfer.isWithin(it.path, old)) it.copy(path = new + it.path.removePrefix(old)) else it } }
    }

    /**
     * Forgets everything kept for the deleted [path] and inside it, the picks' items too;
     * what is cached for the books there goes with them, unless a copy elsewhere keeps it ([BookCaches.deleted]).
     */
    private fun forget(path: String) {
        BookCaches.deleted(app, library, path)
        FileClipboard.edit { items -> items.filterNot { Transfer.isWithin(it.path, path) } }
    }

    private companion object {
        /** Packing's action, [compacted] or not. */
        fun packOp(compacted: Boolean) = if (compacted) ConvertOp.PACK_COMPACTED else ConvertOp.PACK

        /** How long listing books for an estimate may take: books past it are taken to hold pages as those listed do. */
        const val PLAN_MS = 1_500L

        /** How long reading books' marks for an estimate may take: books past it are taken to be done as often as those read. */
        const val MARK_MS = 8_000L

        /** How long reading the pages of books to upscale may take before the first is begun, for those the sheet had not read. */
        const val UPSCALE_PLAN_MS = 10_000L

        /** How much of an upscaled book's work its pages are, in percent: next to all of it. */
        const val UPSCALE_SHARE = 98

        /** The pages among the files its reader lists as [entries], in the book's order. */
        fun pagesOf(entries: List<ArchiveEntry>): List<ArchiveEntry> = Compactor.pagesOf(entries.map { it.path to it.size }).map { entries[it] }

        /** The names of [pagesOf] [entries]. */
        fun pageNames(entries: List<ArchiveEntry>): List<String> = pagesOf(entries).map { it.path }

        /**
         * The pages of a book whose files its reader lists as [entries] that came out
         * byte-identical in its rebuilt file [part], book page `i` as page [moves]`[i]`: sizes
         * equal, and CRCs equal or, where the reader lists none (RAR, 7z, TAR), the page among
         * those the rebuild [copied] as read. Null when none is, or the pages do not line up.
         */
        fun samePages(entries: List<ArchiveEntry>, part: File, moves: IntArray, copied: Set<Int>): BookCaches.SamePages? {
            val old = pagesOf(entries)
            if (old.size != moves.size) return null
            val files = ZipFile(part).use { zip -> zip.entries().asSequence().filter { !it.isDirectory }.toList() }
            val new = Compactor.pagesOf(files.map { it.name to it.size }).map { files[it] }
            val same = old.indices.filter { i ->
                val a = old[i]
                val b = new.getOrNull(moves[i])
                b != null && a.size >= 0 && a.size == b.size && (if (a.crc >= 0) a.crc == b.crc else i in copied)
            }
            if (same.isEmpty()) return null
            return BookCaches.SamePages(same.toIntArray(), old.map { it.path }, new.map { it.name })
        }

        /** libjxl and the platform's codecs; null where libjxl is missing. */
        fun platformPages(): PageWork? = if (runCatching { LibJxl.available }.getOrDefault(false)) PageWork(LibJxl, AndroidImages) else null

        /** libjxl alone, for upscaled pages; null where it is missing. */
        fun platformJxl(): JxlCodec? = if (runCatching { LibJxl.available }.getOrDefault(false)) LibJxl else null

        /** Under the cache: the pieces of a book being rebuilt. */
        const val SCRATCH = "compact"

        /** Under [SCRATCH], the sides of the pages of the book being made ([SidesFiles]). */
        private const val SIDES = "sides"

        /** Under the app's files: books' data on its way to their rebuilt files. */
        const val HANDOVERS = "handovers"

        /** Under the app's files: what undoes a book's in-place write the app stopped midway ([InPlaceEmbed]). */
        const val EMBED_JOURNALS = "embed-journals"

        /** Held while handing data over, so two never hand over one book. */
        val RECOVERY = Any()
        const val SUFFIX_COMPACTED = "compacted"
        const val SUFFIX_COMPATIBLE = "compatible"
        const val SUFFIX_REPACKED = "repacked"
        const val SUFFIX_UPSCALED = "upscaled"
    }

    /** Runs [block]; what it threw, else null. */
    private inline fun attempt(block: () -> Unit): Exception? = try {
        block()
        null
    } catch (e: Exception) {
        e
    }
}
