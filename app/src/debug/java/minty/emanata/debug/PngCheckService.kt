package minty.emanata.debug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import minty.emanata.R
import minty.emanata.debug.PngRuns.Arm
import minty.emanata.debug.PngRuns.Page
import minty.emanata.debug.ResampleRuns.Cores
import minty.emanata.reader.Calibrator
import minty.emanata.reader.Cancellation
import minty.emanata.reader.CpuCores
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.PlatformPages
import minty.emanata.reader.PngPages
import minty.emanata.reader.Target
import minty.emanata.ui.PageAdapter
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/**
 * Debug and bench builds only: compares the candidate PNG decoder ([PngPages]) with Android's on
 * the same pages, both as the reader calls them ([Decoders.decodeOther]). Only the shell may start it:
 *
 * `adb shell am start-foreground-service -n <package>/minty.emanata.debug.PngCheckService
 *  [--es do check,time,memory,cancel|on|off|app] [--es kinds app|all] --es from /folder,/book.cbz [--ei pages 40] [--ei reps 9]
 *  [--es cores big|any|prime] [--ei gap 0]`
 *
 * Pages: the first `pages` PNG files by name of each folder, ZIP or CBZ of `from`, each read whole
 * into memory in its turn; the log names them by number alone. A `source` line tells how many each
 * has, an `other` line names one that is no PNG. Decodes run on one thread, pinned to `cores` (the
 * large ones by default, as the reader's pages are). The candidate gets the kinds of PNG the app gives it,
 * and leaves the others by their header; with `--es kinds all` it gets every kind.
 *
 * - check: each page by both: whether the candidate took it (else `refused` says why, and both ran
 *   the platform's; "kind" is one the app does not give it), whether size, pixels, alpha, color space
 *   and density are equal, whether the page's pixels are `gray`, and whether it is `profiled`.
 * - time: each page by both in turns (A B, B A...), one warm-up round and `reps` timed ones, `gap` ms
 *   of rest before each: the median and spread of the wall time to a finished bitmap and of the
 *   thread's CPU time, and `ratio`, the candidate's median wall time over the platform's. `shown` is
 *   the candidate with the copy the reader makes of its bitmap where a page is shown at its own
 *   size ([PageAdapter.frozen]; the platform's bitmap needs none), `shownRatio` its ratio. Of a page
 *   left to the platform `triedMs` is what the candidate took to refuse it, in the median: too little
 *   for the ratio of two whole decodes to tell.
 * - memory: each page by all three in turns, three times: the most resident memory over what the
 *   process held before (median), in MB.
 * - cancel: each page by the candidate, no longer wanted 3 ms in: how long it took to stop.
 * - on, off, app: sends every kind of the reader's PNG pages through the candidate, none, or those the app
 *   gives it, until the process ends; nothing else runs.
 *
 * Timings are valid only from a bench build with the app in front (see ResampleCheckService); each
 * time line's "valid" also needs the thermal status to have stayed below light.
 * `tools/bench/png_check.py` runs it and judges the results. They go to the log under "PngCheck",
 * one JSON object per line, ending with "done", and to `files/bench/png.jsonl` in the app's external files.
 */
class PngCheckService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val what = (intent?.getStringExtra("do") ?: "check,time,memory,cancel").split(',').map { it.trim() }.toSet()
        SWITCHES.entries.firstOrNull { it.key in what }?.let { (name, use) ->
            PngPages.use = use
            log(JSONObject().put("candidate", name))
            Log.i(TAG, "done")
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val from = intent?.getStringExtra("from")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val most = intent?.getIntExtra("pages", 40)?.coerceIn(1, 1000) ?: 40
        val reps = intent?.getIntExtra("reps", 9)?.coerceIn(1, 100) ?: 9
        val gap = intent?.getIntExtra("gap", 0)?.coerceIn(0, 10_000) ?: 0
        val cores = Cores.of(intent?.getStringExtra("cores") ?: "big")
        val kinds = PngRuns.kinds(intent?.getStringExtra("kinds"))
        thread(name = "png-check") { Calibrator.hold {
            val kept = PngPages.use
            try {
                out.parentFile?.mkdirs()
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) error("needs Android 9 (ImageDecoder)")
                if (cores == null) error("unreadable cores")
                given = kinds ?: error("unreadable kinds")
                log(JSONObject().put("kinds", if (given == PngPages.Use.ALL) "all" else "app").put("cores", cores.key).put("reps", reps).put("gapMs", gap).put("conditions", conditions()))
                for ((n, path) in from.withIndex()) {
                    val mask = ResampleRuns.mask(cores, CpuCores.device)
                    PngRuns.pages(File(path), most) { count, read ->
                        log(JSONObject().put("source", n).put("pages", count))
                        for (i in 0 until count) {
                            val page = read(i)
                            if (page == null) {
                                log(JSONObject().put("other", "$n/$i"))
                                continue
                            }
                            val named = { key: String -> JSONObject().put(key, "$n/$i").put("kind", page.kind).put("w", page.width).put("h", page.height) }
                            if ("check" in what) log(check(page, mask, named("check")))
                            if ("time" in what) log(time(page, mask, reps, gap, named("time")))
                            if ("memory" in what) log(memory(page, mask, named("memory")))
                            if ("cancel" in what) log(cancel(page, mask, named("cancel")))
                        }
                    }
                }
            } catch (t: Throwable) {
                log(JSONObject().put("failed", "${t.javaClass.simpleName}: ${t.message}"))
            } finally {
                PngPages.use = kept
                Log.i(TAG, "done")
                stopSelfResult(startId)
            }
        } }
        return START_NOT_STICKY
    }

    private val out: File get() = File(getExternalFilesDir(null), "bench/png.jsonl")

    /** The kinds of PNG the candidate gets in this run. */
    private var given = PngPages.Use.FASTER

    private fun thermal(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) getSystemService(PowerManager::class.java).currentThermalStatus else -1

    private fun conditions(): JSONObject {
        val cpuset = runCatching { File("/proc/self/cpuset").readText().trim() }.getOrDefault("?")
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return JSONObject().put("cpuset", cpuset).put("debuggable", debuggable).put("valid", !debuggable && cpuset == "/top-app")
            .put("state", ProcStats.now(this, memory = false).toJson())
    }

    /** [page] by [arm], decoded on the cores of [mask] as the reader does. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decode(page: Page, arm: Arm, mask: Long): Bitmap {
        PngPages.use = if (arm == Arm.PLATFORM) PngPages.Use.NONE else given
        val bitmap = PlatformPages.on(mask) { Decoders.decodeOther(page.bytes, ImageKind.PNG, Target.DEFAULT_CAP_PIXELS) }
        return if (arm == Arm.SHOWN) PageAdapter.frozen(bitmap) else bitmap
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun check(page: Page, mask: Long, line: JSONObject): JSONObject {
        val want = decode(page, Arm.PLATFORM, mask)
        // What stands when the candidate is not asked.
        PngPages.refusal.set(if (given == PngPages.Use.FASTER && !PngPages.faster(page.bytes)) "kind" else "sampled")
        val got = decode(page, Arm.LIBDEFLATE, mask)
        val refused = PngPages.refusal.get()
        try {
            line.put("taken", refused == null).put("refused", refused ?: JSONObject.NULL).put("gray", PngRuns.gray(raw(want))).put("profiled", page.profiled)
            val sized = got.width == want.width && got.height == want.height && got.config == want.config
            // sameAs tells apart color spaces a float's rounding apart too: then the bytes decide.
            val diff = if (!sized || got.sameAs(want)) null else diff(got, want)
            val pixels = sized && (diff == null || diff.getInt("pixelsOff") == 0)
            val rest = got.hasAlpha() == want.hasAlpha() && PngRuns.alike(got.colorSpace, want.colorSpace) && got.density == want.density &&
                got.isPremultiplied == want.isPremultiplied
            line.put("equal", pixels && rest)
            if (!rest) {
                line.put("alpha", "${got.hasAlpha()} ${want.hasAlpha()}").put("space", "${got.colorSpace} ${want.colorSpace}")
                    .put("density", "${got.density} ${want.density}")
            }
            if (!pixels) line.put("diff", diff ?: JSONObject.NULL)
            return line
        } finally {
            got.recycle()
            want.recycle()
        }
    }

    private fun raw(bitmap: Bitmap): ByteBuffer = ByteBuffer.allocateDirect(bitmap.byteCount).also { bitmap.copyPixelsToBuffer(it) }

    /** How the bytes of two bitmaps of a size differ: the largest difference, and how many pixels differ. */
    private fun diff(a: Bitmap, b: Bitmap): JSONObject {
        val x = raw(a)
        val y = raw(b)
        var worst = 0
        var off = 0
        for (i in 0 until x.capacity() step 4) {
            var pixel = 0
            for (c in i until i + 4) pixel = max(pixel, abs((x.get(c).toInt() and 0xFF) - (y.get(c).toInt() and 0xFF)))
            if (pixel > 0) off++
            worst = max(worst, pixel)
        }
        return JSONObject().put("max", worst).put("pixelsOff", off)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun time(page: Page, mask: Long, reps: Int, gap: Int, line: JSONObject): JSONObject {
        val walls = Arm.entries.associateWith { ArrayList<Double>() }
        val cpus = Arm.entries.associateWith { ArrayList<Double>() }
        val before = conditions()
        val heat = ResampleRuns.Heat().apply { see(thermal()) }
        for ((round, order) in ResampleRuns.interleaved(Arm.entries, reps + 1).withIndex()) {
            for (arm in order) {
                if (gap > 0) SystemClock.sleep(gap.toLong())
                val cpu0 = Debug.threadCpuTimeNanos()
                val t0 = System.nanoTime()
                val bitmap = decode(page, arm, mask)
                val wall = (System.nanoTime() - t0) / 1e6
                val cpu = (Debug.threadCpuTimeNanos() - cpu0) / 1e6
                bitmap.recycle()
                if (round > 0) {
                    walls.getValue(arm) += wall
                    cpus.getValue(arm) += cpu
                }
                heat.see(thermal())
            }
        }
        tried(page, mask, reps)?.let { line.put("triedMs", it) }
        heat.see(thermal())
        val after = conditions()
        for (arm in Arm.entries) line.put(arm.key, JSONObject().put("wallMs", spread(walls.getValue(arm))).put("cpuMs", spread(cpus.getValue(arm))))
        fun ratio(arm: Arm) = Math.round(PngRuns.median(walls.getValue(arm)) / PngRuns.median(walls.getValue(Arm.PLATFORM)) * 1000) / 1000.0
        return line.put("ratio", ratio(Arm.LIBDEFLATE)).put("shownRatio", ratio(Arm.SHOWN)).put("bytes", page.bytes.size).put("thermalPeak", heat.peak)
            .put("valid", before.getBoolean("valid") && after.getBoolean("valid") && heat.cool)
    }

    /** The median time in ms the candidate takes to refuse [page]; null when it takes the page. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun tried(page: Page, mask: Long, reps: Int): Double? {
        PngPages.use = given
        if (!PngPages.takes(page.bytes, Target.DEFAULT_CAP_PIXELS)) return 0.0
        val times = List(reps + 1) {
            val t0 = System.nanoTime()
            val bitmap = PlatformPages.on(mask) { PngPages.decode(page.bytes) }
            val wall = (System.nanoTime() - t0) / 1e6
            if (bitmap != null) {
                bitmap.recycle()
                return null
            }
            wall
        }
        return Math.round(PngRuns.median(times.drop(1)) * 1000) / 1000.0
    }

    private fun spread(values: List<Double>): JSONObject =
        JSONObject().put("median", hundredths(PngRuns.median(values))).put("min", hundredths(values.min())).put("max", hundredths(values.max()))

    private fun hundredths(v: Double) = Math.round(v * 100) / 100.0

    @RequiresApi(Build.VERSION_CODES.P)
    private fun memory(page: Page, mask: Long, line: JSONObject): JSONObject {
        val peaks = Arm.entries.associateWith { ArrayList<Double>() }
        for (order in ResampleRuns.interleaved(Arm.entries, 3)) {
            for (arm in order) {
                Runtime.getRuntime().gc()
                SystemClock.sleep(100)
                if (runCatching { File("/proc/self/clear_refs").writeText("5") }.isFailure) return line.put("failed", "peak not reset")
                val before = status("VmRSS")
                decode(page, arm, mask).recycle()
                peaks.getValue(arm) += (status("VmHWM") - before) / 1024.0
            }
        }
        for (arm in Arm.entries) line.put(arm.key, JSONObject().put("peakMb", hundredths(PngRuns.median(peaks.getValue(arm)))))
        return line.put("bitmapMb", hundredths(page.width.toDouble() * page.height * 4 / (1 shl 20)))
    }

    /** A kB figure of /proc/self/status. */
    private fun status(key: String): Long =
        File("/proc/self/status").readLines().first { it.startsWith("$key:") }.substringAfter(':').trim().substringBefore(' ').toLong()

    @RequiresApi(Build.VERSION_CODES.P)
    private fun cancel(page: Page, mask: Long, line: JSONObject): JSONObject {
        val from = System.nanoTime()
        val asked = from + 3_000_000
        val canceled = try {
            Cancellation.during({ System.nanoTime() >= asked }) { decode(page, Arm.LIBDEFLATE, mask) }.recycle()
            false
        } catch (e: CancellationException) {
            true
        }
        // One done sooner has nothing to stop.
        return line.put("canceled", canceled).put("afterMs", hundredths(max(0L, System.nanoTime() - asked) / 1e6))
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "PNG check", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle("Checking PNG decoding")
            .setOngoing(true)
            .build()
    }

    private fun log(o: JSONObject) {
        Log.i(TAG, o.toString())
        runCatching { out.appendText(o.toString() + "\n") }
    }

    private companion object {
        const val TAG = "PngCheck"
        const val CHANNEL = "png_check"
        const val NOTIFICATION_ID = 7313
        val SWITCHES = mapOf("on" to PngPages.Use.ALL, "off" to PngPages.Use.NONE, "app" to PngPages.Use.FASTER)
    }
}
