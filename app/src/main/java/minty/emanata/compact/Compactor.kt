package minty.emanata.compact

import android.content.Context
import minty.emanata.data.BookIds
import minty.emanata.data.FreeSpace
import minty.emanata.data.Xxh3
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.ComicBookInfo
import minty.emanata.meta.ComicInfoSplice
import minty.emanata.meta.ComicInfoWriter
import minty.emanata.meta.EmanataData
import minty.emanata.meta.EmbedBuilder
import minty.emanata.meta.EmbedCarry
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.net.ChangeRefused
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveJunk
import minty.emanata.reader.ArchiveKind
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.PageMoves
import minty.emanata.reader.SpreadSeams
import minty.emanata.util.CacheFiles
import minty.emanata.util.FileUtils
import minty.emanata.util.Formats
import minty.emanata.util.LimitGate
import minty.emanata.util.NaturalOrder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Rebuilds a comic archive as a flat `.cbz` of stored (uncompressed) entries in natural
 * order: each page [convert]ed or kept as it is, names kept but for the extension of a
 * page made anew ([FlatNames]), every other file copied as it is, OS litter left out; the
 * ComicInfo.xml spliced in line with the new pages ([ComicInfoSplice]) and written last,
 * ComicBookInfo in a ZIP's comment converted into it ([ComicBookInfo]).
 * Pages convert on up to [maxWorkers] threads at once, fewer while [limit] says so, and
 * only as many as [memory] bytes hold ([Request.cost]); each file passes through
 * [scratch] on its way, checked by the CRC its archive stores, if any; a folder's file kept
 * as it is is read from where it is. The new archive is written beside the book, or in
 * [Request.folder], every entry
 * checked by its CRC, and only then put in place: as the book itself when [Request.inPlace]
 * (a non-ZIP book's file removed), as [Request.target] when given (over a file there only
 * when [Request.replace]), else beside it. With [Request.marks], its archive comment says
 * what was done ([OutputMarks]), appended to a ZIP book's own comment and chain.
 */
class Compactor(
    private val scratch: File,
    private val maxWorkers: Int,
    private val limit: () -> Int = { maxWorkers },
    private val threads: ThreadFactory = ThreadFactory { r -> Thread(r, "compact").apply { isDaemon = true } },
    private val memory: Long = Runtime.getRuntime().maxMemory() / 2,
    /** The bytes free for files where a file is now, checked as files are written; tests stand in their own. */
    private val free: (File) -> Long = FreeSpace::now,
    /** True when the bytes fit where a file is, cached files deleted to make room ([FreeSpace.claim]); checked once before a book's work. */
    private val claim: (File, Long) -> Boolean = { dir, bytes -> free(dir) >= bytes },
    /** Pages larger than this are copied as they are; tests stand in a smaller one. */
    private val maxPage: Long = MAX_PAGE_BYTES,
    /** The hash of output marks ([OutputMarks]). */
    private val hash: () -> Xxh3 = { BookIds.xxh3 }
) {
    /** What to make of a book. */
    class Request(
        val book: File,
        /** Its page made anew, or null to keep it; null to keep every page, each streamed for its CRC alone. */
        val convert: ((ByteArray) -> PageWork.Made?)?,
        val inPlace: Boolean,
        /** The parenthesized word naming a new file beside the book whose name is taken: "compacted". */
        val suffix: String,
        /** Pages to leave out, by their place in the book (from 0). */
        val skip: Set<Int> = emptySet(),
        /** True to keep the new file only when smaller than the book. */
        val smallerOnly: Boolean = false,
        /** The memory making a page anew takes at most ([PageWork.memoryFor]). */
        val cost: (ByteArray) -> Long = { it.size * 3L },
        /** What puts the new file in place, and what goes with it. */
        val placer: Placer = Placer { _, _, swap -> swap() },
        /** Where the new file goes; null to name it from the book. */
        val target: File? = null,
        /** The folder the new file is written and named in; null for the book's own. */
        val folder: File? = null,
        /** True to put the new file over one at [target]; else a file found there fails it. */
        val replace: Boolean = false,
        /** True to write the new file even when no page is made anew (a folder packed). */
        val always: Boolean = false,
        /** True to leave the book as it is when no page is made anew, even with pages to leave out. */
        val madeOnly: Boolean = false,
        /** True for a page, by its first bytes ([HEAD_BYTES]), that [convert] must make anew: one too large to read whole is listed as failed. */
        val mustConvert: (ByteArray) -> Boolean = { false },
        /** True to keep what is in dot-folders too, under its own path, never as pages (a folder packed with its unusual files). */
        val dotFolders: Boolean = false,
        /** Where the new file goes instead when a file takes [target]'s name meanwhile ("Keep both"); null to fail then. */
        val keepBoth: ((File) -> File)? = null,
        /** What the new file's comment says was done ([OutputMarks]), in order; compacting with pages left out says so. Empty for no mark. */
        val marks: List<OutputMarks.Operation> = emptyList(),
        /** Hears how long each part of the work took. */
        val meter: Meter = Meter.NONE,
        /** What "Embed metadata" puts in the ComicInfo.xml, made when there is none; null to only bring one in line with the pages. */
        val embed: Embedding? = null,
        /** Who rewrites the Emanata element the book holds for the new pages when [embed] is null ([EmbedCarry]); null keeps the element as it is. */
        val carry: Stamp? = null,
        /** How many times larger than the book's files the pages made anew may come out together, for the room asked for. */
        val growth: Int = GROWTH,
        /** Bytes of pages made anew that are on the device already ([PageWork.Made.file]): no more room is asked for them. */
        val ready: Long = 0,
        /** How much of the converting a file is beside the others, for the progress told; null: its bytes. */
        val weigh: ((ArchiveEntry) -> Double)? = null,
        /** How much of the whole work converting is, in percent. */
        val convertShare: Int = CONVERT_SHARE,
        /**
         * Given where [convert] keeps each page's picture: takes the sides of a page as read, right
         * after [convert] had it and on the same thread, and gives what reads them back (null where
         * they are not known), without holding them: a long book's would fill the heap. The seams between the new pages are told from them
         * ([NewPages.seams]) and embedded with [embed].
         */
        val sides: ((ByteArray) -> () -> SpreadSeams.Sides?)? = null,
        /** The book's name for the user, where [book] is a copy of it. */
        val name: String = book.name
    )

    /** Thrown by [Request.convert] to end the book's work for [why], which would keep every page from being made anew; the book stays as it is. */
    class Stop(val why: Exception) : Exception(why)

    /** The app and version that writes an Emanata element, and the date (`yyyy-MM-dd`). */
    class Stamp(val tool: String?, val written: String?)

    /**
     * "Embed metadata" for one book: [metadata] gives what is embedded for the book as it is
     * ([Source]), naming pages by its names;
     * [seams] the seam verdicts already known between those pages, kept for pages that show the
     * same pictures ([EmbedBuilder]); the Emanata element says [tool] wrote it on [written] (`yyyy-MM-dd`).
     */
    class Embedding(
        val tool: String?,
        val written: String?,
        val seams: (pages: List<String>) -> List<EmanataData.Seam> = { emptyList() },
        val metadata: (Source) -> BookMetadata
    ) {
        /** The book before the work: its [pages]' entry names in book order, pages left out included, and what its ComicInfo.xml says of them already ([embedded]); null without such data. */
        class Source(val pages: List<String>, val embedded: EmbeddedSeed? = null)
    }

    /** Hears how long each part of a book's work took, so this device's speeds can be learned. */
    interface Meter {
        /** Page [bytes] went through [Request.convert], charged [seconds] of wall time shared with the pages converting beside it ([WallShares]). */
        fun page(bytes: ByteArray, seconds: Double) {}

        /** [bytes] of the book read in [seconds]. */
        fun read(bytes: Long, seconds: Double) {}

        /** [bytes] of the new file written and read back in [seconds]. */
        fun written(bytes: Long, seconds: Double) {}

        companion object {
            val NONE: Meter = object : Meter {}
        }
    }

    /** Puts a rebuilt book in place. */
    fun interface Placer {
        /**
         * Runs [swap], which puts the new file [part] where [result] says ([Result.Rebuilt.file])
         * and removes what it says, with what goes before and after it; throws to leave the book as it is.
         */
        fun place(result: Result.Rebuilt, part: File, swap: () -> Unit)
    }

    /** What an operation's work hears from and tells its runner. */
    interface Progress {
        val alive: Boolean

        fun report(done: Long, total: Long)
    }

    sealed class Result {
        /**
         * The book rebuilt as [file], [before] and [after] bytes; book page `i` is now page
         * [moves]`[i]` of [pageCount] (-1: left out). [removed] is the book's file when it
         * went (in place, under another name); [reencoded] names the pages whose pixels
         * changed, [failed] those kept as they were because they could not be made anew,
         * [broken] those of them another try may make ([PageWork.Unconverted.broken]);
         * [infoKept] when its ComicInfo.xml could not be read and was copied as it was;
         * [copied] the book pages (by place, from 0) written byte for byte as read; [pages] the
         * new file's.
         */
        class Rebuilt(
            file: File,
            val before: Long,
            val after: Long,
            val moves: IntArray,
            val pageCount: Int,
            removed: File?,
            val reencoded: List<String>,
            val failed: List<String> = emptyList(),
            val infoKept: Boolean = false,
            val copied: Set<Int> = emptySet(),
            val pages: NewPages = NewPages(emptyList(), emptyList(), emptyList()),
            val broken: List<String> = emptyList()
        ) : Result() {
            /** The book's file, when it goes; a [Placer] may have it stay, before the swap. */
            var removed: File? = removed
                internal set

            /** Where the new file goes, then is: the target, or the free name it took when that one was taken meanwhile ([Request.keepBoth], or the [Placer]'s own). */
            var file: File = file
                internal set
        }

        /** Left as it was, for [why]; [failed] names the pages that could not be made anew, [broken] those of them another try may make. */
        class Unchanged(val why: Why, val failed: List<String> = emptyList(), val broken: List<String> = emptyList()) : Result()
    }

    /** Why a book was left as it was; [listedOnly]: told from its listing, no file read. */
    enum class Why(val listedOnly: Boolean = false) {
        /** No page to make anew, and no page left out (or [Request.madeOnly]). */
        NOTHING,

        /** It holds other archives, whose pages it would not reach. */
        NESTED(listedOnly = true),

        /** Without the files left out, the new file would hold no page. */
        PAGELESS(listedOnly = true),

        /** The new file came out no smaller. */
        NOT_SMALLER
    }

    /**
     * A file of the new archive, waiting in [scratch]; [failed] for a page kept because it
     * could not be made anew, [broken] when another try may; [width] and [height] its size as shown where read (-1: unknown);
     * [sides] what reads back its page's sides, if kept ([Request.sides]).
     */
    private class Piece(
        val file: File, val size: Long, val crc: Long, val made: PageWork.Made?, val failed: Boolean = false, val width: Int = -1, val height: Int = -1,
        val sides: (() -> SpreadSeams.Sides?)? = null, val broken: Boolean = false
    )

    /**
     * Rebuilds [request]'s book, read through the reader [open] gives, closed before the new
     * file takes its place; throws [CancellationException] once canceled, cleaning up, and
     * [FileProblem] for a book not all of whose files can be listed ([ArchiveReader.incomplete]).
     */
    fun run(request: Request, open: () -> ArchiveReader, progress: Progress): Result {
        var reader: ArchiveReader? = open()
        try {
            return run(request, reader!!, progress) { reader?.close(); reader = null }
        } finally {
            reader?.close()
        }
    }

    private fun run(request: Request, reader: ArchiveReader, progress: Progress, closeReader: () -> Unit): Result {
        val book = request.book
        // The new file would lack what cannot be listed, unseen.
        if (reader.incomplete) throw FileProblem(FileProblem.Kind.DAMAGED, request.name)
        val all = reader.entries
        // Taken now: in place, the book goes or is replaced. A folder's is its newest file's.
        val time = if (book.isDirectory) all.maxOfOrNull { e -> reader.looseFile(e)?.lastModified() ?: 0L } ?: 0L else book.lastModified()
        val comment = sourceComment(book)
        val before = if (book.isDirectory) all.sumOf { it.size.coerceAtLeast(0) } else book.length()
        if (holdsArchives(all)) return Result.Unchanged(Why.NESTED)
        val kept = all.filter { !FlatNames.isJunk(it.path) || (request.dotFolders && FlatNames.inDotFolder(it.path)) }
        val pages = pagesOf(kept.map { it.path to it.size }).map { kept[it] }
        val dropped = request.skip.mapNotNullTo(HashSet()) { pages.getOrNull(it) }
        val files = kept.filter { it !in dropped }.sortedWith(compareBy(NaturalOrder) { it.path })
        // Nothing but litter or pages left out, perhaps beside a ComicInfo.xml: a book without pages would take its place.
        if (files.isEmpty() || dropped.size == pages.size && files.size < all.size) return Result.Unchanged(Why.PAGELESS)
        val total = files.sumOf { it.size.coerceAtLeast(0) }.coerceAtLeast(1)
        val dir = request.folder ?: book.parentFile ?: throw IOException("No folder")
        sweep(dir)
        // Room for the pieces and for the new file, each as large as the files unpacked when kept or made smaller, else twice.
        val room = total * (if (request.smallerOnly || request.convert == null) 1 else request.growth)
        val pieceRoom = (room - request.ready).coerceAtLeast(0)
        // Every file kept and read from where it is: no pieces, only the new file.
        val noPieces = request.convert == null && files.all { reader.looseFile(it) != null }
        val enough = when {
            noPieces -> claim(dir, room + SPARE_BYTES)
            sameVolume(scratch, dir) -> claim(dir, pieceRoom + room + SPARE_BYTES)
            else -> claim(scratch, pieceRoom + SPARE_BYTES) && claim(dir, room + SPARE_BYTES)
        }
        if (!enough) throw ChangeRefused(ChangeRefused.Why.DEVICE_FULL)
        val work = File(scratch, "book-${System.nanoTime()}")
        if (!work.mkdirs()) throw IOException("Cannot make ${work.name}")
        var part: File? = null
        try {
            val converted = convertAll(request, reader, files, work, progress, total)
            closeReader()
            val failedAt = files.indices.filter { converted[it].failed }
            val brokenAt = failedAt.filter { converted[it].broken }
            val pagesChanged = converted.any { it.made != null } || dropped.isNotEmpty() && !request.madeOnly
            if (!request.always && !pagesChanged) return Result.Unchanged(Why.NOTHING, failedAt.map { FlatNames.baseName(files[it].path) }, brokenAt.map { FlatNames.baseName(files[it].path) })
            // What is kept of dot-folders keeps its path: never a page, never flattened.
            val flat = files.indices.filter { !FlatNames.inDotFolder(files[it].path) }
            val flatNames = FlatNames.of(
                flat.map { files[it].path },
                flat.map { i ->
                    val base = FlatNames.baseName(files[i].path)
                    converted[i].made?.let { FlatNames.withExtension(base, it.ext) } ?: base
                },
                pagesOf(flat.map { files[it].path to files[it].size })
            )
            val names = files.map { it.path }.toMutableList()
            flat.forEachIndexed { k, i -> names[i] = flatNames[k] }
            val oldKeys = pages.map { e -> files.indexOf(e).let { if (it < 0) null else names[it] } }
            val newOrder = pagesOf(names.indices.map { names[it] to converted[it].size })
            val newPages = newOrder.map { names[it] }
            val moves = PageMoves.of(oldKeys.mapIndexed { i, n -> n ?: "\u0000$i" }, newPages)
            val pieces = converted.toMutableList()
            val made = NewPages(newPages, newOrder.map { i -> converted[i].let { if (it.width > 0 && it.height > 0) intArrayOf(it.width, it.height) else null } }, newOrder.map { converted[it].sides })
            val info = withComicInfo(request, names, pieces, files, newOrder, pages, all, comment, work, made)
            val written = info.order.map { names[it] }
            val writtenPieces = info.order.map { pieces[it] }
            val out = partIn(dir, book.name)
            part = out
            val writing = System.nanoTime()
            pack(out, written, writtenPieces, time, progress, total, request.convertShare)
            if (request.marks.isNotEmpty()) {
                val partial = dropped.isNotEmpty()
                val ops = request.marks.map { if (partial && it == OutputMarks.Operation.COMPACT) OutputMarks.Operation.COMPACT_PARTIAL else it }
                OutputMarks.write(out, info.comment, ops, hash())
            }
            verify(out, written, writtenPieces)
            request.meter.written(out.length(), seconds(writing))
            val after = out.length()
            if (request.smallerOnly && after >= before) return Result.Unchanged(Why.NOT_SMALLER, failedAt.map { FlatNames.baseName(files[it].path) })
            check(progress)
            // In place, a ZIP is replaced under its name; any other book becomes a .cbz and goes.
            val over = request.inPlace && Formats.ext(book.name) in Formats.ZIP
            val target = request.target ?: if (over) book else File(dir, FlatNames.output(book.name, request.suffix) { n -> File(dir, n).exists() })
            val removed = if (request.inPlace && !over) book else null
            val reencoded = files.indices.filter { pieces[it].made?.reencoded == true }.map { names[it] }
            val copied = pages.indices.filterTo(HashSet()) { k -> files.indexOf(pages[k]).let { it >= 0 && converted[it].made == null } }
            val result = Result.Rebuilt(target, before, after, moves, newPages.size, removed, reencoded, failedAt.map { names[it] }, info.kept, copied, made, brokenAt.map { names[it] })
            request.placer.place(result, out) {
                result.file = place(out, book, result.file, result.removed != null, request.replace, request.keepBoth)
                part = null
                if (time > 0) result.file.setLastModified(time)
            }
            return result
        } finally {
            part?.delete()
            work.deleteRecursively()
        }
    }

    /**
     * Reads [files] in the order the archive stores them, converting pages on the worker
     * threads, each result in [work]; returns the pieces in the order of [files].
     */
    private fun convertAll(request: Request, reader: ArchiveReader, files: List<ArchiveEntry>, work: File, progress: Progress, total: Long): List<Piece> {
        val pieces = arrayOfNulls<Piece>(files.size)
        val pool = Executors.newFixedThreadPool(maxWorkers.coerceAtLeast(1), threads)
        // Pages read and not yet converted, and the memory they and their converting take.
        val room = Semaphore(maxWorkers.coerceAtLeast(1) * 2)
        val budget = Budget(memory.coerceAtLeast(1))
        val gate = LimitGate(limit)
        val shares = WallShares()
        val meter = request.meter
        val futures = ArrayList<Future<*>>()
        // Why no other page need be tried: a [Stop], or what failed the book, as a full device does.
        val stop = AtomicReference<Throwable>()
        var done = 0.0
        val lock = Any()
        // What each file adds to the progress, [total] together.
        val parts = request.weigh?.let { weigh ->
            val weights = files.map { weigh(it).coerceAtLeast(0.0) }
            val all = weights.sum()
            if (all > 0) weights.map { it / all * total } else null
        } ?: files.map { it.size.coerceAtLeast(0).toDouble() }
        fun advance(i: Int) = synchronized(lock) {
            done += parts[i]
            progress.report((done * request.convertShare / 100).toLong(), total)
        }
        try {
            for (i in files.indices.sortedBy { files[it].index }) {
                check(progress)
                stop.get()?.let { throw it }
                val entry = files[i]
                val file = File(work, i.toString())
                if (request.convert == null || !isPage(entry)) {
                    val reading = System.nanoTime()
                    val piece = asIs(reader, entry, file)
                    meter.read(piece.size, seconds(reading))
                    // A page too large to convert that had to be: listed as failed.
                    val unconverted = request.convert != null && isImage(entry) && request.mustConvert(head(piece.file))
                    pieces[i] = if (unconverted) Piece(piece.file, piece.size, piece.crc, null, failed = true) else piece
                    advance(i)
                    continue
                }
                while (!room.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)) check(progress)
                // The page's bytes first, then what converting it takes beyond them; a page larger than the budget converts alone.
                var held = budget.take(entry.size, progress)
                val reading = System.nanoTime()
                val bytes = try {
                    reader.read(entry) { it.readBytes() }.also { meter.read(it.size.toLong(), seconds(reading)) }
                } catch (e: OutOfMemoryError) {
                    null
                } catch (t: Throwable) {
                    budget.give(held)
                    room.release()
                    throw t
                }
                if (bytes == null) {
                    budget.give(held)
                    room.release()
                    // Too large to hold now: copied as it is.
                    pieces[i] = asIs(reader, entry, file).let { Piece(it.file, it.size, it.crc, null, failed = true) }
                    advance(i)
                    continue
                }
                try {
                    checkRead(entry, bytes.size.toLong(), crcOf(bytes))
                    held += budget.take(request.cost(bytes).coerceIn(held, budget.total) - held, progress)
                } catch (t: Throwable) {
                    budget.give(held)
                    room.release()
                    throw t
                }
                val taken = held
                futures += pool.submit {
                    try {
                        var failed = false
                        var broken = false
                        val made = if (!progress.alive || stop.get() != null) null else gate.pass {
                            shares.start(i)
                            try {
                                request.convert?.invoke(bytes)
                            } catch (e: Stop) {
                                throw e
                            } catch (e: Exception) {
                                failed = true
                                broken = e is PageWork.Unconverted && e.broken
                                null
                            } catch (e: OutOfMemoryError) {
                                failed = true
                                null
                            } finally {
                                meter.page(bytes, shares.end(i) / 1e9)
                            }
                        }
                        val keep = made?.bytes ?: bytes
                        // A folder's file kept as it is, and a page kept elsewhere, go into the new archive from where they are.
                        val own = if (made == null) reader.looseFile(entry) else made.file
                        if (own == null) {
                            ensureRoom(work, keep.size.toLong())
                            file.writeBytes(keep)
                        }
                        val size = runCatching { PageProbe.shownSize(keep) }.getOrNull()
                        val sides = request.sides?.takeIf { progress.alive && stop.get() == null }?.let { runCatching { it(bytes) }.getOrNull() }
                        pieces[i] = Piece(own ?: file, keep.size.toLong(), crcOf(keep), made, failed, size?.get(0) ?: -1, size?.get(1) ?: -1, sides, broken)
                        advance(i)
                    } catch (t: Throwable) {
                        stop.compareAndSet(null, t)
                        throw t
                    } finally {
                        budget.give(taken)
                        room.release()
                    }
                }
            }
            for (f in futures) {
                try {
                    f.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
            check(progress)
        } finally {
            pool.shutdownNow()
            // libjxl cannot be stopped midway: the operation ends, and the next starts, once each page under way has.
            while (!pool.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS)) Unit
        }
        return pieces.map { it ?: throw IOException("A file was not read") }
    }

    /**
     * [entry] as it is: a folder's file where it is, its size and CRC read; else copied to
     * [file]; either checked by the size and CRC its archive lists.
     */
    private fun asIs(reader: ArchiveReader, entry: ArchiveEntry, file: File): Piece {
        reader.looseFile(entry)?.let { own -> return reader.read(entry) { sum(it, own) }.also { checkRead(entry, it.size, it.crc) } }
        ensureRoom(file.parentFile!!, entry.size)
        return reader.read(entry) { copy(it, file) }.also { checkRead(entry, it.size, it.crc) }
    }

    /**
     * What the new archive's ComicInfo.xml came to: its files written in [order] (places in
     * the names and pieces), the archive [comment] to keep, and [kept] when the file could
     * not be read and was copied as it was.
     */
    private class Info(val order: List<Int>, val comment: ByteArray, val kept: Boolean)

    /**
     * Brings the new archive's ComicInfo.xml, the root one of [names] (the nearest, as
     * [FlatNames] keeps it), in line with its pages: book page `k` is file [newOrder]`[k]`,
     * made from source page [sourcePages] holding the same file of [files]; the source archive
     * holds [sourceEntries]. Its `PageCount` and `<Pages>` are made right ([ComicInfoSplice]),
     * ComicBookInfo in [comment] goes into it, and [Request.embed] what it embeds, else its
     * Emanata element is carried to the new pages ([Request.carry]); it becomes `ComicInfo.xml`, written last. When
     * there is none, one is made only for ComicBookInfo or [Request.embed]. One that cannot be
     * read, or is longer than the reader reads ([ComicInfo.MAX_BYTES]), is kept as it is and
     * so is the comment. [made] tells the new pages' seams, where they are known. Changes [names]
     * and [pieces]; throws when that file changed since it was read.
     */
    private fun withComicInfo(
        request: Request,
        names: MutableList<String>,
        pieces: MutableList<Piece>,
        files: List<ArchiveEntry>,
        newOrder: List<Int>,
        sourcePages: List<ArchiveEntry>,
        sourceEntries: List<ArchiveEntry>,
        comment: ByteArray,
        work: File,
        made: NewPages
    ): Info {
        val sourceIndex = HashMap<ArchiveEntry, Int>().apply { sourcePages.forEachIndexed { k, e -> put(e, k) } }
        val outPages = newOrder.map { i ->
            val p = pieces[i]
            val known = p.width > 0 && p.height > 0
            ComicInfoWriter.OutputPage(
                names[i], p.size, p.width, p.height, wide = if (known) p.width > p.height else null,
                source = files[i].path, sourceIndex = sourceIndex[files[i]] ?: -1, same = p.made == null,
                pictured = p.made == null || request.sides != null
            )
        }
        val found = ComicBookInfo.find(comment)
        val fields = found?.fields.orEmpty()
        val at = names.indices.firstOrNull { '/' !in names[it] && '\\' !in names[it] && ComicInfo.isComicInfo(names[it]) }
        val entries = names.indices.filter { it != at }.map { ArchiveEntry(names[it], pieces[it].size, it, pieces[it].crc) }
        val sourceNames = sourcePages.map { it.path }
        val bytes = at?.let { i ->
            val piece = pieces[i]
            if (piece.size > ComicInfo.MAX_BYTES) return Info(names.indices.toList(), comment, kept = true)
            piece.file.readBytes().also { if (it.size.toLong() != piece.size || crcOf(it) != piece.crc) throw IOException("${names[i]} changed") }
        }
        val embed = request.embed?.let { e ->
            val said = bytes?.let { EmbeddedSeed.of(ComicInfo.parse(it), sourceNames, sourceEntries, hash()) }
            // Those read from the pages now first; then those known before, and those the file says, where a page was not read.
            val seams = seamsOf(made, outPages) + e.seams(sourceNames) + said?.seamsOf(sourceNames).orEmpty()
            EmbedBuilder.of(e.metadata(Embedding.Source(sourceNames, said)), outPages, entries, hash(), e.tool, e.written, seams)
        }
        val xml = if (bytes != null) {
            val carried = if (embed != null) null else request.carry?.let { c ->
                EmbedCarry.of(ComicInfo.parse(bytes), sourceNames, sourceEntries, outPages, entries, hash(), c.tool, c.written)
            }
            ComicInfoSplice.splice(bytes, outPages, fields, embed ?: carried) ?: return Info(names.indices.toList(), comment, kept = true)
        } else if (found != null || embed != null) {
            ComicInfoSplice.splice(ComicInfoSplice.EMPTY, outPages, fields, embed)!!
        } else {
            return Info(names.indices.toList(), comment, kept = false)
        }
        val file = File(work, "comicinfo")
        ensureRoom(work, xml.size.toLong())
        file.writeBytes(xml)
        val piece = Piece(file, xml.size.toLong(), crcOf(xml), null)
        val place = if (at != null) {
            pieces[at] = piece
            names[at] = ComicInfo.FILE_NAME
            at
        } else {
            pieces += piece
            names += ComicInfo.FILE_NAME
            names.size - 1
        }
        return Info(names.indices.filter { it != place } + place, found?.without ?: comment, kept = false)
    }

    /** The seams known between the new pages [made], written as [pages], by their source pages' names. */
    private fun seamsOf(made: NewPages, pages: List<ComicInfoWriter.OutputPage>): List<EmanataData.Seam> {
        val ltr = made.seams.of(rightToLeft = false)
        val rtl = made.seams.of(rightToLeft = true)
        return ltr.indices.mapNotNull { i -> EmanataData.Seam(pages[i].source!!, pages[i + 1].source!!, ltr[i] ?: return@mapNotNull null, rtl[i] ?: return@mapNotNull null) }
    }

    /** Writes [pieces] as [names] into [out], a stored ZIP, in order, each dated [time]. */
    private fun pack(out: File, names: List<String>, pieces: List<Piece>, time: Long, progress: Progress, total: Long, converted: Int) {
        val buffer = ByteArray(COPY_BYTES)
        val share = (100 - converted) * 2 / 3
        var done = 0L
        val packed = pieces.sumOf { it.size }.coerceAtLeast(1)
        FileOutputStream(out).use { fos ->
            val zip = ZipOutputStream(BufferedOutputStream(fos, COPY_BYTES))
            zip.setMethod(ZipOutputStream.STORED)
            for ((i, piece) in pieces.withIndex()) {
                check(progress)
                ensureRoom(out.parentFile!!, piece.size)
                val entry = ZipEntry(names[i])
                entry.method = ZipEntry.STORED
                entry.size = piece.size
                entry.compressedSize = piece.size
                entry.crc = piece.crc
                if (time > 0) entry.time = time
                zip.putNextEntry(entry)
                piece.file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
                done += piece.size
                progress.report(total * converted / 100 + (total * share / 100) * done / packed, total)
            }
            zip.finish()
            zip.flush()
            fos.fd.sync()
            zip.close()
        }
    }

    /** Checks that [out] holds exactly [names], stored, each with its piece's size and CRC, read back. */
    private fun verify(out: File, names: List<String>, pieces: List<Piece>) {
        val buffer = ByteArray(COPY_BYTES)
        ZipFile(out).use { zip ->
            val entries = zip.entries().toList()
            if (entries.map { it.name } != names) throw IOException("Entries differ in ${out.name}")
            for ((i, entry) in entries.withIndex()) {
                val piece = pieces[i]
                if (entry.method != ZipEntry.STORED || entry.size != piece.size) throw IOException("Entry ${names[i]} differs")
                val crc = CRC32()
                var size = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        crc.update(buffer, 0, n)
                        size += n
                    }
                }
                if (size != piece.size || crc.value != piece.crc) throw IOException("Entry ${names[i]} differs")
            }
        }
    }

    /**
     * Puts [out] in place as [target], returning where it went: over [book] when it is the
     * book, or over a file there when [replace], else never over one: where [keepBoth] says
     * when given, else throws [java.nio.file.FileAlreadyExistsException]; [book] removed
     * when [remove].
     */
    private fun place(out: File, book: File, target: File, remove: Boolean, replace: Boolean, keepBoth: ((File) -> File)?): File {
        if (target == book || replace) {
            Files.move(out.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            if (remove && target != book && !book.delete() && book.exists()) throw FileProblem(FileProblem.Kind.NOT_DELETED, book.name)
            return target
        }
        val placed = try {
            Files.move(out.toPath(), target.toPath())
            target
        } catch (e: FileAlreadyExistsException) {
            val other = keepBoth?.invoke(target) ?: throw e
            Files.move(out.toPath(), other.toPath())
            other
        }
        if (remove && !book.delete() && book.exists()) throw FileProblem(FileProblem.Kind.NOT_DELETED, book.name)
        return placed
    }

    /** The archive comment of [book] as stored, kept in its new file: a ZIP's; other readers expose none. */
    private fun sourceComment(book: File): ByteArray =
        if (book.isFile && ArchiveKind.sniff(book) == ArchiveKind.ZIP) OutputMarks.commentOf(book) else ByteArray(0)

    private fun check(progress: Progress) {
        if (!progress.alive) throw CancellationException("Canceled")
    }

    /** Throws [ChangeRefused] (full) unless [bytes] more leave [SPARE_BYTES] free where [dir] is. */
    private fun ensureRoom(dir: File, bytes: Long) {
        if (free(dir) - bytes.coerceAtLeast(0) < SPARE_BYTES) throw ChangeRefused(ChangeRefused.Why.DEVICE_FULL)
    }

    /** Throws unless [entry] read as [size] bytes of [crc] is what its archive says it holds. */
    private fun checkRead(entry: ArchiveEntry, size: Long, crc: Long) {
        if ((entry.size >= 0 && size != entry.size) || (entry.crc >= 0 && crc != entry.crc)) throw FileProblem(FileProblem.Kind.BROKEN, entry.path.substringAfterLast('/'))
    }

    /** True for a file read whole to be converted: a page ([isImage]) of a size held in memory. */
    private fun isPage(entry: ArchiveEntry): Boolean = isImage(entry) && entry.size in 1..maxPage

    /** True for a file named as an image that the reader shows: not hidden, in a dot-folder or empty (each kept as it is). */
    private fun isImage(entry: ArchiveEntry): Boolean = Formats.isImageName(entry.path) && !ArchiveJunk.isJunk(entry.path, entry.size)

    /** The first [HEAD_BYTES] of [file], fewer when it is shorter. */
    private fun head(file: File): ByteArray = file.inputStream().use { input ->
        val out = ByteArray(HEAD_BYTES)
        var n = 0
        while (n < out.size) {
            val r = input.read(out, n, out.size - n)
            if (r < 0) break
            n += r
        }
        out.copyOf(n)
    }

    /** [file] read through [input] for its size and CRC. */
    private fun sum(input: InputStream, file: File): Piece {
        val crc = CRC32()
        val buffer = ByteArray(COPY_BYTES)
        var size = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            crc.update(buffer, 0, n)
            size += n
        }
        return Piece(file, size, crc.value, null)
    }

    private fun copy(input: InputStream, file: File): Piece {
        val crc = CRC32()
        val buffer = ByteArray(COPY_BYTES)
        var size = 0L
        FileOutputStream(file).use { out ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                crc.update(buffer, 0, n)
                size += n
            }
        }
        return Piece(file, size, crc.value, null)
    }

    /** [total] bytes of memory to share out; what one asks beyond them it is given as the whole. */
    private inner class Budget(val total: Long) {
        private val lock = Object()
        private var used = 0L

        /** Takes [bytes] (at most [total]) once they are free, waiting on what others hold; throws once [progress] is canceled. Returns what it took. */
        fun take(bytes: Long, progress: Progress): Long {
            val n = bytes.coerceIn(0, total)
            synchronized(lock) {
                while (used + n > total) {
                    check(progress)
                    lock.wait(WAIT_MS)
                }
                used += n
            }
            return n
        }

        fun give(bytes: Long) = synchronized(lock) {
            used -= bytes
            lock.notifyAll()
        }
    }

    companion object {
        /** Where the pieces of books being rebuilt go, and the copies of those on shares: out of the cache, which Android may empty meanwhile. */
        fun scratchIn(context: Context) = File(context.noBackupFilesDir, "compact")

        /** Where [clearLeft] puts what it deletes. */
        private fun clearedIn(context: Context) = File(context.noBackupFilesDir, "compact-cleared")

        /** The bytes work files take that a conversion the app was stopped in left. Blocking. */
        fun leftBytes(context: Context): Long =
            (if (FileWork.busy) 0L else CacheFiles.bytesUnder(scratchIn(context))) + CacheFiles.bytesUnder(clearedIn(context))

        /** Deletes work files a conversion the app was stopped in left, last changed before [before]; none while an operation waits or runs. Blocking. */
        fun clearLeft(context: Context, before: Long = Long.MAX_VALUE) {
            val cleared = clearedIn(context)
            // Set aside at once: a conversion starting while they are deleted has its own.
            FileWork.whileIdle {
                val left = scratchIn(context).listFiles().orEmpty().filter { it.lastModified() < before }
                if (left.isNotEmpty()) cleared.mkdirs()
                for (file in left) file.renameTo(File(cleared, "${System.nanoTime()}-${file.name}"))
            }
            FileUtils.deleteTree(cleared)
        }

        /** Pages larger than this are copied as they are. */
        const val MAX_PAGE_BYTES = 64L * 1024 * 1024

        private const val COPY_BYTES = 256 * 1024

        /** Bytes enough to tell an image's format ([Request.mustConvert]). */
        const val HEAD_BYTES = 64

        /** Room left free beyond what a book needs, for the system and other apps. */
        const val SPARE_BYTES = 256L * 1024 * 1024

        /** How much larger than its files the pieces of a book made compatible may grow: lossless JPEG XL becomes WebP or PNG. */
        const val GROWTH = 2

        /** How old a new file left in a book's folder ([PART]) must be to be taken for one a run that ended early left. */
        const val STALE_PART_MS = 6L * 60 * 60 * 1000

        /** The new file of a book, written in its folder before it takes its place: `.<book>.<nanos>.part`. */
        private val PART = Regex("""^\..+\.\d+\.part$""")

        /** Where in [dir] the new file of the book named [name] is written before it takes its place. */
        fun partIn(dir: File, name: String) = File(dir, ".${FileUtils.aside(name)}.${System.nanoTime()}.part")

        /** Deletes from [dir] new files ([PART]) that runs ending early (the app stopped) left there [STALE_PART_MS] ago or more. */
        fun sweep(dir: File, now: Long = System.currentTimeMillis()) {
            dir.listFiles { f -> f.isFile && PART.matches(f.name) && now - f.lastModified() >= STALE_PART_MS }?.forEach { it.delete() }
        }

        /** True when [a] and [b] seem on one volume: of the same size, as the shared storage and the app's own files are; or one store. */
        fun sameVolume(a: File, b: File): Boolean =
            a.totalSpace == b.totalSpace || runCatching { Files.getFileStore(a.toPath()) == Files.getFileStore(b.toPath()) }.getOrDefault(false)
        private const val WAIT_MS = 200L

        /** Converting's share of the progress, in percent; of the rest packing takes two thirds, the check the last. */
        const val CONVERT_SHARE = 85

        private fun crcOf(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value

        /** Seconds since [start], a [System.nanoTime]. */
        private fun seconds(start: Long): Double = (System.nanoTime() - start) / 1e9

        /** True when [entries], a book's files, hold archives the reader opens as part of the book: not hidden, empty or litter. */
        fun holdsArchives(entries: List<ArchiveEntry>): Boolean = entries.any { Formats.isArchiveName(it.path) && !ArchiveJunk.isJunk(it.path, it.size) }

        /**
         * The places among [files] (path, size) of the book's pages, in the book's order: as
         * the reader lists them, images by name in natural order, litter left out.
         */
        fun pagesOf(files: List<Pair<String, Long>>): List<Int> =
            files.indices.filter { !ArchiveJunk.isJunk(files[it].first, files[it].second) && Formats.isImageName(files[it].first) }
                .sortedWith(compareBy(NaturalOrder) { files[it].first })
    }
}
