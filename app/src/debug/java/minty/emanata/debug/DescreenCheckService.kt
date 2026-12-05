package minty.emanata.debug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import minty.emanata.R
import minty.emanata.ai.DescreenSplit
import minty.emanata.ai.GlesDescreen
import minty.emanata.ai.QuickDescreen
import minty.emanata.ai.Screen
import minty.emanata.ai.ScreenFinder
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Debug and bench builds only: runs Emanata Quick Descreen ([QuickDescreen]) on the PNG pages in
 * `files/descreen/in` of the app's external files and writes its outputs to `files/descreen/out`.
 * Only the shell may start it:
 *
 * `adb shell am start-foreground-service -n <package>/minty.emanata.debug.DescreenCheckService [--ei reps 5]`
 *
 * `in/screens.txt` may name a page's screens ("name period,angle ..." per line), as the
 * prototype's reference runs had them; other pages find their own. Each page runs `reps` times
 * after a warm-up: median ms of the whole filter and of each part ([DescreenSplit]), the thermal
 * status before and after. Results go to the log under "DescreenCheck", one JSON object per
 * line, ending with "done", and to `files/descreen/out/results.jsonl`.
 */
class DescreenCheckService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val reps = intent?.getIntExtra("reps", 3)?.coerceIn(1, 50) ?: 3
        val only = intent?.getStringExtra("only")
        val probe = intent?.getBooleanExtra("probe", false) == true
        val searchOnly = intent?.getBooleanExtra("search", false) == true
        val stops = intent?.getBooleanExtra("stops", false) == true
        profile = intent?.getBooleanExtra("profile", false) == true
        thread(name = "descreen-check") {
            try {
                when {
                    probe -> probe(only ?: "c01")
                    searchOnly -> search(reps, only)
                    stops -> stops(only ?: "p3450")
                    else -> run(reps, only)
                }
            } catch (t: Throwable) {
                log(JSONObject().put("failed", "${t.javaClass.simpleName}: ${t.message}"))
            } finally {
                Log.i(TAG, "done")
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private val dir: File get() = File(getExternalFilesDir(null), "descreen")
    private var profile = false
    private val out: File get() = File(dir, "out/results.jsonl")

    private fun run(reps: Int, only: String?) {
        File(dir, "out").mkdirs()
        val forced = File(dir, "in/screens.txt").takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { line ->
            val parts = line.trim().split(" ")
            if (parts.size < 2) null else parts[0] to parts.drop(1).map { val (p, a) = it.split(","); Screen(p.toDouble(), a.toDouble()) }
        }.toMap()
        val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
        val files = File(dir, "in").listFiles { f -> f.name.endsWith(".png") }.orEmpty().sortedBy { it.name }.filter { only == null || it.name.startsWith(only) }
        for (f in files) {
            val name = f.name.removeSuffix(".png")
            val page = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) ?: continue
            val screens = forced[name]
            val before = thermal()
            val walls = ArrayList<Long>()
            val splits = ArrayList<DescreenSplit>()
            var result: Bitmap? = null
            for (i in 0..reps) {
                val split = DescreenSplit()
                val t0 = SystemClock.elapsedRealtime()
                val r = QuickDescreen.filter(page, threads, { false }, split = split, screens = screens)
                val ms = SystemClock.elapsedRealtime() - t0
                if (i > 0) {
                    walls += ms
                    splits += split
                } else {
                    log(JSONObject().put("page", name).put("first", ms).put("split", split.toString()))
                }
                if (result == null) result = r else r?.recycle()
            }
            if (profile) {
                val times = LinkedHashMap<String, Long>()
                GlesDescreen.profile = times
                QuickDescreen.filter(page, threads, { false }, screens = screens)?.recycle()
                GlesDescreen.profile = null
                log(JSONObject().put("page", name).put("profileMs", JSONObject(times.mapValues { (_, ns) -> Stats.round1(ns / 1e6) })))
            }
            result?.let { b ->
                File(dir, "out/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                b.recycle()
            }
            fun med(f: (DescreenSplit) -> Long) = splits.map(f).sorted()[splits.size / 2]
            log(
                JSONObject().put("page", name).put("size", "${page.width}x${page.height}").put("forced", screens != null).put("made", result != null)
                    .put("ms", walls.sorted()[walls.size / 2]).put("min", walls.min()).put("screens", med { it.screens }).put("setup", med { it.setup })
                    .put("upload", med { it.upload }).put("passes", med { it.passes }).put("readback", med { it.readback })
                    .put("tiles", splits[0].tiles).put("mb", splits[0].peakBytes shr 20).put("thermalBefore", before).put("thermalAfter", thermal())
            )
            page.recycle()
        }
    }

    /** Every pass's outputs of page [name] as raw little-endian floats (RGBA): `out/probe/NN_id.f32`, with `index.txt`. */
    private fun probe(name: String) {
        val dir = File(dir, "out/probe").apply { mkdirs() }
        val index = StringBuilder()
        val page = BitmapFactory.decodeFile(File(this.dir, "in/$name.png").path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
        val forced = File(this.dir, "in/screens.txt").readLines().firstOrNull { it.startsWith("$name ") }?.trim()?.split(" ")?.drop(1)
            ?.map { val (p, a) = it.split(","); Screen(p.toDouble(), a.toDouble()) }
        GlesDescreen.probe = { pass, i, t, buf ->
            val f = File(dir, "%02d_%d.f32".format(i, t.id))
            val bb = java.nio.ByteBuffer.allocate(buf.remaining() * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            while (buf.hasRemaining()) bb.putFloat(buf.get())
            f.writeBytes(bb.array())
            index.append("$i ${t.id} ${t.width} ${t.height} ${t.format} ${pass.label}").append('\n')
        }
        try {
            QuickDescreen.filter(page, 4, { false }, screens = forced)?.recycle()
        } finally {
            GlesDescreen.probe = null
        }
        File(dir, "index.txt").writeText(index.toString())
        log(JSONObject().put("probed", name))
    }

    /**
     * Stops and fallbacks on page [name]: canceled 50 to 1500 ms in (the ms until the filter
     * throws, and that the next page runs as before), then with the GPU path held off (the page
     * left as it is, at once).
     */
    private fun stops(name: String) {
        val page = BitmapFactory.decodeFile(File(dir, "in/$name.png").path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
        val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
        val plain = QuickDescreen.filter(page, threads, { false })
        val ref = IntArray(page.width * page.height).also { plain?.getPixels(it, 0, page.width, 0, 0, page.width, page.height) }
        plain?.recycle()
        for (after in listOf(50L, 150L, 400L, 800L, 1500L)) {
            val t0 = SystemClock.elapsedRealtime()
            var stopAt = 0L
            val o = JSONObject().put("cancelAfterMs", after)
            try {
                QuickDescreen.filter(page, threads, {
                    val now = SystemClock.elapsedRealtime()
                    if (now - t0 >= after && stopAt == 0L) stopAt = now
                    stopAt != 0L
                })?.recycle()
                o.put("finished", SystemClock.elapsedRealtime() - t0)
            } catch (e: java.util.concurrent.CancellationException) {
                o.put("stoppedInMs", SystemClock.elapsedRealtime() - stopAt)
            }
            val again = QuickDescreen.filter(page, threads, { false })
            val px = IntArray(page.width * page.height).also { again?.getPixels(it, 0, page.width, 0, 0, page.width, page.height) }
            o.put("nextRunSame", again != null && px.contentEquals(ref))
            again?.recycle()
            log(o)
        }
        val t0 = SystemClock.elapsedRealtime()
        val off = GlesDescreen.whileOff { QuickDescreen.filter(page, threads, { false }) }
        log(JSONObject().put("heldOff", off == null).put("heldOffMs", SystemClock.elapsedRealtime() - t0))
        page.recycle()
    }

    /** The screen search alone, native and Kotlin, on every page: the screens each finds (they must agree) and median ms. */
    private fun search(reps: Int, only: String?) {
        val threads = Runtime.getRuntime().availableProcessors().coerceAtMost(4)
        val files = File(dir, "in").listFiles { f -> f.name.endsWith(".png") }.orEmpty().sortedBy { it.name }.filter { only == null || it.name.startsWith(only) }
        for (f in files) {
            val page = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) ?: continue
            val rgba = java.nio.ByteBuffer.allocateDirect(page.byteCount)
            page.copyPixelsToBuffer(rgba)
            val o = JSONObject().put("page", f.name.removeSuffix(".png"))
            for (native in listOf(true, false)) {
                val times = ArrayList<Long>()
                var found: List<Screen> = emptyList()
                for (i in 0..reps) {
                    val t0 = SystemClock.elapsedRealtime()
                    found = ScreenFinder.find(rgba, page.width, page.height, threads, native = native)
                    if (i > 0) times += SystemClock.elapsedRealtime() - t0
                }
                val key = if (native) "native" else "kotlin"
                o.put(key, found.joinToString { "%.4f/%.2f/%d".format(it.period, it.angle, it.votes) }).put("${key}Ms", times.sorted()[times.size / 2])
            }
            log(o)
            page.recycle()
        }
    }

    private fun thermal(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) getSystemService(PowerManager::class.java).currentThermalStatus else -1

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Descreen check", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle("Checking descreen")
            .setOngoing(true)
            .build()
    }

    private fun log(o: JSONObject) {
        Log.i(TAG, o.toString())
        runCatching { out.appendText(o.toString() + "\n") }
    }

    private companion object {
        const val TAG = "DescreenCheck"
        const val CHANNEL = "descreen_check"
        const val NOTIFICATION_ID = 7321
    }
}
