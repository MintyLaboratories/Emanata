package minty.emanata.debug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlCompressionOption
import minty.emanata.R
import minty.emanata.ai.AiPicks
import minty.emanata.ai.ModelStore
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.AndroidImages
import minty.emanata.compact.CompactWorkers
import minty.emanata.compact.FlatNames
import minty.emanata.compact.JxlVersion
import minty.emanata.compact.LibJxl
import minty.emanata.compact.LossyJxl
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.compact.Pixels
import minty.emanata.compact.Png
import minty.emanata.compact.UpscalePage
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PreviewStore
import minty.emanata.ui.FileActions
import minty.emanata.ui.FileJobs
import minty.emanata.ui.OutcomeNotices
import minty.emanata.ui.TimeText
import minty.emanata.ui.UpscaleBook
import minty.emanata.util.Formats
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Debug builds only: checks compaction on the device, in the app's own process (its
 * library). Only the shell may start it:
 *
 * `adb shell am start-foreground-service -n <package>/minty.emanata.debug.CompactCheckService --es do <what> ...`
 *
 * - `selftest`: libjxl through the JNI binding, each page route on made-up pages, and what lossless
 *   and lossy encoding take in time, size and memory;
 * - `extract --es path <book> --es out <dir>`: every page of a book into a folder, by its file name;
 * - `rebuild --es path <book or folder> [--ez compatible true] [--ez inplace true]`: Compact
 *   (or Make compatible) each book as the ⋮ menu does, timed one by one;
 * - `compare --es path <cbz> --es out <dir>`: each JPEG page of a book against the file of its name in a folder, byte for byte;
 * - `estimate --es path <book or folder> --es how compact|compatible|repack|pack|pack-compacted [--ez inplace true]`: the
 *   books (or, to pack, the subfolders) estimated as the Convert dialog does, then run as one queued operation, the
 *   time left logged every few seconds and the actual time at the end;
 * - `upscale --es path <book or folder of images> [--es models <id,id>] [--es over none|main|<id>] [--ez inplace true] [--ei stop <n>]`:
 *   Upscale it as confirmed in the sheet, with its own models unless given, canceled once n pages are
 *   made; each pause, the most memory held for each page, then whether the new book is as it should be.
 *   Each page's times and bytes are under "UpscaleWork";
 * - `upscaled --es path <book> [--es models <id,id>] [--es over ...]`: follows the run going on, as after the app was stopped
 *   and opened again, then checks its new file beside the book likewise.
 *
 * Results go to the log under "CompactCheck", ending with "done".
 */
class CompactCheckService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val what = intent?.getStringExtra("do")
        val path = intent?.getStringExtra("path")
        val out = intent?.getStringExtra("out")
        val compatible = intent?.getBooleanExtra("compatible", false) == true
        val inPlace = intent?.getBooleanExtra("inplace", false) == true
        val how = intent?.getStringExtra("how")
        val models = intent?.getStringExtra("models")?.split(',').orEmpty()
        val over = intent?.getStringExtra("over") ?: Prefs.AI_NONE
        val stop = intent?.getIntExtra("stop", 0) ?: 0
        thread(name = "compact-check") {
            try {
                when (what) {
                    "selftest" -> selfTest()
                    "extract" -> extract(File(path!!), File(out!!))
                    "rebuild" -> rebuild(File(path!!), compatible, inPlace)
                    "compare" -> compare(File(path!!), File(out!!))
                    "estimate" -> estimate(File(path!!), how ?: "compact", inPlace)
                    "upscale" -> upscale(File(path!!), models, over, inPlace, stop)
                    "upscaled" -> upscaled(File(path!!), models, over)
                    else -> log("unknown: $what")
                }
            } catch (t: Throwable) {
                log("failed: ${t.javaClass.simpleName}: ${t.message}")
                Log.w(TAG, t)
            } finally {
                log("done")
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun selfTest() {
        log("libjxl ${LibJxl.version}, workers ${CompactWorkers.max()} of ${Runtime.getRuntime().availableProcessors()} cores")
        check(JxlVersion.matches(LibJxl.version)) { "libjxl ${LibJxl.version} is not the ${JxlVersion.MAJOR}.${JxlVersion.MINOR} release the binding is compiled against" }
        log("libjxl matches the binding's headers: ${LibJxl.available}")
        val pages = PageWork(LibJxl, AndroidImages)
        val color = picture(1200, 1700, gray = false, alpha = false)
        val gray = picture(1200, 1700, gray = true, alpha = false)
        val clear = picture(800, 600, gray = false, alpha = true)

        val jpeg = compress(color, Bitmap.CompressFormat.JPEG, 90)
        var t = System.nanoTime()
        val jxl = pages.compact(jpeg)
        log("jpeg ${jpeg.size} -> ${jxl?.ext} ${jxl?.bytes?.size} in ${ms(t)} ms")
        t = System.nanoTime()
        val back = jxl?.let { pages.compatible(it.bytes) }
        log("  back: ${back?.ext}, same bytes: ${back?.bytes?.contentEquals(jpeg)} in ${ms(t)} ms")

        for ((name, bitmap) in listOf("color" to color, "gray" to gray, "alpha" to clear)) {
            val png = compress(bitmap, Bitmap.CompressFormat.PNG, 100)
            t = System.nanoTime()
            val made = pages.compact(png)
            log("png $name ${png.size} -> ${made?.ext} ${made?.bytes?.size} in ${ms(t)} ms")
            val original = AndroidImages.decode(png)
            t = System.nanoTime()
            val webp = made?.let { pages.compatible(it.bytes) }
            log("  back: ${webp?.ext} ${webp?.bytes?.size}, same pixels: ${original?.same(webp?.let { AndroidImages.decode(it.bytes) })} in ${ms(t)} ms")
            val repacked = made?.let { pages.compact(it.bytes) }
            log("  recompressed: ${repacked?.bytes?.size ?: "kept"}")
        }

        // A PNG with a color profile: its samples and profile kept as they are.
        val icc = LibJxl.encode(ByteArray(64 * 48 * 3) { it.toByte() }, 64, 48, 3, 8, null, 1)?.let { LibJxl.iccOfPixels(it) }
        val stored = Png.decode(compress(clear, Bitmap.CompressFormat.PNG, 100))?.let { Pixels(it.width, it.height, it.channels, 8, it.data) }
        if (icc != null && stored != null) {
            val made = pages.compact(Png.encode(stored, icc))
            log(
                "png with profile -> ${made?.ext}, profile kept: ${made?.let { LibJxl.iccOfPixels(it.bytes) }?.contentEquals(icc)}, " +
                    "same samples: ${made?.let { LibJxl.decode(it.bytes, stored.channels, 8) }?.contentEquals(stored.data)}"
            )
        }

        // 16 bits: a PNG of 16 bits back.
        val deep = ByteArray(300 * 200 * 3 * 2) { (it * 7 + it / 600).toByte() }
        val deepJxl = LibJxl.encode(deep, 300, 200, 3, 16, null, 7)
        val deepBack = deepJxl?.let { pages.compatible(it) }
        log("16-bit jxl ${deepJxl?.size} -> ${deepBack?.ext}, same: ${Png.decode(deepBack?.bytes ?: ByteArray(0))?.data?.contentEquals(deep)}")

        // A lossy JPEG XL from elsewhere.
        val lossy = JxlCoder.encode(color, compressionOption = JxlCompressionOption.LOSSY, quality = 80)
        val info = LibJxl.info(lossy)
        val lossyBack = pages.compatible(lossy)
        log("lossy jxl ${lossy.size} (original profile ${info?.originalProfile}) -> ${lossyBack?.ext} ${lossyBack?.bytes?.size}, reencoded ${lossyBack?.reencoded}")
        val jpegBack = jxl?.let { LibJxl.reconstruct(pages.compact(it.bytes)?.bytes ?: it.bytes) }
        log("repack keeps the JPEG: ${jpegBack?.contentEquals(jpeg)}")

        for (inGray in listOf(false, true)) lossless(picture(2000, 3000, inGray, alpha = false))
        for (inGray in listOf(false, true)) {
            lossy(picture(3000, 4500, inGray, alpha = false), inGray)
            lossy(picture(4600, 6900, inGray, alpha = false), inGray)
        }
    }

    /** What libjxl's faster-decoding tier costs and gains on a lossless page. */
    private fun lossless(page: Bitmap) {
        val pixels = PageWork.reduced(AndroidImages.decode(compress(page, Bitmap.CompressFormat.PNG, 100)) ?: return log("page not decoded"))
        val files = listOf(0, PageWork.TIER_LOSSLESS).map { tier ->
            tier to (LibJxl.encode(pixels.data, pixels.width, pixels.height, pixels.channels, 8, null, PageWork.EFFORT_LOSSLESS, tier) ?: return log("lossless tier $tier failed"))
        }
        val times = files.map { LongArray(DECODES) }
        var same = true
        for (n in 0 until DECODES) {
            files.forEachIndexed { i, (_, jxl) ->
                val t = System.nanoTime()
                val back = LibJxl.decode(jxl, pixels.channels, 8)
                times[i][n] = ms(t)
                same = same && back.contentEquals(pixels.data)
            }
        }
        val sizes = files.withIndex().joinToString { (i, f) -> "tier ${f.first} ${f.second.size} bytes in ${times[i].sorted()[DECODES / 2]} ms" }
        log("lossless ${pixels.width}x${pixels.height}x${pixels.channels}, decoded on one thread: $sizes; same pixels: $same")
    }

    /** An upscaled page's encode at a few efforts: time, size, the native memory it takes on top of the page, and how far it decodes from the page. */
    private fun lossy(page: Bitmap, gray: Boolean) {
        for (effort in listOf(5, LossyJxl.EFFORT)) {
            val before = Debug.getNativeHeapAllocatedSize()
            val peak = AtomicLong()
            val watching = AtomicBoolean(true)
            val watcher = thread(name = "compact-check-memory") {
                while (watching.get()) {
                    peak.accumulateAndGet(Debug.getNativeHeapAllocatedSize() - before, ::maxOf)
                    Thread.sleep(MEMORY_EVERY_MS)
                }
            }
            var t = System.nanoTime()
            val jxl = LibJxl.encodeLossy(page, gray, LossyJxl.QUALITY, effort, LossyJxl.TIER)
            val encoded = ms(t)
            watching.set(false)
            watcher.join()
            t = System.nanoTime()
            val difference = jxl?.let { LibJxl.difference(it, page) }
            val info = jxl?.let { LibJxl.info(it) }
            log(
                "lossy ${if (gray) "gray" else "color"} ${page.width}x${page.height} effort $effort: ${jxl?.size} bytes in $encoded ms, " +
                    "native peak ${peak.get() / 1_000_000} MB, decoded ${info?.width}x${info?.height}x${info?.channels} in ${ms(t)} ms, mean difference %.2f".format(difference ?: -1.0)
            )
        }
        val t = System.nanoTime()
        log("  as Upscale keeps it: ${LossyJxl(LibJxl).encode(page, gray)?.size} bytes in ${ms(t)} ms")
        page.recycle()
    }

    /** A made-up page: slopes under a grain of 2 levels each way, as a scan has. */
    private fun picture(width: Int, height: Int, gray: Boolean, alpha: Boolean): Bitmap {
        val grain = Random(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val g = grain.nextInt(-2, 3)
                val v = (((x * 255 / width + y * 64 / height) and 0xFF) + g).coerceIn(0, 255)
                val a = if (alpha) (y * 255 / height) else 255
                row[x] = if (gray) Color.argb(a, v, v, v) else Color.argb(a, v, (y * 255 / height + g).coerceIn(0, 255), ((((x + y) / 7) and 0xFF) + g).coerceIn(0, 255))
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        return bitmap
    }

    private fun compress(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray =
        ByteArrayOutputStream().also { bitmap.compress(format, quality, it) }.toByteArray()

    private fun extract(book: File, out: File) {
        out.mkdirs()
        var n = 0
        var bytes = 0L
        ArchiveReader.open(book, "UTF-8")!!.use { reader ->
            for (entry in reader.entries) {
                if (!Formats.isImageName(entry.path)) continue
                val name = FlatNames.baseName(entry.path)
                reader.read(entry) { input -> File(out, name).outputStream().use { input.copyTo(it) } }
                n++
                bytes += entry.size
            }
        }
        log("extracted $n pages, $bytes bytes")
    }

    private fun rebuild(path: File, compatible: Boolean, inPlace: Boolean) {
        val books = if (path.isDirectory) path.listFiles().orEmpty().filter { it.isFile && Formats.isArchiveName(it.name) }.sortedBy { it.name } else listOf(path)
        val jobs = FileJobs(this, Library(this), Prefs(this))
        val all = System.nanoTime()
        var before = 0L
        var after = 0L
        for ((i, book) in books.withIndex()) {
            val size = book.length()
            val chosen = jobs.look(listOf(book.absolutePath))
            val t = System.nanoTime()
            val outcome = jobs.rebuild(listOf(book.absolutePath), compatible, inPlace, false, chosen, Quiet)
            val took = ms(t)
            val done = outcome as? FileWork.Outcome.Done
            val made = done?.path?.let { File(it) }
            val newSize = made?.length() ?: size
            before += size
            after += newSize
            log(
                "book ${i + 1} of ${books.size}: ${if (done != null) "done" else outcome.javaClass.simpleName} in $took ms, " +
                    "$size -> $newSize bytes (${if (size > 0) "%.1f".format(100.0 * newSize / size) else "-"}%), " +
                    "saved ${done?.summary?.saved}, unchanged ${done?.summary?.unchanged}, reencoded ${done?.summary?.reencoded?.values?.sumOf { it.size }}, " +
                    "not converted ${done?.summary?.failedPages}" +
                    ((outcome as? FileWork.Outcome.Failed)?.error?.let { ", error ${it.javaClass.simpleName}: ${it.message}" } ?: "")
            )
        }
        log("all ${books.size} books in ${ms(all)} ms: $before -> $after bytes")
    }

    private fun estimate(path: File, how: String, inPlace: Boolean) {
        val jobs = FileJobs(this, Library(this), Prefs(this))
        val pack = how.startsWith("pack")
        val items = when {
            !path.isDirectory -> listOf(path)
            pack -> path.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            else -> path.listFiles().orEmpty().filter { it.isFile && Formats.isArchiveName(it.name) }.sortedBy { it.name }
        }.map { it.absolutePath }
        if (items.isEmpty()) return log("nothing to $how")
        val rebuild = when (how) {
            "compatible" -> FileJobs.Rebuild.COMPATIBLE
            "repack" -> FileJobs.Rebuild.REPACK
            else -> FileJobs.Rebuild.COMPACT
        }
        val t = System.nanoTime()
        val forecast = if (pack) jobs.forecastPack(items, how == "pack-compacted") else jobs.forecast(items, rebuild)
        val plan = forecast.get()
        val away = plan.sum() * ConvertRates.slowdown()
        log("estimate $how of ${items.size} in ${ms(t)} ms: %.1f s, away %.1f s (%s); per book %s".format(plan.sum(), away, TimeText.takes(this, plan.sum(), away), plan.joinToString { "%.1f".format(it) }))
        val chosen = jobs.look(items)
        val name = File(items.first()).name
        val kind = if (pack) FileWork.Kind.PACK else rebuild.kind
        val started = System.nanoTime()
        val id = if (pack) {
            val plans = items.map { FileJobs.PackPlan(it, File(it).name + ".cbz") }
            FileWork.start(kind, name, items.size) { p -> jobs.pack(plans, how == "pack-compacted", chosen, p) }
        } else {
            FileWork.start(kind, name, items.size) { p -> jobs.rebuild(items, rebuild, inPlace, false, chosen, p, forecast) }
        }
        var logged = 0L
        while (true) {
            // A library screen in front acknowledges the outcome itself.
            val status = FileWork.operations.value.firstOrNull { it.id == id }
            val outcome = status?.outcome
            if (status == null || outcome != null) {
                FileWork.acknowledge(id)
                OutcomeNotices.told(this, id)
                log("actual $how: %.1f s, estimated %.1f s; %s".format((System.nanoTime() - started) / 1e9, plan.sum(), outcome?.javaClass?.simpleName ?: "told"))
                break
            }
            val at = System.nanoTime() - started
            if (at - logged >= LOG_EVERY_MS * 1_000_000) {
                logged = at
                status.secondsLeft(FileWork.clock())?.let {
                    val where = if (FileWork.inFront()) "front" else "away"
                    log("at %.0f s ($where): item %d of %d, %.0f%%, left %.1f s (%s)".format(at / 1e9, status.index + 1, status.count, 100 * (status.fraction ?: 0f), it, TimeText.left(this, it)))
                }
            }
            Thread.sleep(POLL_MS)
        }
        log("rates:\n" + ConvertRates.get(this).encode())
    }

    /** [path] as Upscale takes it, its pages read, and the chain of [models] and [over], its own without any; null, said, when a model is not there. */
    private fun toUpscale(jobs: FileJobs, path: File, models: List<String>, over: String): Pair<UpscaleBook, UpscaleChain>? {
        val item = listOf(path.absolutePath)
        val book = (if (path.isDirectory) jobs.upscales.look(emptyList(), item) else jobs.upscales.look(item, emptyList())).single().let(jobs.upscales::read)
        val chain = if (models.isEmpty()) book.chain(Prefs(this)) else UpscaleChain.of(models, over)
        val store = ModelStore.of(this)
        if (chain != null && chain.models.all(store::installed)) return book to chain
        log("not known or not downloaded: ${chain?.models?.filterNot(store::installed)?.joinToString { it.id } ?: models}")
        return null
    }

    private fun upscale(path: File, models: List<String>, over: String, inPlace: Boolean, stopAfter: Int) {
        val jobs = FileJobs(this, Library(this), Prefs(this))
        val (book, chain) = toUpscale(jobs, path, models, over) ?: return
        val with = FileJobs.Upscale(mapOf(book.path to chain), books = listOf(book))
        val forecast = jobs.upscales.forecast(listOf(book), listOf(chain), with.quality, with.effort, false)
        report("plan", "models" to chain.ids.joinToString(","), "pages" to forecast.pages, "kept" to forecast.kept, "seconds" to forecast.seconds.sum(), "bytes" to (forecast.after ?: -1))
        val folders = if (book.folder) listOf(FileJobs.PackPlan(book.path, path.name + ".cbz", keepFolder = !inPlace)) else emptyList()
        FileActions.startUpscale(jobs, if (book.folder) emptyList() else listOf(book.path), with, inPlace, folders = folders)
        val made = follow(stopAfter) ?: File(path.parentFile, FlatNames.stem(path.name) + if (inPlace) ".cbz" else " (upscaled).cbz")
        if (stopAfter == 0) check(made, book, chain)
    }

    private fun upscaled(path: File, models: List<String>, over: String) {
        val (book, chain) = toUpscale(FileJobs(this, Library(this), Prefs(this)), path, models, over) ?: return
        val made = follow(0) ?: File(path.parentFile, FlatNames.stem(path.name) + " (upscaled).cbz")
        check(made, book, chain)
    }

    /**
     * Reports on the newest Upscale run until it ends: its pauses, and as each page is finished the
     * most native memory held since the one before; canceled once [stopAfter] pages are made (0:
     * never). Gives its new file; null when there is none, or a library screen heard its end first.
     */
    private fun follow(stopAfter: Int): File? {
        val finished = UpscaledPages(UpscaledPages.dirIn(this))
        val id = FileWork.operations.value.lastOrNull { it.kind == FileWork.Kind.UPSCALE }?.id ?: return null.also { log("no Upscale run") }
        val started = System.nanoTime()
        val before = Debug.getNativeHeapAllocatedSize()
        var pages = finished.keys().size
        var made = 0
        var peak = 0L
        var pause: FileWork.Pause? = null
        var pausedAt = 0L
        var pausedMs = 0L
        while (true) {
            peak = maxOf(peak, Debug.getNativeHeapAllocatedSize() - before)
            val status = FileWork.operations.value.firstOrNull { it.id == id }
            if (status?.paused != pause) {
                if (pause == null) pausedAt = System.nanoTime() else pausedMs += ms(pausedAt)
                pause = status?.paused
                report("pause", "why" to (pause?.name ?: "NONE"), "at" to ms(started) / 1000)
            }
            val now = finished.keys().size
            if (now > pages) {
                made += now - pages
                val memory = ProcStats.now(this)
                report("memory", "page" to made, "nativePeakMb" to peak / 1_000_000, "graphicsMb" to memory.graphicsKb / 1024, "pssMb" to memory.pssKb / 1024, "thermal" to memory.thermal)
                peak = 0
                if (stopAfter in 1..made) FileWork.cancel(id)
            }
            pages = now
            val outcome = status?.outcome
            if (status == null || outcome != null) {
                FileWork.acknowledge(id)
                OutcomeNotices.told(this, id)
                val why = (outcome as? FileWork.Outcome.Failed)?.error?.let { "${it.javaClass.simpleName}: ${it.message}" }
                report("end", "outcome" to (outcome?.javaClass?.simpleName ?: "told"), "error" to why, "seconds" to ms(started) / 1000, "paused" to pausedMs / 1000)
                return (outcome as? FileWork.Outcome.Done)?.path?.let(::File)
            }
            Thread.sleep(WATCH_MS)
        }
    }

    /** Reports whether [made] is what upscaling [book] through [chain] makes: each page's size, its mark, AI off, and what a reader need not scan. */
    private fun check(made: File, book: UpscaleBook, chain: UpscaleChain) {
        val pages = ArchiveReader.open(made, "UTF-8")?.use { UpscalePage.readAll(it, LibJxl, whole = false) } ?: return report("check", "file" to false)
        val wrong = book.pages.orEmpty().filterIndexed { i, from ->
            val to = pages.getOrNull(i)
            val run = from.runIn(chain)
            to == null || if (run == null) to.width != from.width || to.height != from.height else to.width.toLong() * to.height != run.output
        }
        val names = pages.map { it.path }
        val key = PreviewStore.bookId(made)
        val sizes = PageSizes(PageSizes.dirIn(cacheDir)).read(key, names).orEmpty()
        val seams = PageSeams(PageSeams.dirIn(cacheDir)).read(key, names)
        val across = seams?.let { s -> s.of(rightToLeft = false).zip(s.of(rightToLeft = true)) }.orEmpty()
        report(
            "check", "file" to true, "bytes" to made.length(), "pages" to pages.size, "expected" to book.pages.orEmpty().size, "wrong" to wrong.joinToString(",") { it.path },
            "mark" to OutputMarks.verified(made, BookIds.xxh3).upscaled, "aiOff" to (BookIds.find(made)?.let(Library(this)::aiPicks) == AiPicks.NONE),
            "sizes" to sizes.count { it != null }, "seams" to across.count { it.first != null }, "joined" to across.count { it.first?.match == true || it.second?.match == true }
        )
    }

    /** Logs [values] as one line of JSON after [what], for `tools/bench/upscale_check.py`. */
    private fun report(what: String, vararg values: Pair<String, Any?>) = log("upscale $what " + JSONObject(values.toMap()))

    private fun compare(book: File, dir: File) {
        var same = 0
        var differ = 0
        var missing = 0
        val seen = HashSet<String>()
        ZipFile(book).use { zip ->
            for (entry in zip.entries()) {
                if (Formats.ext(entry.name) !in setOf("jpg", "jpeg")) continue
                val name = FlatNames.baseName(entry.name)
                seen += name
                val original = File(dir, name)
                if (!original.isFile) {
                    missing++
                    continue
                }
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                if (bytes.contentEquals(original.readBytes())) same++ else differ++
            }
        }
        val unmatched = dir.listFiles().orEmpty().count { it.name !in seen }
        log("compare: $same same, $differ differ, $missing not in the folder, $unmatched in the folder not in the book")
    }

    private object Quiet : FileWork.Progress {
        override val alive: Boolean get() = true

        override fun report(done: Long, total: Long) = Unit

        override fun stoppable(can: Boolean) = Unit

        override fun item(name: String, index: Int, count: Int) = Unit
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Compaction check", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_compress)
            .setContentTitle("Checking compaction")
            .setOngoing(true)
            .build()
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "CompactCheck"

        /** Timed decodes of each file. */
        private const val DECODES = 5

        /** How often a run is looked at. */
        private const val WATCH_MS = 20L

        /** How often the native heap is read while a page encodes. */
        private const val MEMORY_EVERY_MS = 10L
        private const val LOG_EVERY_MS = 5_000L
        private const val POLL_MS = 100L
        const val CHANNEL = "compact_check"
        const val NOTIFICATION_ID = 7304
    }
}
