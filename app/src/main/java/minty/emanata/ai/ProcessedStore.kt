package minty.emanata.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import minty.emanata.compact.LibJxl
import minty.emanata.data.FreeSpace
import minty.emanata.data.Library
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.Cancellation
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.JxlPages
import minty.emanata.reader.LeasedDetail
import minty.emanata.reader.PageDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Scaling
import minty.emanata.reader.Target
import minty.emanata.util.CacheFiles
import minty.emanata.util.Traces
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** How processed pages are kept on disk: losslessly, as files ending [ext]. */
interface PageCodec {
    val ext: String

    /** [page], opaque, as a file's bytes; null when it cannot be written. */
    fun encode(page: Bitmap): ByteArray?

    /** The [width] x [height] page in [bytes]; null when they do not hold one that size. [urgent]: someone waits on it. */
    fun decode(bytes: ByteArray, width: Int, height: Int, urgent: Boolean = false): Bitmap?

    /** The width and height of the page whose file starts with [head]; null when it does not tell them. */
    fun size(head: ByteArray): IntArray?

    companion object {
        /** Lossless JPEG XL where libjxl loads, else PNG. */
        val best: PageCodec by lazy { if (JxlPageCodec.available) JxlPageCodec else PngPageCodec }
    }
}

/**
 * Lossless JPEG XL at effort 1, libjxl's fast lossless path: written in a fraction of PNG's
 * time, read back with the reader's own JPEG XL decoder ([JxlPages]).
 */
object JxlPageCodec : PageCodec {
    override val ext = ".jxl"

    /** libjxl's fastest effort: its dedicated lossless path. */
    private const val EFFORT = 1

    /** True when libjxl loads as the release our binding was built against, and the reader decodes JPEG XL natively. */
    val available: Boolean by lazy { runCatching { LibJxl.available && JxlPages.enabled }.getOrDefault(false) }

    /** Null too while the Java heap has no room for [page]'s RGB copy ([roomFor]): a large zoom detail is not kept rather than risking the app. */
    override fun encode(page: Bitmap): ByteArray? =
        if (!roomFor(page.width.toLong() * page.height * 3)) null else LibJxl.encode(rgbOf(page), page.width, page.height, 3, 8, null, EFFORT)

    /** True when [bytes] take at most half of what the Java heap of [runtime] can still grow by. */
    internal fun roomFor(bytes: Long, runtime: Runtime = Runtime.getRuntime()): Boolean =
        bytes <= (runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())) / 2

    /** Rows of [page] read at a time by [rgbOf]. */
    private const val ROWS = 64

    /**
     * [page]'s pixels as packed 8-bit RGB, read [ROWS] rows at a time, so the only large
     * buffer is the result (3 bytes a pixel, not another 4 for a whole RGBA copy).
     */
    internal fun rgbOf(page: Bitmap): ByteArray {
        val w = page.width
        val h = page.height
        val rgb = ByteArray(w * h * 3)
        val rows = IntArray(w * minOf(ROWS, h))
        var o = 0
        var y = 0
        while (y < h) {
            val n = minOf(ROWS, h - y)
            page.getPixels(rows, 0, w, 0, y, w, n)
            for (i in 0 until w * n) {
                val c = rows[i]
                rgb[o] = (c shr 16).toByte()
                rgb[o + 1] = (c shr 8).toByte()
                rgb[o + 2] = c.toByte()
                o += 3
            }
            y += n
        }
        return rgb
    }

    override fun decode(bytes: ByteArray, width: Int, height: Int, urgent: Boolean): Bitmap? = JxlPages.decode(bytes, width, height, urgent = urgent)

    override fun size(head: ByteArray): IntArray? = ImageHeaders.jxlSize(head)
}

/** PNG through the platform: slower, but everywhere. */
object PngPageCodec : PageCodec {
    override val ext = ".png"

    override fun encode(page: Bitmap): ByteArray? =
        ByteArrayOutputStream().use { out -> if (page.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null }

    override fun decode(bytes: ByteArray, width: Int, height: Int, urgent: Boolean): Bitmap? =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, DECODE)?.takeIf { it.width == width && it.height == height }

    override fun size(head: ByteArray): IntArray? = ImageHeaders.pngSize(head)

    private val DECODE = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
}

/**
 * Pages processed by AI ([AiPages.chain]) on disk under [dir], one file per page at the size
 * it shows, named after the book ([CacheFiles.nameOf]) so [forget] finds all of one book's,
 * and a hash of its key ([keyOf]): the book, page, size and crop shown, the chain with its
 * models' versions, and which of its models ran, so nothing stale is ever read. Beside a page,
 * its zoom detail ([putDetail]): the models' output at full size, as the reader kept it, for
 * books zoomed in ([zoomed]). Kept under [maxBytes], and a tenth of the
 * space it and the free space take together ([limit]), by dropping the least recently read
 * first, zoom details within [DETAIL_SHARE] of that, farthest from their book's bookmark first
 * ([marks], [reading]), every [trimEvery] writes, every detail written and at startup. Writes
 * run on [writer], off the AI thread; a file appears whole or not at all.
 */
class ProcessedStore(
    val dir: File,
    private val codec: PageCodec = PageCodec.best,
    private val writer: Executor = WRITER,
    private val maxBytes: Long = MAX_BYTES,
    private val trimEvery: Int = TRIM_EVERY,
    /** Each book's bookmark as the library keeps it: its page by its files' prefix ([CacheFiles.prefixOf]); see [marksOf]. */
    private val marks: () -> Map<String, Int> = { emptyMap() }
) {
    /** Keys handed to [put] whose file is not written yet, and those of details ([detailKeyOf]). */
    private val pending: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** Details handed to [putDetail] and not written yet, each holding its bitmap meanwhile. */
    private val detailWrites = AtomicInteger()

    /** The page each book is read at now ([reading]), by its files' prefix: ahead of [marks]. */
    private val live = ConcurrentHashMap<String, Int>()

    /** Books known zoomed in ([markZoomed]), by their files' prefix. */
    private val zoomedBooks: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Says the book keyed [book] is read at its page [index] (its own numbering): details nearest it are trimmed last. */
    fun reading(book: String, index: Int) {
        live[CacheFiles.prefixOf(book, '|')] = index
    }

    /** True once a page of the book keyed [book] was zoomed in ([markZoomed]), in this run or before: its details are written. */
    fun zoomed(book: String): Boolean {
        val prefix = CacheFiles.prefixOf(book, '|')
        if (prefix in zoomedBooks) return true
        return zoomedFileOf(prefix).isFile.also { if (it) zoomedBooks += prefix }
    }

    /** Remembers that a page of the book keyed [book] was zoomed in ([zoomed]); written in the background, again where the cache was cleared since. */
    fun markZoomed(book: String) {
        val prefix = CacheFiles.prefixOf(book, '|')
        zoomedBooks += prefix
        writer.execute {
            runCatching {
                dir.mkdirs()
                zoomedFileOf(prefix).createNewFile()
            }
        }
    }

    private fun zoomedFileOf(prefix: String) = File(dir, prefix + ZOOMED_SUFFIX)

    /** True when [key] has a page, written or on its way. */
    fun has(key: String): Boolean = key in pending || fileOf(key).isFile

    /** True when [key] has a zoom detail, written or on its way. */
    fun hasDetail(key: String): Boolean = detailKeyOf(key) in pending || detailFileOf(key).isFile

    /**
     * Stores [detail], the zoom detail of [key]'s page, in the background, holding it ([LeasedDetail.lease])
     * until written. Skipped, as a write that fails, while [MAX_DETAIL_WRITES] are waiting:
     * each holds a large bitmap. Replaces the detail stored for [key].
     */
    fun putDetail(key: String, detail: LeasedDetail) {
        val pend = detailKeyOf(key)
        if (detailWrites.incrementAndGet() > MAX_DETAIL_WRITES || !pending.add(pend)) {
            detailWrites.decrementAndGet()
            return
        }
        if (!detail.lease()) {
            pending.remove(pend)
            detailWrites.decrementAndGet()
            return
        }
        writer.execute {
            try {
                write(detailFileOf(key), detail.bitmap, "processed detail write")
                trimNow()
            } finally {
                detail.release()
                pending.remove(pend)
                detailWrites.decrementAndGet()
            }
        }
    }

    /**
     * [key]'s zoom detail, read from disk at its first render, reduced evenly to [maxBytes] if
     * larger; null when none is stored or its file does not say its size. Reads only the file's
     * first bytes here.
     */
    fun detail(key: String, maxBytes: Long): PageDetail? {
        val file = detailFileOf(key)
        if (!file.isFile) return null
        val head = runCatching { headOf(file) }.getOrNull() ?: return null
        val size = codec.size(head)
        if (size == null || size[0] <= 0 || size[1] <= 0) {
            file.delete()
            return null
        }
        return StoredDetail(file, codec, size[0], size[1], maxBytes)
    }

    /**
     * The [width] x [height] page stored for [key]; null when there is none or it does not read,
     * its file deleted then. Blocking; throws [CancellationException] once its caller is canceled ([Cancellation]).
     */
    fun get(key: String, width: Int, height: Int): Bitmap? {
        val file = fileOf(key)
        if (!file.isFile) return null
        val bitmap = Traces.section("processed read") {
            try {
                codec.decode(file.readBytes(), width, height)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                null
            }
        }
        if (bitmap == null) {
            file.delete()
            return null
        }
        bitmap.setHasAlpha(false)
        writer.execute { CacheFiles.touch(file) }
        return bitmap
    }

    /** Stores [page] for [key] in the background; [page] is only read, never recycled, so it may show meanwhile. */
    fun put(key: String, page: Bitmap) {
        if (!pending.add(key)) return
        writer.execute {
            try {
                write(fileOf(key), page)
                if (WRITES.incrementAndGet() % trimEvery == 0) trimNow()
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun write(file: File, page: Bitmap, trace: String = "processed write") {
        if (page.isRecycled) return
        val bytes = Traces.section(trace) { runCatching { codec.encode(page) }.getOrNull() } ?: return
        val part = File(file.path + PART_SUFFIX)
        runCatching {
            file.parentFile?.mkdirs()
            part.writeBytes(bytes)
            if (!part.renameTo(file)) part.delete()
        }.onFailure { part.delete() }
    }

    /** Each book's bookmark by its files' prefix as [trim] ranks details now: the library's ([marks]), then the pages read now ([reading]). */
    internal fun bookmarks(): Map<String, Int> = runCatching(marks).getOrDefault(emptyMap()) + live

    /** [trim] of this store, with the bookmarks as read now. */
    private fun trimNow() = trim(dir, maxBytes, marks = bookmarks())

    private fun fileOf(key: String) = File(dir, CacheFiles.nameOf(key, key, ends = '|') + codec.ext)

    /** The file of [key]'s zoom detail: its page's name, its page number ([indexOf]) and [DETAIL_MARK]. */
    private fun detailFileOf(key: String) =
        File(dir, CacheFiles.nameOf(key, key, ends = '|') + indexOf(key)?.let { ".$it" }.orEmpty() + DETAIL_MARK + codec.ext)

    private fun detailKeyOf(key: String) = key + DETAIL_MARK

    companion object {
        private const val DIR = "ai-pages"
        private const val PART_SUFFIX = ".part"
        private const val STALE_PART_MS = 10L * 60 * 1000

        /** What a zoom detail's file name has after its page's name and number, before the extension. */
        internal const val DETAIL_MARK = ".full"

        /** The name of a book's mark that it was zoomed in ([markZoomed]), after its files' prefix. */
        internal const val ZOOMED_SUFFIX = "-zoomed"

        /**
         * The page number in a key made by [keyOf]: the field after its book key, "id:<hex>", or
         * "<path>|<length>|<modified>" for a book whose ID was not read (BookIds.keyOf); null when it holds none.
         */
        private fun indexOf(key: String): Int? =
            (if (key.startsWith(ID_KEY)) null else NO_ID_KEY.find(key)?.groupValues?.get(1)?.toIntOrNull())
                ?: key.substringAfter('|', "").substringBefore('|').toIntOrNull()

        private const val ID_KEY = "id:"

        /** A book key without an ID (BookIds.keyOf) and the page number after it, at the start of a key. */
        private val NO_ID_KEY = Regex("""^.*?\|\d+\|-?\d+\|(\d+)\|""")

        /** Each book's bookmark in [library], in its own page numbering, by its files' prefix ([CacheFiles.prefixOf]): for [marks]. */
        fun marksOf(library: Library): Map<String, Int> {
            val hidden = library.hiddenAll().byId
            return library.history().associate { it.id.hex to HiddenPages.toBook(it.page, hidden[it.id].orEmpty()) }
        }

        /** [trim] of the store in [cacheDir] at startup, details ranked by the bookmarks in [library] ([marksOf]); by none if it does not read. */
        fun trimIn(cacheDir: File, library: () -> Library, maxBytes: Long = MAX_BYTES, free: Long = freeOn(dirIn(cacheDir))) =
            trim(dirIn(cacheDir), maxBytes, free = free, marks = runCatching { marksOf(library()) }.getOrDefault(emptyMap()))

        /** The most of the store's limit ([limit]) zoom details take: the pages shown keep the rest. */
        const val DETAIL_SHARE = 0.5

        /** Zoom details waiting to be written at most ([putDetail]). */
        const val MAX_DETAIL_WRITES = 2

        /** Bytes read of a detail's file to learn its size ([PageCodec.size]). */
        private const val HEAD_BYTES = ImageHeaders.PREFIX_BYTES

        private fun headOf(file: File): ByteArray = file.inputStream().use { s ->
            val head = ByteArray(minOf(HEAD_BYTES.toLong(), file.length()).toInt())
            var n = 0
            while (n < head.size) {
                val r = s.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
            head.copyOf(n)
        }

        /** True when [file] holds a zoom detail ([DETAIL_MARK]). */
        private fun isDetail(file: File): Boolean = file.name.substringBeforeLast('.').endsWith(DETAIL_MARK)

        /** Upper bound of the store on disk: some two hundred pages at a large tablet's size, a few books' worth. */
        const val MAX_BYTES = 1024L * 1024 * 1024

        /** The most of the space it and the free space take together the store keeps. */
        const val FREE_SHARE = 0.1

        /** The store's limit holding [held] bytes with [free] bytes free on its disk: [maxBytes] at most, else [FREE_SHARE] of both. */
        fun limit(held: Long, free: Long, maxBytes: Long = MAX_BYTES): Long = minOf(maxBytes, ((held + free) * FREE_SHARE).toLong())

        /** Writes between trims of a store while the app runs; it is trimmed at startup too. */
        const val TRIM_EVERY = 16

        private val WRITES = AtomicInteger()

        /** One background thread writes every store's pages. */
        private val WRITER: Executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ai-page-writer").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

        fun dirIn(cacheDir: File) = File(cacheDir, DIR)

        /**
         * Key of page [index], stored as [entry] (null when unnamed), of book [book] (its Book
         * ID key), made for [target] at [width] x [height] by the chain [signature] names
         * running [run]: the models that ran ([AiPages.runKey]), or where they are not known
         * before the page's decode, the thresholds that decide them ([AiPages.handles]).
         */
        fun keyOf(book: String, index: Int, entry: String?, target: Target, width: Int, height: Int, signature: String, run: String): String =
            "$book|$index|${entry.orEmpty()}|${width}x$height|$target|$signature|$run"

        /**
         * Keeps [dir] under [maxBytes] and its [limit] with [free] bytes free, least recently
         * read first, zoom details within [DETAIL_SHARE] of it first, farthest from their book's
         * bookmark in [marks] first ([distance]); details whose page is gone or whose name holds
         * no page number, and partial writes left by an earlier run, go too. Books' zoomed marks stay.
         */
        fun trim(
            dir: File, maxBytes: Long = MAX_BYTES, now: Long = System.currentTimeMillis(), free: Long = freeOn(dir),
            marks: Map<String, Int> = emptyMap()
        ) {
            val files = dir.listFiles() ?: return
            files.filter { it.name.endsWith(PART_SUFFIX) && it.lastModified() < now - STALE_PART_MS }.forEach { it.delete() }
            val held = files.sumOf { if (it.isFile) it.length() else 0L }
            val limit = limit(held, free, maxBytes)
            trimDetails(files.filter { it.isFile && isDetail(it) }, (limit * DETAIL_SHARE).toLong(), marks)
            CacheFiles.trim(dir, limit) { it.name.endsWith(PART_SUFFIX) || it.name.endsWith(ZOOMED_SUFFIX) }
            dir.listFiles()?.filter { it.isFile && isDetail(it) && (!pageOf(it).isFile || detailIndexOf(it) == null) }?.forEach { it.delete() }
        }

        /**
         * Deletes [details] until those left take at most [maxBytes] on disk: farthest from their
         * book's bookmark in [marks] first ([distance]), least recently read first among equals.
         */
        private fun trimDetails(details: List<File>, maxBytes: Long, marks: Map<String, Int>) {
            runCatching {
                class Used(val file: File, val bytes: Long, val at: Long, val far: Int)
                val used = details.map {
                    Used(it, CacheFiles.onDisk(it), it.lastModified(), distance(detailIndexOf(it), marks[it.name.substringBefore('-')]))
                }
                var total = used.sumOf { it.bytes }
                for (u in used.sortedWith(compareByDescending<Used> { it.far }.thenBy { it.at })) {
                    if (total <= maxBytes) break
                    if (u.file.delete()) total -= u.bytes
                }
            }
        }

        /**
         * How far page [index] is from its book's bookmark [mark], as the details kept are ranked:
         * nearest first, a page after the bookmark before the one as far before it; unknown farthest.
         */
        internal fun distance(index: Int?, mark: Int?): Int {
            if (index == null || mark == null) return Int.MAX_VALUE
            val d = index.toLong() - mark
            return (if (d > 0) 2 * d - 1 else -2 * d).coerceAtMost(Int.MAX_VALUE - 1L).toInt()
        }

        /** The page number in a zoom detail's [file] name ([detailFileOf]); null for none. */
        private fun detailIndexOf(file: File): Int? = file.name.substringBeforeLast('.').removeSuffix(DETAIL_MARK).substringAfterLast('.', "").toIntOrNull()

        /** The page file a zoom detail's [file] belongs to. */
        private fun pageOf(file: File): File = File(file.parentFile, file.name.replace(DETAIL_NAME, "."))

        /** A zoom detail's page number and [DETAIL_MARK] in its file name, with the dot before the extension. */
        private val DETAIL_NAME = Regex("""(\.\d+)?${Regex.escape(DETAIL_MARK)}\.""")

        /** Bytes free to the app on [dir]'s disk; unknown counts as plenty. */
        private fun freeOn(dir: File): Long = FreeSpace.now(dir).takeIf { it > 0 } ?: Long.MAX_VALUE / 4

        /** Deletes the processed pages in [dir] of the books whose files' prefix [goes] ([CacheFiles.forget]). */
        fun forget(dir: File, goes: (String) -> Boolean) = CacheFiles.forget(dir, goes = goes)

        fun clear(dir: File) {
            runCatching { dir.deleteRecursively() }
        }
    }
}

/**
 * A zoom detail kept on disk ([ProcessedStore.detail]): the [width] x [height] page in [file],
 * read at its first render, reduced evenly to [maxBytes] if larger ([AiPages.reduced]), and held
 * until [release]d. A file that does not read is deleted and the render fails; one stopped
 * midway is read again at the next.
 */
internal class StoredDetail(
    private val file: File,
    private val codec: PageCodec,
    private val width: Int,
    private val height: Int,
    private val maxBytes: Long
) : PageDetail {
    private var page: BitmapDetail? = null
    private var released = false

    /** What it holds once read, counted from the start so the detail budget sees it before the read. */
    override val byteCount: Long = AiPages.reducedSize(width, height, maxBytes).let { (w, h) -> w.toLong() * h * 4 }

    override fun render(region: Region, width: Int, height: Int, linear: Boolean, scaling: Scaling): Bitmap =
        loaded(linear).render(region, width, height, linear, scaling)

    @Synchronized
    private fun loaded(linear: Boolean): BitmapDetail {
        page?.let { return it }
        check(!released) { "zoom detail read after its release" }
        val bitmap = Traces.section("processed detail read") { codec.decode(file.readBytes(), width, height, urgent = true) }
        if (bitmap == null) {
            file.delete()
            throw IOException("zoom detail ${file.name} does not read")
        }
        bitmap.setHasAlpha(false)
        CacheFiles.touch(file)
        return BitmapDetail(AiPages.reduced(bitmap, maxBytes, linear)).also { page = it }
    }

    @Synchronized
    override fun release() {
        released = true
        page?.release()
        page = null
    }
}
