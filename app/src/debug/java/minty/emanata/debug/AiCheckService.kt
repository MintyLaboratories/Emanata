package minty.emanata.debug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import minty.emanata.R
import minty.emanata.ai.AiConditions
import minty.emanata.ai.AiPages
import minty.emanata.ai.AiStep
import minty.emanata.ai.CatalogModel
import minty.emanata.ai.EngineTiming
import minty.emanata.ai.Fallback
import minty.emanata.ai.FileSet
import minty.emanata.ai.Geometry
import minty.emanata.ai.GlesShaders
import minty.emanata.ai.GrayPages
import minty.emanata.ai.ImportState
import minty.emanata.ai.LibNcnn
import minty.emanata.ai.LiteRt
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelDownloader
import minty.emanata.ai.ModelFiles
import minty.emanata.ai.ModelImports
import minty.emanata.ai.ModelMemory
import minty.emanata.ai.ModelStore
import minty.emanata.ai.PageLimits
import minty.emanata.ai.ReaderAi
import minty.emanata.ai.Session
import minty.emanata.ai.Sessions
import minty.emanata.ai.ShaderCatalog
import minty.emanata.ai.ShaderModel
import minty.emanata.ai.ShaderSessions
import minty.emanata.ai.TileChoices
import minty.emanata.ai.TileEngine
import minty.emanata.ai.TilePlan
import minty.emanata.ai.TileSizing
import minty.emanata.ai.TileTiming
import minty.emanata.ai.TileTuning
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Calibrator
import minty.emanata.reader.NativeResampler
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import minty.emanata.reader.SyntheticPage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Debug and bench builds only: runs an ncnn model ([LibNcnn]) end to end on synthetic pages.
 * Only the shell may start it:
 *
 * `adb shell am start-foreground-service -n <package>/minty.emanata.debug.AiCheckService
 *  --es model <path to .param, its .bin beside it> [--es do check|time|limits|sustain|explore|all] [--es engines gpu,cpu[,litert]]
 *  [--es tiles 128,192,256,384, or auto for the size it chose] [--es size 1000x1500] [--es small 300x420] [--ei reps 3] [--ei cooldown 10] [--ef cool <headroom>] [--ez fp16 true]
 *  [--ei threads 4] [--ei seconds 300] [--ei rounds 1] [--ei idle 5] [--ez tune false] [--ez keep false] [--ez pick false] [--ei trialgap <s>] [--es tflite <.tflite of the same model>]
 *  [--ei settle 500] [--ei window 150] [--ei windowruns 3] [--ei windows 6] [--ei most 40]`
 *
 * `engines` may also name `litert`: the same model through LiteRT on the GPU ([LiteRt]), from
 * `tflite`, a conversion for one tile size (`tools/litert/convert.py`, pushed to the device
 * beside the model). Its geometry is measured through ncnn on the CPU; check, time, limits and
 * sustain run it at its one tile size, in the order `engines` gives, so `--es engines gpu,litert`
 * times both, or measures both one's energy, in the same session. Lines name it `litert`.
 *
 * or, for every model in a folder: `--es do survey --es dir <folder, searched for .param files> [--es size 1000x1500]
 *  [--ei cap 120] [--ef cool 0.85] [--ez fp16 true] [--ei threads 4]`
 *
 * or, for catalog models and shader chains: `--es do download --es ids <id,id,…> [--ei cut 0] [--ez keep false]`
 *
 * or, to import a model as Models does: `--es do import --es model <.param> [--es bin <.bin, else beside it>]
 *  [--es name <name, to take it in>] [--es step artifacts|descreen|upscale]`
 *
 * or, to check gray pages stay gray: `--es do gray [--es ids <catalog id,id,… (ncnn models only), else both descreen models>
 *  | --es model <.param>] [--es engines gpu,cpu] [--es size 1000x1500] [--ef cool <headroom>] [--ez fp16 true] [--ei threads 4]`
 *
 * - open: per engine, the time to open, measure and check the model, its geometry, tile size
 *   and precision (the checks themselves go to the log under "AiSessions"). With `tune`, GPU
 *   tiles are chosen as the reader chooses a catalog model's: [TileSizing.CANDIDATES] screened by
 *   timing them ([TileTiming]), from a store cleared first (`tuned`: what is kept: the size chosen,
 *   each size's timed tile, the sizes pages explore with their pages' paces and page times), each
 *   size timed as `settle`, `window`, `windowruns` and `windows` say ([TileTiming.Pacing];
 *   defaults: the reader's). With `keep`, the store is not cleared: an open takes what earlier
 *   runs kept, an exploration under way included. With `pick` (and `tune`), the GPU setup that
 *   passes is timed against the CPU and the faster runs, as the reader opens a model
 *   ([EngineTiming]; `engine`: what is kept, the time it took included, `heldAt` when a first
 *   CPU trial held); `trialgap` sets the least time between the CPU's two trials in s (default
 *   [EngineTiming.TRIAL_GAP_MS]), so a check can reach the second trial.
 * - check: tiled output at each size, the chosen one included, against one tile covering the
 *   whole of a `small` page on the CPU in fp32 (seams, plus fp16 rounding on the GPU), and the
 *   GPU's against the CPU's.
 * - time: per engine and tile size, `reps` pages of `size` after one warm-up: time per tile
 *   (`tileLaterMs`: past each page's first) and per page (`pages`: each one), peak resident and graphics memory, thermal status and headroom, and the
 *   clocks sampled every 100 ms through the timed pages (`sysRun`: [DeviceClocks.summary]).
 *   Given `cool`, first waits for the thermal headroom to fall below it, up to [COOL_TIME_MAX_S].
 * - explore (not part of all): pages of `size` run and heard as the reader's are, in the size
 *   the session gives each, until a size is chosen (at most `most` pages), then `reps` pages
 *   more: each page's size, time and tile pace (`explorePage`), then what was explored and
 *   chosen, with the pages after it (`explored`). Given `cool`, first waits as time does.
 * - limits: a page whose time runs out falls back to exactly the Lanczos3 page; a page
 *   canceled after three tiles stops within one; a sample of each output saved as PNG.
 * - sustain (not part of all): per engine, `rounds` runs, each after a `cooldown` s pause,
 *   a wait for the thermal headroom to fall below `cool` (default [COOL_HEADROOM], up to
 *   [COOL_TIME_MAX_S]; `cooledS`) and an `idle` s baseline: pages of `size` back to back
 *   for `seconds`, through the gate reading heat and battery saver ([AiConditions]), each
 *   with its time, thermal status and headroom, until the time is up or the gate stops a
 *   page (`stoppedBy`; that page counts neither in `pages` nor in the busy window, which
 *   ends with the last whole page). Each run's energy per page on battery alone is
 *   measured as ResampleCheckService's sustain measures it
 *   ([EnergyMeter]: refused on a charger or with the screen turned off; valid only with the
 *   cable out, adb over Wi-Fi, and the screen kept on, see ResampleCheckService),
 *   then the energy per page across valid rounds with its spread (`energy`). A run is
 *   valid when it stayed cool, from a bench build, with the app in front from before it
 *   started to after it ended (`before`, `after`: as ResampleCheckService's `conditions`).
 * - download: per catalog model or shader chain, deletes it from the app's store, downloads it
 *   (stopping once after `cut` bytes when given, then resuming), checks it is installed, and for
 *   an ncnn model opens it and runs one page of `size` within the default page time (a shader
 *   chain is opened and timed by `shaders`); deletes it again unless `keep`.
 * - import: copies and checks the pair ([ModelImports]), with the time it took, the device's
 *   model memory and the peak resident memory; given a name, takes a fit model in at `step`
 *   (else the first its scale suits).
 * - survey: per model, how it opens on the GPU within the device's model memory
 *   ([ModelMemory]; or why not, with the memory it would need) and one page of `size` at the
 *   tile size it chose, given at most `cap` seconds; a page that would take longer stops early
 *   on its pace ([TileEngine]) and reports its time estimated from the tiles run. Waits for
 *   the thermal headroom to fall below `cool` before each model, up to [COOL_MAX_S].
 * - gray: per ncnn model (installed from the catalog, or `model`; a shader chain is refused) and engine, a black-and-white
 *   screentone page of `size` ([GrayRuns.screentone]) through the model twice. `raw`: its
 *   output with the collapse off, as 8-bit channels (clamped, so overshoot tint is clipped):
 *   the color the model adds ([GrayRuns.spread]). `shown`: the page as the reader shows it at
 *   3/4 size, through [AiPages.chain], which finds the page gray and collapses each model's
 *   output before resampling; `chainRan` 0 or `chainFallback` UNNEEDED means it skipped the
 *   model. A line with `failed` is void: the GPU asked but the CPU opened, the raw run
 *   collapsed or fell back, or the chain skipped the model ([GrayRuns.runProblem]). Waits for
 *   the thermal headroom to fall below `cool` (default [COOL_HEADROOM]) before each run, up to
 *   [COOL_TIME_MAX_S]; `rawMs` is not a benchmark. Saves the page, and each raw output holding
 *   color, as PNG.
 *
 * or, for shader chains ([ShaderModel], downloaded first when missing): `--es do shaders --es ids <catalog id,id,…>
 *  [--es sizes 1000x1500,2000x3000] [--es tiles <sizes, else the one it chose>] [--ei reps 3] [--ef cool <headroom>]
 *  [--ez save false] [--ez off false] [--es input <png,png,…>]`
 *
 * - shaders: per chain, how it opens on the GPU within the device's model memory (or why not):
 *   open time (compile, measure, seam check), geometry and largest tile; per page size and
 *   tile size (by default the page's own, as the reader picks it), `reps` synthetic pages
 *   after one warm-up, as `time` logs them; the page at its own tile against the same page in
 *   256 or 192 px tiles (`seams`: 0 when tiles join exactly); a page canceled after three tiles (`stopMs`). With `save`, each page and output
 *   as PNG (`shader-page-WxH.png`, `shader-<id>-WxH.png`) for comparison with a PC reference.
 *   With `off`, the GPU path is then held off while the first chain opens again (`refusal`
 *   RUNTIME: its pages show without it), and back on after. With `input` (image files), each
 *   chain runs on those images instead of synthetic pages, once each at its own tile, and
 *   saves its output as `shader-<id>-<image name>.png`, for comparison with a PC reference
 *   of the same shaders on the same image.
 *
 * or, for the shader runner against the CPU: `--es do shaderref [--es sizes 1000x1500,…] [--ez save false]`
 *
 * - shaderref: [ShaderReference]'s synthetic chain on synthetic pages, the GPU's output in
 *   tiles against the same arithmetic on the CPU in fp32 (`psnr`, `maxDiff`): orientation,
 *   texture offsets, depth-to-space, bilinear sampling, channels and stages as the runner
 *   should have them. With `save`, both as PNG.
 *
 * or, to bench one model or shader chain closely: `--es do a3 [--es kind ncnn|catalog|user|shader]
 *  --es ref <.param path | catalog id | imported model id | shader id> [--es size 1000x1500] [--es tiles 128,192,256,384, 0 for the size it opened at]
 *  [--ei reps 3] [--ef cool 0.85] [--ei stops 5] [--es seam <WxH>] [--ez seamonly false] [--ez seamcpu true] [--ez save false] [--es label <name>] [--ez fp16 true] [--ei threads 4] [--ez buffers false]`
 *
 * or, for a shader chain against its ncnn twin: `--es do a3psnr --es shader <shader id> --es ref <.param of the twin>
 *  [--es size 1000x1500] [--es tiles <tile>] [--ez fp16 true] [--ei threads 4]`
 *
 * - a3: opens it on the GPU (`a3open`: time, geometry, the PSS and graphics memory it took; a catalog
 *   model the catalog runs untiled as the reader opens it, within the device's model memory), then
 *   per tile size that fits (0: the session as opened, `whole` when the page ran in one go): waits for thermal status none and headroom below `cool` (up to
 *   [COOL_TIME_MAX_S]), one warm-up page and `reps` timed pages (`a3time`: each page's time,
 *   tile times, `memWarm` and `mem`: base and peak resident, PSS and graphics memory through
 *   the warm-up and through the timed pages, `sysRun`: [DeviceClocks.summary] through the timed
 *   pages, thermal state and forecast `before` and `after`), then `stops` pages each canceled
 *   half way through by the median page time (`stops`: [A3Runs.stopsJson]). Lines name it by
 *   `label`, else the ref's file name. With `seam`, seams on a page of that size at each tile
 *   size (`a3seam`, [a3Seams]; `seamcpu` false skips the CPU reference, `save` writes crops around piece cuts); `seamonly` skips the timing.
 *   A page run in pieces (tile 0, [Session.pieces]) logs `pieces`, their count. With `buffers`,
 *   it instead runs `reps` pages with tiles sharing their GPU buffers and as many with ncnn's
 *   pool ([TileEngine.sharing]), in turns after one warm-up page each way (`a3page`: `shared`,
 *   time, tile times, `mem`, `sysRun`, `crc` of the output, thermal state `before` and `after`),
 *   then each way's median and whether every output is the same (`a3buffers`: `same`).
 * - a3psnr: the chain and its twin, each at the first of `tiles` (else its own tile), on one
 *   synthetic page: PSNR (RGB and BT.601 luma) and the largest difference, over the whole output
 *   and without a 16 px border of the page (`inner16`); both outputs saved as PNG.
 *
 * Results go to the log under "AiCheck", one JSON object per line, ending with "done", and
 * to `files/bench/ai.jsonl` in the app's external files (samples beside it). Every line
 * carries `sys` ([DeviceClocks.Snapshot]) as it is written: the cpuset and allowed CPUs of
 * the thread running the models (ncnn's worker; the check's own thread for shader chains),
 * the GPU's clock and busy figure, and each CPU cluster's clock; null where unreadable.
 */
class AiCheckService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val what = intent?.getStringExtra("do") ?: "all"
        val param = intent?.getStringExtra("model")?.let(::File)
        val engineNames = (intent?.getStringExtra("engines") ?: "gpu,cpu").split(',').map { it.trim() }
        // ncnn's engines: GPU or CPU.
        val engines = engineNames.filter { it != LITERT }.map { it == "gpu" }
        val tflite = intent?.getStringExtra("tflite")?.let(::File)
        val tiles = (intent?.getStringExtra("tiles") ?: "128,192,256,384").split(',').mapNotNull { it.trim().toIntOrNull() }
        val size = (intent?.getStringExtra("size") ?: "1000x1500").split('x').mapNotNull { it.toIntOrNull() }
        val small = (intent?.getStringExtra("small") ?: "300x420").split('x').mapNotNull { it.toIntOrNull() }
        val reps = intent?.getIntExtra("reps", 3)?.coerceIn(1, 50) ?: 3
        val cooldown = intent?.getIntExtra("cooldown", 10)?.coerceIn(0, 600) ?: 10
        val fp16 = intent?.getBooleanExtra("fp16", true) ?: true
        val threads = intent?.getIntExtra("threads", NativeResampler.threads)?.coerceIn(1, 16) ?: NativeResampler.threads
        val seconds = intent?.getIntExtra("seconds", 300)?.coerceIn(10, 3600) ?: 300
        val rounds = intent?.getIntExtra("rounds", 1)?.coerceIn(1, 20) ?: 1
        val idle = intent?.getIntExtra("idle", 5)?.coerceIn(1, 600) ?: 5
        val dir = intent?.getStringExtra("dir")?.let(::File)
        val cap = intent?.getIntExtra("cap", 120)?.coerceIn(5, 3600) ?: 120
        val cool = intent?.getFloatExtra("cool", COOL_HEADROOM)?.coerceIn(0.1f, 1f) ?: COOL_HEADROOM
        val timeCool = if (intent?.hasExtra("cool") == true) cool else null
        val tune = intent?.getBooleanExtra("tune", false) ?: false
        val keep = intent?.getBooleanExtra("keep", false) ?: false
        val pick = intent?.getBooleanExtra("pick", false) ?: false
        val trialGapMs = intent?.getIntExtra("trialgap", -1)?.takeIf { it >= 0 }?.let { it * 1000L } ?: EngineTiming.TRIAL_GAP_MS
        val pacing = TileTiming.Pacing().let { d ->
            TileTiming.Pacing(
                intent?.getIntExtra("settle", d.settleMs.toInt())?.toLong() ?: d.settleMs, intent?.getIntExtra("windowruns", d.windowRuns) ?: d.windowRuns,
                intent?.getIntExtra("window", d.windowMs.toInt())?.toLong() ?: d.windowMs, intent?.getIntExtra("windows", d.maxWindows) ?: d.maxWindows
            )
        }
        thread(name = "ai-check") { Calibrator.hold {
            checkTid = Process.myTid()
            shaderRun = what == "shaders" || what == "shaderref" || (what == "a3" && intent?.getStringExtra("kind") == "shader")
            try {
                out.parentFile?.mkdirs()
                if (what == "download") {
                    require(size.size == 2) { "unreadable size" }
                    val ids = intent?.getStringExtra("ids").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    download(ids, intent?.getIntExtra("cut", 0) ?: 0, intent?.getBooleanExtra("keep", false) ?: false, size[0], size[1], fp16, threads)
                    return@hold
                }
                if (what == "import") {
                    require(param != null && param.isFile) { "no model at $param" }
                    val bin = intent?.getStringExtra("bin")?.let(::File) ?: File(param.path.removeSuffix(".param") + ".bin")
                    importModel(param, bin, intent?.getStringExtra("name"), intent?.getStringExtra("step"))
                    return@hold
                }
                if (what == "gray") {
                    require(size.size == 2) { "unreadable size" }
                    val ids = intent?.getStringExtra("ids")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: GrayRuns.DESCREEN_IDS
                    gray(ids, param, engines, size[0], size[1], fp16, threads, cool)
                    return@hold
                }
                if (what == "shaders") {
                    val ids = intent?.getStringExtra("ids").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    val pages = (intent?.getStringExtra("sizes") ?: "1000x1500").split(',').map { s ->
                        s.trim().split('x').mapNotNull { it.toIntOrNull() }.also { require(it.size == 2) { "unreadable size $s" } }.let { it[0] to it[1] }
                    }
                    val asked = intent?.getStringExtra("tiles")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
                    val inputs = intent?.getStringExtra("input")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map(::File).orEmpty()
                    shaders(ids, pages, asked, reps, timeCool, intent?.getBooleanExtra("save", false) ?: false, intent?.getBooleanExtra("off", false) ?: false, inputs)
                    return@hold
                }
                if (what == "a3") {
                    require(size.size == 2) { "unreadable size" }
                    val seam = intent?.getStringExtra("seam")?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 }
                    a3(
                        intent?.getStringExtra("kind") ?: "ncnn", intent?.getStringExtra("ref").orEmpty(), size[0], size[1], tiles, reps, cool,
                        intent?.getIntExtra("stops", 5)?.coerceIn(1, 21) ?: 5, seam, fp16, threads, intent?.getStringExtra("label"),
                        intent?.getBooleanExtra("seamonly", false) ?: false, intent?.getBooleanExtra("seamcpu", true) ?: true,
                        intent?.getBooleanExtra("save", false) ?: false, intent?.getBooleanExtra("buffers", false) ?: false
                    )
                    return@hold
                }
                if (what == "a3psnr") {
                    require(size.size == 2) { "unreadable size" }
                    a3Psnr(intent?.getStringExtra("shader").orEmpty(), intent?.getStringExtra("ref").orEmpty(), size[0], size[1], tiles.firstOrNull() ?: 512, fp16, threads)
                    return@hold
                }
                if (what == "shaderref") {
                    val pages = (intent?.getStringExtra("sizes") ?: "1000x1500").split(',').map { s ->
                        s.trim().split('x').mapNotNull { it.toIntOrNull() }.also { require(it.size == 2) { "unreadable size $s" } }.let { it[0] to it[1] }
                    }
                    shaderReference(pages, intent?.getBooleanExtra("save", false) ?: false)
                    return@hold
                }
                if (what == "survey") {
                    require(dir != null && dir.isDirectory) { "no folder at $dir" }
                    require(size.size == 2) { "unreadable size" }
                    survey(dir, size[0], size[1], cap, cool, fp16, threads)
                    return@hold
                }
                require(param != null && param.isFile) { "no model at $param" }
                require(size.size == 2 && small.size == 2) { "unreadable size" }
                if (LITERT in engineNames) require(tflite != null && tflite.isFile) { "no LiteRT model at $tflite" }
                val files = ModelFiles(param, File(param.path.removeSuffix(".param") + ".bin"), tflite = tflite)
                log(
                    JSONObject().put("model", param.name).put("loaded", LibNcnn.available)
                        .put("gpu", LibNcnn.gpu()?.let { JSONObject().put("name", it.name).put("budgetMb", it.budgetMb).put("fp16", it.fp16).put("maxBufferMb", it.maxBufferBytes shr 20) })
                        .put("soc", if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else JSONObject.NULL)
                        .put("threads", threads).put("graphicsMb", graphicsKb() / 1024).put("rssMb", rssKb() / 1024)
                        .put("conditions", conditions()).put("state", state())
                        .put("litert", if (LITERT in engineNames) JSONObject().put("loaded", LiteRt.available).put("gpu", LiteRt.gpuLoaded).put("model", tflite?.name) else JSONObject.NULL)
                )
                for (engine in engineNames) {
                    val litert = engine == LITERT
                    val gpu = litert || engine == "gpu"
                    val t0 = SystemClock.elapsedRealtime()
                    val tuning = if (tune && gpu && !litert) tuningFor(param, pacing, keep, pick, trialGapMs) else null
                    liteRun = litert
                    val session = if (litert) openLiteRt(files, threads, fp16) else Sessions.open(LibNcnn, files, threads, gpu = gpu, fp16 = fp16, tuning = tuning)
                    val openMs = SystemClock.elapsedRealtime() - t0
                    val name = if (litert) LITERT else if (gpu) "gpu" else "cpu"
                    if (session == null) {
                        log(JSONObject().put("open", name).put("failed", true))
                        continue
                    }
                    session.use { s ->
                        val g = s.geometry
                        log(
                            JSONObject().put("open", name).put("onGpu", s.model.onGpu).put("ms", openMs)
                                .put("scale", g.scale).put("trim", g.trim).put("context", g.context).put("margin", g.margin).put("tile", s.size).put("fp16", s.fp16)
                                .put("tuned", tuning?.let { t -> keptChoice(t, s.fp16, s::geometryFor) } ?: JSONObject.NULL)
                                .put("engine", tuning?.takeIf { pick }?.let { t -> keptEngines(t) } ?: JSONObject.NULL)
                        )
                        if (what == "check" || what == "all") seams(s, files, threads, small[0], small[1])
                        if (what == "time" || what == "all") time(s, tiles.ifEmpty { listOf(s.size) }, size[0], size[1], reps, cooldown, timeCool)
                        if (what == "limits" || what == "all") limits(s, size[0], size[1])
                        if (what == "explore") explore(s, tuning, size[0], size[1], reps, intent?.getIntExtra("most", 40)?.coerceIn(1, 200) ?: 40, timeCool)
                        if (what == "sustain") sustain(s, size[0], size[1], seconds, rounds, cooldown, cool, idle)
                    }
                    log(JSONObject().put("closed", name).put("graphicsMb", graphicsKb() / 1024).put("rssMb", rssKb() / 1024))
                }
                liteRun = false
                if ((what == "check" || what == "all") && engines.containsAll(listOf(true, false))) gpuAgainstCpu(files, fp16, threads, small[0], small[1])
            } catch (t: Throwable) {
                log(JSONObject().put("failed", "${t.javaClass.simpleName}: ${t.message}"))
            } finally {
                Log.i(TAG, "done")
                stopSelfResult(startId)
            }
        } }
        return START_NOT_STICKY
    }

    private val out: File get() = File(getExternalFilesDir(null), "bench/ai.jsonl")

    /**
     * Tile tuning for the model of [param] as the reader tunes a catalog model's, from a store
     * cleared first unless [keep], so it times afresh; each size timed as [pacing] says; with
     * [pick], the GPU timed against the CPU, the CPU's two trials at least [trialGapMs] apart.
     */
    private fun tuningFor(param: File, pacing: TileTiming.Pacing, keep: Boolean, pick: Boolean, trialGapMs: Long): TileTuning {
        val dir = File(out.parentFile, "tile-choices").apply { if (!keep) deleteRecursively() }
        return TileTuning(TileSizing.CANDIDATES, TileChoices(dir), TileTuning.keyOf(param.name), pacing, if (pick) EngineTiming(trialGapMs = trialGapMs) else null)
    }

    /** The engine [tuning] keeps for the model against the GPU in fp16 and fp32 ([EngineChoice]), as kept. */
    private fun keptEngines(tuning: TileTuning): JSONObject {
        val gpu = LibNcnn.gpu()?.name ?: return JSONObject()
        return JSONObject().apply {
            for (precision in listOf("fp16", "fp32")) tuning.engine(gpu, precision)?.let { c ->
                put(
                    precision, JSONObject().put("engine", c.engine.name.lowercase()).put("gpuSize", c.gpu.size).put("gpuPageMs", c.gpu.pageMs).put("gpuCpuMs", c.gpu.cpuMs)
                        .put("cpuSize", c.cpu?.size ?: JSONObject.NULL).put("cpuPageMs", c.cpu?.pageMs ?: JSONObject.NULL).put("cpuCpuMs", c.cpu?.cpuMs ?: JSONObject.NULL)
                        .put("cut", c.cut).put("tookMs", c.tookMs).put("onTrial", c.onTrial).put("pagesUs", JSONArray(c.pages)).put("heldAt", c.heldAt)
                )
            }
        }
    }

    /** What [tuning] keeps for the GPU in fp16 or fp32 ([fp16]) ([TileChoice]); page times at [geometry]. */
    private fun keptChoice(tuning: TileTuning, fp16: Boolean, geometry: (Int) -> Geometry): JSONObject {
        val c = tuning.choices.get("${LibNcnn.gpu()?.name}|${if (fp16) "fp16" else "fp32"}|${tuning.key}")
        return JSONObject().put("size", c.size).put("ceiling", if (c.ceiling == Int.MAX_VALUE) JSONObject.NULL else c.ceiling)
            .put("tileMs", JSONObject().apply { for ((size, ms) in c.tileMs) put("$size", ms) })
            .put("timings", c.timings).put("order", JSONArray(c.order)).put("dropped", JSONArray(c.dropped.sorted())).put("misses", c.misses)
            .put("waited", c.waited).put("redo", c.redo)
            .put("pages", JSONObject().apply { for ((size, p) in c.pages) put("$size", JSONArray(p.map { JSONArray(listOf(it.pace, it.wallUs)) })) })
            .put("pace", JSONObject().apply { for (size in c.pages.keys) c.pace(size)?.let { put("$size", it) } })
            .put("pageMs", JSONObject().apply { for (size in c.pages.keys) TileTiming.pageMsOf(c, size, geometry(size))?.let { put("$size", it) } })
            .put("margin", JSONObject().apply { for (size in c.pages.keys) put("$size", geometry(size).margin) })
    }

    // ------------------------------------------------------------------ check

    /**
     * Tiled output at each size against one tile covering the whole page on the CPU in fp32
     * (no GPU buffer limit, no fp16 rounding, ncnn): the largest and mean difference, and the
     * PSNR ([psnr]). A model of one tile size runs at that size only.
     */
    private fun seams(s: Session, files: ModelFiles, threads: Int, w: Int, h: Int) {
        val page = SyntheticPage.draw(w, h)
        val ref = Sessions.open(LibNcnn, files, threads, gpu = false)?.use { cpu ->
            val whole = Session(cpu.model, cpu.geometry, max(page.width, page.height) + 2 * cpu.geometry.margin)
            TileEngine.run(whole, page, UNLIMITED).bitmap?.let { b -> pixels(b).also { b.recycle() } }
        } ?: return log(JSONObject().put("seams", "reference failed"))
        val sizes = s.model.fixedSize?.let { listOf(it) } ?: (listOf(64, 96, 128, 192, 256) + s.size).distinct().filter { TilePlan.fits(it, s.geometry) }
        for (size in sizes) {
            val got = TileEngine.run(Session(s.model, s.geometry, size), page).bitmap ?: continue
            val px = pixels(got)
            val d = diff(ref, px)
            log(
                JSONObject().put("seams", engineOf(s)).put("fp16", s.fp16).put("tile", size).put("maxDiff", d.max).put("meanDiff", Stats.round1(d.mean * 100) / 100).put("over2", d.over2)
                    .put("psnr", psnr(px, ref, got.width, got.height, 0))
            )
            got.recycle()
        }
        page.recycle()
    }

    /**
     * PSNR of [a] against [b] (both [w] x [h]) over RGB (`psnrRgb`) and BT.601 luma (`psnrY`),
     * and the largest channel difference, without [border] pixels on each side; 999 when equal.
     */
    private fun psnr(a: IntArray, b: IntArray, w: Int, h: Int, border: Int): JSONObject {
        val shifts = intArrayOf(16, 8, 0)
        val luma = doubleArrayOf(0.299, 0.587, 0.114)
        var se = 0.0
        var sy = 0.0
        var n = 0L
        var worst = 0
        for (y in border until h - border) for (x in border until w - border) {
            val i = y * w + x
            var ya = 0.0
            var yb = 0.0
            for (k in 0..2) {
                val ca = (a[i] shr shifts[k]) and 0xFF
                val cb = (b[i] shr shifts[k]) and 0xFF
                val d = ca - cb
                se += d * d
                worst = max(worst, abs(d))
                ya += luma[k] * ca
                yb += luma[k] * cb
            }
            sy += (ya - yb) * (ya - yb)
            n++
        }
        fun db(mse: Double) = if (mse == 0.0) 999.0 else Stats.round1(10 * log10(255.0 * 255.0 / mse) * 100) / 100
        return JSONObject().put("psnrRgb", db(se / (3 * max(n, 1L)))).put("psnrY", db(sy / max(n, 1L))).put("maxDiff", worst)
    }

    /** The GPU's output against the CPU's on one page at one tile size. */
    private fun gpuAgainstCpu(files: ModelFiles, fp16: Boolean, threads: Int, w: Int, h: Int) {
        val page = SyntheticPage.draw(w, h)
        val outputs = listOf(true, false).map { gpu ->
            Sessions.open(LibNcnn, files, threads, gpu = gpu, fp16 = fp16)?.use { s ->
                TileEngine.run(Session(s.model, s.geometry, 128), page).bitmap?.let { b -> pixels(b).also { b.recycle() } }
            }
        }
        page.recycle()
        val (g, c) = outputs
        if (g == null || c == null) return log(JSONObject().put("gpuVsCpu", "failed"))
        val d = diff(g, c)
        log(JSONObject().put("gpuVsCpu", true).put("maxDiff", d.max).put("meanDiff", Stats.round1(d.mean * 100) / 100).put("over2", d.over2))
    }

    // ------------------------------------------------------------------ time

    /** Per tile size of [sizes] that fits (a model of one size: that one), [reps] pages after a warm-up. */
    private fun time(s: Session, sizes: List<Int>, w: Int, h: Int, reps: Int, cooldown: Int, cool: Float?) {
        val page = SyntheticPage.draw(w, h)
        for (size in s.model.fixedSize?.let { listOf(it) } ?: sizes.filter { TilePlan.fits(it, s.geometry) }) {
            if (cooldown > 0) Thread.sleep(cooldown * 1000L)
            val waitedS = cool?.let { coolDown(it, COOL_TIME_MAX_S) } ?: 0L
            val session = Session(s.model, s.geometry, size)
            val before = state()
            val rssBefore = rssKb()
            val w0 = SystemClock.elapsedRealtime()
            // Pages in a fixed size, not heard: they neither explore nor hold the sizes (explore does).
            TileEngine.run(session, page, UNLIMITED).bitmap?.recycle()
            val warmMs = SystemClock.elapsedRealtime() - w0
            val pages = ArrayList<Long>()
            val tileMs = ArrayList<Long>()
            val tileLater = ArrayList<Long>()
            var peakRss = 0L
            var peakGraphics = 0L
            var tiles = 0
            val clocks = ArrayList<DeviceClocks.Snapshot>()
            for (r in 0 until reps) {
                val running = AtomicBoolean(true)
                val sampler = thread(name = "ai-memory") {
                    var n = 0
                    while (running.get()) {
                        peakRss = max(peakRss, rssKb())
                        if (n % 5 == 0) clocks += clocksNow()
                        if (n++ % 10 == 0) peakGraphics = max(peakGraphics, graphicsKb())
                        Thread.sleep(20)
                    }
                }
                val t0 = SystemClock.elapsedRealtime()
                val run = TileEngine.run(session, page, UNLIMITED)
                pages += SystemClock.elapsedRealtime() - t0
                running.set(false)
                sampler.join()
                run.bitmap?.recycle()
                tileMs += run.stats.tileMs.toList()
                tileLater += run.stats.tileMs.take(run.stats.tiles).drop(1)
                tiles = run.stats.planned
            }
            log(
                JSONObject().put("time", engineOf(s)).put("tile", size).put("page", "${w}x$h").put("tiles", tiles).put("cooledS", waitedS)
                    .put("warmUpMs", warmMs).put("pageMs", Stats.summary(pages)).put("pages", JSONArray(pages)).put("tileMs", Stats.summary(tileMs))
                    .put("tileLaterMs", Stats.summary(tileLater)).put("rssMb", JSONObject().put("before", rssBefore / 1024).put("peak", peakRss / 1024).put("after", rssKb() / 1024))
                    .put("graphicsPeakMb", peakGraphics / 1024).put("graphicsAfterMb", graphicsKb() / 1024)
                    .put("sysRun", DeviceClocks.summary(clocks)).put("before", before).put("after", state())
            )
        }
        page.recycle()
    }

    // ------------------------------------------------------------------ explore

    /**
     * Pages of [w] x [h] through [s] as the reader runs them, each heard ([Session.heard]), until
     * [tuning]'s choice is made (on the CPU: until its trial against the GPU is decided), at most [most] pages; then [reps] pages more. Waits for the
     * headroom to fall below [cool] first, when given.
     */
    private fun explore(s: Session, tuning: TileTuning?, w: Int, h: Int, reps: Int, most: Int, cool: Float?) {
        val page = SyntheticPage.draw(w, h)
        val waitedS = cool?.let { coolDown(it, COOL_TIME_MAX_S) } ?: 0L
        val before = state()
        fun chosen() = tuning?.let { keptChoice(it, s.fp16, s::geometryFor).getInt("size") } ?: s.size
        // A CPU session runs until its trial against the GPU is decided; a GPU one until pages chose its tile size.
        fun onTrial() = tuning?.engines != null && LibNcnn.gpu()?.name?.let { g -> listOf("fp16", "fp32").any { tuning.engine(g, it)?.onTrial == true } } == true
        fun pending() = if (s.model.onGpu) chosen() <= 0 else onTrial()
        val t0 = SystemClock.elapsedRealtime()
        var n = 0
        while (n < most && pending()) {
            val p0 = SystemClock.elapsedRealtime()
            val run = TileEngine.run(s, page, UNLIMITED)
            val ms = SystemClock.elapsedRealtime() - p0
            run.bitmap?.recycle()
            s.heard(run.stats)
            n++
            val later = run.stats.tileMs.take(run.stats.tiles).drop(1)
            log(
                JSONObject().put("explorePage", n).put("tile", run.stats.size).put("ms", ms).put("tiles", run.stats.planned).put("pace", TileTiming.pace(run.stats) ?: JSONObject.NULL).put("wallUs", TileTiming.pagePace(run.stats)?.wallUs ?: JSONObject.NULL)
                    .put("firstTileMs", run.stats.tileMs.firstOrNull() ?: JSONObject.NULL).put("worstLaterMs", later.maxOrNull() ?: JSONObject.NULL)
                    .put("chosen", chosen()).put("onTrial", onTrial()).put("thermal", state().opt("thermal")).put("gpuMhzAfter", clocksNow().gpuMhz ?: JSONObject.NULL)
            )
        }
        val exploreMs = SystemClock.elapsedRealtime() - t0
        val pages = ArrayList<Long>()
        val tileMs = ArrayList<Long>()
        val tileLater = ArrayList<Long>()
        val sizes = ArrayList<Int>()
        val clocks = ArrayList<DeviceClocks.Snapshot>()
        repeat(reps) {
            val running = AtomicBoolean(true)
            val sampler = thread(name = "ai-clocks") {
                var k = 0
                while (running.get()) {
                    if (k++ % 5 == 0) clocks += clocksNow()
                    Thread.sleep(20)
                }
            }
            val p0 = SystemClock.elapsedRealtime()
            val run = TileEngine.run(s, page, UNLIMITED)
            pages += SystemClock.elapsedRealtime() - p0
            running.set(false)
            sampler.join()
            run.bitmap?.recycle()
            s.heard(run.stats)
            sizes += run.stats.size
            tileMs += run.stats.tileMs.toList()
            tileLater += run.stats.tileMs.take(run.stats.tiles).drop(1)
        }
        log(
            JSONObject().put("explored", engineOf(s)).put("page", "${w}x$h").put("cooledS", waitedS).put("pagesToChoose", n).put("exploreMs", exploreMs)
                .put("tuned", tuning?.let { keptChoice(it, s.fp16, s::geometryFor) } ?: JSONObject.NULL).put("tiles", JSONArray(sizes.distinct()))
                .put("pageMs", Stats.summary(pages)).put("pages", JSONArray(pages)).put("tileMs", Stats.summary(tileMs)).put("tileLaterMs", Stats.summary(tileLater))
                .put("sysRun", DeviceClocks.summary(clocks)).put("before", before).put("after", state())
        )
        page.recycle()
    }

    // ------------------------------------------------------------------ limits

    private fun limits(s: Session, w: Int, h: Int) {
        val page = SyntheticPage.draw(w, h)
        // Shown 1.5 times larger, as a low-resolution page on a large screen: the model runs.
        val plan = Plan(w * 3 / 2, h * 3 / 2, 0.0, 0.0, w.toDouble(), h.toDouble())
        // A whole run's time, to set a limit it cannot meet.
        val t0 = SystemClock.elapsedRealtime()
        val full = AiPages.render(s, page, plan, Scaling.DEFAULT)
        val fullMs = SystemClock.elapsedRealtime() - t0
        save(full.bitmap, "ai-${engineOf(s)}.png")
        val limit = fullMs * 2 / 5
        val t1 = SystemClock.elapsedRealtime()
        val short = AiPages.render(s, page, plan, Scaling.DEFAULT, limits = PageLimits(timeoutMs = limit))
        val shortMs = SystemClock.elapsedRealtime() - t1
        val lanczos = BitmapUtils.resample(page, plan, false, Scaling.DEFAULT)
        val same = diff(pixels(lanczos), pixels(short.bitmap)).max
        save(lanczos, "lanczos.png")
        log(
            JSONObject().put("timeout", engineOf(s)).put("fullMs", fullMs).put("limitMs", limit)
                .put("fallback", short.run.fallback?.name ?: JSONObject.NULL).put("tilesRun", short.run.stats.tiles)
                .put("of", short.run.stats.planned).put("returnedMs", shortMs).put("maxDiffFromLanczos", same)
        )
        full.bitmap.recycle()
        short.bitmap.recycle()
        lanczos.recycle()

        var canceledAt = 0L
        var tilesAfter = -1
        var done = 0
        val t2 = SystemClock.elapsedRealtime()
        try {
            TileEngine.run(s, page, canceled = {
                if (done >= 3 && canceledAt == 0L) canceledAt = SystemClock.elapsedRealtime()
                done >= 3
            }, onTile = { d, _, _ -> done = d; if (canceledAt != 0L) tilesAfter++ })
        } catch (e: CancellationException) {
            log(JSONObject().put("cancel", engineOf(s)).put("tilesRun", done).put("stopMs", SystemClock.elapsedRealtime() - canceledAt).put("totalMs", SystemClock.elapsedRealtime() - t2))
        }
        page.recycle()
    }

    // ------------------------------------------------------------------ sustain

    /**
     * [rounds] runs of [s] on pages of [w] x [h] back to back for [seconds], each after a
     * [cooldown] s pause, a wait for the thermal headroom to fall below [cool] and an [idle]
     * s baseline ([EnergyMeter]); then the energy per page across valid rounds.
     */
    private fun sustain(s: Session, w: Int, h: Int, seconds: Int, rounds: Int, cooldown: Int, cool: Float, idle: Int) {
        val page = SyntheticPage.draw(w, h)
        val gate = AiConditions.gate(this)
        val meter = EnergyMeter(this)
        val engine = engineOf(s)
        val runs = EnergyRuns.Rounds()
        try {
            for (round in 0 until rounds) {
                if (cooldown > 0) Thread.sleep(cooldown * 1000L)
                val cooledS = coolDown(cool, COOL_TIME_MAX_S)
                val heat = ResampleRuns.Heat().apply { see(meter.thermal()) }
                val before = conditions()
                log(JSONObject().put("sustain", engine).put("round", round).put("cooledS", cooledS).put("start", state()))
                var stopped: Fallback? = null
                val run = meter.measure(idle, seconds, heat) { until ->
                    val t0 = SystemClock.elapsedRealtime()
                    var pages = 0
                    var made = EnergyMeter.Made(0)
                    while (SystemClock.elapsedRealtime() < until) {
                        val p0 = SystemClock.elapsedRealtime()
                        val ran = TileEngine.run(s, page, UNLIMITED, gate = gate)
                        ran.bitmap?.recycle()
                        log(
                            JSONObject().put("page", pages + 1).put("atS", (SystemClock.elapsedRealtime() - t0) / 1000)
                                .put("ms", SystemClock.elapsedRealtime() - p0).put("tiles", ran.stats.tiles)
                                .put("fallback", ran.fallback?.name ?: JSONObject.NULL).put("state", state())
                        )
                        if (ran.fallback != null) {
                            stopped = ran.fallback
                            break
                        }
                        pages++
                        made = EnergyMeter.Made(pages)
                    }
                    made
                }
                val after = conditions()
                heat.see(meter.thermal())
                val valid = before.getBoolean("valid") && after.getBoolean("valid") && heat.cool
                runs.add(run, valid)
                val line = JSONObject().put("sustained", engine).put("round", round).put("size", "${w}x$h").put("tile", s.size)
                    .put("stoppedBy", stopped?.name ?: JSONObject.NULL)
                meter.json(run, idle).let { m -> m.keys().forEach { line.put(it, m.get(it)) } }
                log(line.put("before", before).put("after", after).put("thermalPeak", heat.peak).put("valid", valid).put("end", state()))
            }
            log(meter.summary(engine, runs))
        } finally {
            page.recycle()
        }
    }

    // ------------------------------------------------------------------ download

    private fun download(ids: List<String>, cut: Int, keep: Boolean, w: Int, h: Int, fp16: Boolean, threads: Int) {
        val store = ModelStore.of(this)
        val page = SyntheticPage.draw(w, h)
        for (id in ids) {
            val m: FileSet = ModelCatalog.byId(id) ?: ShaderCatalog.byId(id)
                ?: run { log(JSONObject().put("download", id).put("failed", "not in the catalog")); null } ?: continue
            store.delete(m)
            val downloader = ModelDownloader(store)
            val result = JSONObject().put("download", id).put("bytes", m.bytes)
            try {
                if (cut > 0) {
                    var held = 0L
                    val t0 = SystemClock.elapsedRealtime()
                    try {
                        downloader.download(m, canceled = { held >= cut }) { done, _ -> held = done }
                    } catch (e: CancellationException) {
                        result.put("stoppedAt", store.bytesHeld(m)).put("stoppedMs", SystemClock.elapsedRealtime() - t0)
                    }
                }
                val t1 = SystemClock.elapsedRealtime()
                downloader.download(m)
                result.put("ms", SystemClock.elapsedRealtime() - t1).put("installed", store.installed(m))
                    .put("sha256", m.files.all { ModelDownloader.sha256(java.io.File(store.dir(m), it.name)) == it.sha256 })
                val session = if (m is CatalogModel) openAsReader(m, store.files(m)!!, fp16, threads) else null
                if (m is ShaderModel) {
                    result.put("opened", JSONObject.NULL).put("note", "a shader chain: time it with do shaders")
                } else if (session == null) {
                    result.put("opened", false)
                } else session.use { s ->
                    val run = TileEngine.run(s, page)
                    run.bitmap?.recycle()
                    result.put("opened", true).put("onGpu", s.model.onGpu).put("pageMs", run.stats.totalMs)
                        .put("fallback", run.fallback?.name ?: JSONObject.NULL)
                }
            } catch (e: Exception) {
                result.put("failed", "${e.javaClass.simpleName}: ${e.message}")
            }
            if (!keep) store.delete(m)
            log(result)
        }
        page.recycle()
    }

    // ------------------------------------------------------------------ import

    private fun importModel(param: File, bin: File, name: String?, step: String?) {
        val memory = ModelMemory.of(this)
        val reset = resetPeakRss()
        val t0 = SystemClock.elapsedRealtime()
        val state = ModelImports.importNow(this, listOf(Uri.fromFile(param), Uri.fromFile(bin)))
        val ms = SystemClock.elapsedRealtime() - t0
        val line = JSONObject().put("import", param.name).put("ms", ms).put("memoryMb", memory shr 20).put("peakRssMb", peakRssKb() / 1024).put("peakReset", reset)
        when (state) {
            is ImportState.Fit -> {
                line.put("fit", true).put("scale", state.scale).put("pageMs", state.pageMs)
                    .put("headroom", if (state.headroom.isNaN()) JSONObject.NULL else Stats.round1(state.headroom * 100.0) / 100)
                if (name != null) {
                    val at = AiStep.entries.firstOrNull { it.key == step } ?: ModelImports.steps(state.scale).first()
                    val m = ModelImports.saveNow(ModelStore.of(this), state, name, at)
                    line.put("saved", m.id).put("step", m.step.key)
                } else {
                    ModelStore.of(this).staging(state.id).deleteRecursively()
                }
            }
            is ImportState.Refused -> line.put("fit", false).put("refusal", state.why.name).put("neededMb", state.bytes shr 20)
                .put("limitMb", state.limit shr 20).put("pageMs", state.pageMs)
            else -> line.put("state", state.toString())
        }
        log(line)
    }

    // ------------------------------------------------------------------ survey

    private fun survey(dir: File, w: Int, h: Int, capS: Int, cool: Float, fp16: Boolean, threads: Int) {
        val params = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".param") }.sortedBy { it.path }.toList()
        log(JSONObject().put("survey", params.size).put("page", "${w}x$h").put("capS", capS).put("gpu", LibNcnn.gpu()?.name ?: JSONObject.NULL).put("state", state()))
        val page = SyntheticPage.draw(w, h)
        for (param in params) {
            val name = param.relativeTo(dir).path
            val waitedS = coolDown(cool)
            val files = ModelFiles(param, File(param.path.removeSuffix(".param") + ".bin"))
            val memory = ModelMemory.of(this)
            val reset = resetPeakRss()
            val t0 = SystemClock.elapsedRealtime()
            val opening = try {
                Sessions.attempt(LibNcnn, files, threads, gpu = true, fp16 = fp16, memoryBytes = memory)
            } catch (t: Throwable) {
                log(JSONObject().put("model", name).put("failed", "${t.javaClass.simpleName}: ${t.message}"))
                continue
            }
            val openMs = SystemClock.elapsedRealtime() - t0
            val session = opening.session
            if (session == null) {
                log(
                    JSONObject().put("model", name).put("opened", false).put("refusal", opening.refusal?.name ?: JSONObject.NULL)
                        .put("neededMb", opening.bytes shr 20).put("memoryMb", memory shr 20).put("openMs", openMs).put("waitedS", waitedS)
                        .put("peakRssMb", peakRssKb() / 1024).put("peakReset", reset)
                )
                continue
            }
            session.use { s ->
                val g = s.geometry
                val before = state()
                val p0 = SystemClock.elapsedRealtime()
                val run = TileEngine.run(s, page, PageLimits(timeoutMs = capS * 1000L))
                val pageMs = SystemClock.elapsedRealtime() - p0
                run.bitmap?.recycle()
                val tiles = run.stats.tileMs
                // Cut short: the first tile (the GPU's warm-up) once, the rest at their pace; null before a pace.
                val estimate: Any = if (run.fallback == null) pageMs else run.stats.fullMs ?: JSONObject.NULL
                log(
                    JSONObject().put("model", name).put("opened", true).put("openMs", openMs).put("waitedS", waitedS)
                        .put("onGpu", s.model.onGpu).put("fp16", s.fp16).put("scale", g.scale).put("trim", g.trim).put("context", g.context)
                        .put("margin", g.margin).put("tile", s.size).put("memoryMb", memory shr 20).put("peakRssMb", peakRssKb() / 1024)
                        .put("peakReset", reset).put("tiles", run.stats.planned).put("tilesRun", run.stats.tiles)
                        .put("fallback", run.fallback?.name ?: JSONObject.NULL).put("pageMs", pageMs).put("estimatedMs", estimate)
                        .put("tileMs", Stats.summary(tiles.toList())).put("graphicsMb", graphicsKb() / 1024)
                        .put("before", before).put("after", state())
                )
            }
        }
        page.recycle()
        log(JSONObject().put("surveyed", params.size).put("state", state()))
    }

    // ------------------------------------------------------------------ shaders

    private fun shaders(ids: List<String>, pages: List<Pair<Int, Int>>, tiles: List<Int>, reps: Int, cool: Float?, save: Boolean, off: Boolean, inputs: List<File> = emptyList()) {
        val store = ModelStore.of(this)
        val available = GlesShaders.available
        log(
            JSONObject().put("shaders", ids.size).put("available", available).put("renderer", GlesShaders.renderer ?: JSONObject.NULL)
                .put("floatBytes", GlesShaders.floatBytes).put("maxSide", GlesShaders.maxSide).put("state", state())
        )
        val chains = ids.mapNotNull { id ->
            ShaderCatalog.byId(id) ?: run { log(JSONObject().put("shader", id).put("failed", "not in the catalog")); null }
        }
        for (m in chains) {
            if (!store.installed(m)) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    ModelDownloader(store).download(m)
                    log(JSONObject().put("shader", m.id).put("downloaded", m.bytes).put("ms", SystemClock.elapsedRealtime() - t0))
                } catch (e: Exception) {
                    log(JSONObject().put("shader", m.id).put("failed", "download: ${e.javaClass.simpleName}: ${e.message}"))
                    continue
                }
            }
            val files = store.shaderFiles(m)!!
            val memory = ModelMemory.of(this)
            val t0 = SystemClock.elapsedRealtime()
            val opening = ShaderSessions.attempt(GlesShaders, { files.map { it.readText() } }, m.scale, memory, cache = ReaderAi.programsIn(this))
            val openMs = SystemClock.elapsedRealtime() - t0
            val s = opening.session
            if (s == null) {
                log(JSONObject().put("shader", m.id).put("opened", false).put("refusal", opening.refusal?.name ?: JSONObject.NULL).put("neededMb", opening.bytes shr 20).put("openMs", openMs))
                continue
            }
            s.use {
                val g = s.geometry
                log(
                    JSONObject().put("shader", m.id).put("opened", true).put("openMs", openMs).put("scale", g.scale).put("context", g.context)
                        .put("margin", g.margin).put("tile", s.size).put("memoryMb", memory shr 20).put("graphicsMb", graphicsKb() / 1024)
                )
                for (input in inputs) shaderInput(m.id, s, input)
                for ((w, h) in pages.takeIf { inputs.isEmpty() }.orEmpty()) {
                    val page = SyntheticPage.draw(w, h)
                    if (save) {
                        val name = "shader-page-${w}x$h.png"
                        if (!File(out.parentFile, name).isFile) save(page, name)
                    }
                    // 0: the session's own tile for the page, as the reader runs it.
                    for (asked in tiles.ifEmpty { listOf(0) }.filter { it == 0 || TilePlan.fits(it, g) }) {
                        val waitedS = cool?.let { coolDown(it, COOL_TIME_MAX_S) } ?: 0L
                        val session = if (asked == 0) s else Session(s.model, g, asked)
                        val size = session.sizeFor(w, h)
                        val before = state()
                        val w0 = SystemClock.elapsedRealtime()
                        TileEngine.run(session, page, UNLIMITED).bitmap?.recycle()
                        val warmMs = SystemClock.elapsedRealtime() - w0
                        val times = ArrayList<Long>()
                        val tileMs = ArrayList<Long>()
                        var planned = 0
                        var fallback: Fallback? = null
                        for (r in 0 until reps) {
                            val p0 = SystemClock.elapsedRealtime()
                            val run = TileEngine.run(session, page, UNLIMITED)
                            times += SystemClock.elapsedRealtime() - p0
                            tileMs += run.stats.tileMs.toList()
                            planned = run.stats.planned
                            fallback = fallback ?: run.fallback
                            run.bitmap?.recycle()
                        }
                        log(
                            JSONObject().put("shaderTime", m.id).put("page", "${w}x$h").put("tile", size).put("tiles", planned).put("cooledS", waitedS)
                                .put("warmUpMs", warmMs).put("pageMs", Stats.summary(times)).put("tileMs", Stats.summary(tileMs))
                                .put("fallback", fallback?.name ?: JSONObject.NULL).put("graphicsMb", graphicsKb() / 1024).put("before", before).put("after", state())
                        )
                    }
                    // Tiles of another size meet elsewhere: any difference is a seam.
                    val main = TileEngine.run(s, page, UNLIMITED).bitmap
                    val other = listOf(256, 192).firstOrNull { it != s.sizeFor(w, h) && TilePlan.fits(it, g) }
                    val small = other?.let { TileEngine.run(Session(s.model, g, it), page, UNLIMITED).bitmap }
                    val line = JSONObject().put("shaderSeams", m.id).put("page", "${w}x$h").put("tile", s.sizeFor(w, h)).put("against", other ?: JSONObject.NULL)
                    if (main != null && small != null) {
                        val d = diff(pixels(main), pixels(small))
                        line.put("maxDiff", d.max).put("over2", d.over2)
                    } else {
                        line.put("failed", true)
                    }
                    log(line)
                    if (save && main != null) save(main, "shader-${m.id}-${w}x$h.png")
                    main?.recycle()
                    small?.recycle()
                    var done = 0
                    var canceledAt = 0L
                    try {
                        TileEngine.run(s, page, UNLIMITED, canceled = {
                            if (done >= 3 && canceledAt == 0L) canceledAt = SystemClock.elapsedRealtime()
                            done >= 3
                        }, onTile = { d, _, _ -> done = d })
                        log(JSONObject().put("shaderCancel", m.id).put("page", "${w}x$h").put("failed", "ran to the end"))
                    } catch (e: CancellationException) {
                        log(JSONObject().put("shaderCancel", m.id).put("page", "${w}x$h").put("tilesRun", done).put("stopMs", SystemClock.elapsedRealtime() - canceledAt))
                    }
                    page.recycle()
                }
            }
        }
        val first = chains.firstOrNull { store.installed(it) }
        if (off && first != null) {
            val files = store.shaderFiles(first)!!
            val line = GlesShaders.whileOff {
                val o = ShaderSessions.attempt(GlesShaders, { files.map { it.readText() } }, first.scale, ModelMemory.of(this))
                o.session?.close()
                JSONObject().put("shaderOff", first.id).put("available", GlesShaders.available).put("opened", o.session != null).put("refusal", o.refusal?.name ?: JSONObject.NULL)
            }
            log(line.put("availableAfter", GlesShaders.available))
        }
        log(JSONObject().put("shaded", chains.size).put("state", state()))
    }

    /** [input] (an image file) through [s] at its own tile, the output saved as `shader-<id>-<image name>.png`. */
    private fun shaderInput(id: String, s: Session, input: File) {
        val line = JSONObject().put("shaderInput", id).put("input", input.name)
        val page = runCatching { BitmapFactory.decodeFile(input.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }) }.getOrNull()
        if (page == null) {
            log(line.put("failed", "unreadable"))
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val run = TileEngine.run(s, page, UNLIMITED)
        line.put("page", "${page.width}x${page.height}").put("tile", s.sizeFor(page.width, page.height)).put("ms", SystemClock.elapsedRealtime() - t0)
        val result = run.bitmap
        if (result == null) {
            log(line.put("failed", run.fallback?.name ?: "no output"))
        } else {
            val name = "shader-$id-${input.nameWithoutExtension}.png"
            save(result, name)
            log(line.put("saved", name))
            result.recycle()
        }
        page.recycle()
    }

    /**
     * The GLES runner against the CPU on [ShaderReference]'s chain, per synthetic page size: at
     * the page's own tile and at 192 px tiles, PSNR and the largest difference (codes).
     */
    private fun shaderReference(pages: List<Pair<Int, Int>>, save: Boolean) {
        val o = ShaderSessions.attempt(GlesShaders, { listOf(ShaderReference.CHAIN) }, 2, ModelMemory.of(this))
        val s = o.session
        if (s == null) {
            log(JSONObject().put("shaderRef", false).put("available", GlesShaders.available).put("refusal", o.refusal?.name ?: JSONObject.NULL))
            return
        }
        s.use {
            val g = s.geometry
            log(
                JSONObject().put("shaderRef", true).put("renderer", GlesShaders.renderer ?: JSONObject.NULL).put("floatBytes", GlesShaders.floatBytes)
                    .put("context", g.context).put("margin", g.margin).put("tile", s.size)
            )
            for ((w, h) in pages) {
                val page = SyntheticPage.draw(w, h)
                val t0 = SystemClock.elapsedRealtime()
                val truth = ShaderReference.render(page)
                val cpuMs = SystemClock.elapsedRealtime() - t0
                if (save) save(truth, "shaderref-cpu-${w}x$h.png")
                for (session in listOf(s, Session(s.model, g, 192)).filter { TilePlan.fits(it.size, g) }) {
                    val out = TileEngine.run(session, page, UNLIMITED).bitmap
                    val line = JSONObject().put("shaderRef", "${w}x$h").put("tile", session.sizeFor(w, h)).put("cpuMs", cpuMs)
                    if (out == null) {
                        log(line.put("failed", true))
                        continue
                    }
                    val c = ShaderReference.compare(out, truth)
                    log(line.put("psnr", c.psnr).put("maxDiff", c.maxDiff).put("meanDiff", Stats.round1(c.meanDiff * 100) / 100))
                    if (save) save(out, "shaderref-gpu-${w}x$h-${session.sizeFor(w, h)}.png")
                    out.recycle()
                }
                truth.recycle()
                page.recycle()
            }
        }
    }

    // ------------------------------------------------------------------ a3

    private class A3Open(val session: Session, val cpuRef: (() -> Session?)?, val openMs: Long)

    /**
     * [ref] opened on the GPU as [kind] says: an ncnn `.param` path (`ncnn`, its `.bin` beside it),
     * a catalog model or shader chain by id (`catalog`, `shader`; downloaded first when missing)
     * or an imported model by id (`user`). For ncnn, also how to open it on the CPU (the seam
     * check's reference); null when it does not open.
     */
    private fun a3Open(kind: String, ref: String, fp16: Boolean, threads: Int): A3Open? {
        val store = ModelStore.of(this)
        val t0 = SystemClock.elapsedRealtime()
        if (kind == "shader") {
            val m = ShaderCatalog.byId(ref) ?: return null
            if (!store.installed(m)) ModelDownloader(store).download(m)
            val files = store.shaderFiles(m)!!
            val s = ShaderSessions.attempt(GlesShaders, { files.map { it.readText() } }, m.scale, ModelMemory.of(this), cache = ReaderAi.programsIn(this)).session
                ?: return null
            return A3Open(s, null, SystemClock.elapsedRealtime() - t0)
        }
        val catalog = if (kind == "catalog") ModelCatalog.byId(ref) ?: return null else null
        val files = when (kind) {
            "catalog" -> {
                if (!store.installed(catalog!!)) ModelDownloader(store).download(catalog)
                store.files(catalog)!!
            }
            "user" -> store.userFiles(store.userDir(ref))
            else -> ModelFiles(File(ref), File(ref.removeSuffix(".param") + ".bin"))
        }
        val s = openAsReader(catalog, files, fp16, threads) ?: return null
        return A3Open(s, { Sessions.open(LibNcnn, files, threads, gpu = false) }, SystemClock.elapsedRealtime() - t0)
    }

    /**
     * [files] opened on the GPU; a catalog model the catalog runs untiled ([CatalogModel.untiled]) as the reader
     * opens it, within the device's model memory, so a page that fits runs in one go.
     */
    private fun openAsReader(m: CatalogModel?, files: ModelFiles, fp16: Boolean, threads: Int): Session? {
        val untiled = m?.untiled ?: return Sessions.open(LibNcnn, files, threads, gpu = true, fp16 = fp16)
        return Sessions.open(LibNcnn, files, threads, gpu = true, fp16 = fp16, memoryBytes = ModelMemory.of(this), untiled = untiled)
    }

    /** Waits for thermal status none and headroom below [below], up to [COOL_TIME_MAX_S]; the seconds waited. */
    private fun a3Cool(below: Float): Long {
        val waited = coolDown(below, COOL_TIME_MAX_S, statusNone = true)
        Thread.sleep(HEADROOM_GAP_MS)
        return waited
    }

    /** Thermal status, headroom now and forecast 10 s ahead, battery level and plug. */
    private fun a3State(): JSONObject {
        if (Build.VERSION.SDK_INT < 30) return state()
        val power = getSystemService(PowerManager::class.java)
        val now = power.getThermalHeadroom(0)
        Thread.sleep(HEADROOM_GAP_MS)
        val forecast = power.getThermalHeadroom(10)
        fun r(f: Float): Any = if (f.isNaN()) JSONObject.NULL else Stats.round1(f * 100.0) / 100
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return JSONObject().put("thermal", power.currentThermalStatus).put("headroom", r(now)).put("forecast10s", r(forecast))
            .put("level", sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1)
            .put("plugged", (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
    }

    private fun mem(): A3Runs.Mem {
        val mi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        return A3Runs.Mem(rssKb(), mi.totalPss.toLong(), mi.getMemoryStat("summary.graphics")?.toLongOrNull() ?: 0L)
    }

    /** Until [stop], on a thread of its own: resident memory every 20 ms; PSS, graphics memory and the clocks every 100 ms. */
    private inner class RunSampler {
        val peaks = A3Runs.Peaks(mem())
        val clocks = ArrayList<DeviceClocks.Snapshot>()
        private val running = AtomicBoolean(true)
        private val worker = thread(name = "a3-sampler") {
            var n = 0
            while (running.get()) {
                if (n++ % 5 == 0) {
                    peaks.see(mem())
                    clocks += clocksNow()
                } else {
                    peaks.seeRss(rssKb())
                }
                Thread.sleep(20)
            }
        }

        /** Ends sampling; [peaks] and [clocks] are complete once it returns. */
        fun stop(): RunSampler {
            running.set(false)
            worker.join()
            return this
        }
    }

    private fun a3(
        kind: String, ref: String, w: Int, h: Int, tiles: List<Int>, reps: Int, cool: Float, stops: Int, seam: List<Int>?,
        fp16: Boolean, threads: Int, label: String?, seamOnly: Boolean, seamCpu: Boolean = true, save: Boolean = false, buffers: Boolean = false
    ) {
        val name = label ?: ref.substringAfterLast('/')
        val m0 = mem()
        val opened = a3Open(kind, ref, fp16, threads) ?: return log(JSONObject().put("a3", name).put("failed", "open"))
        val m1 = mem()
        opened.session.use { s ->
            val g = s.geometry
            log(
                JSONObject().put("a3open", name).put("kind", kind).put("ms", opened.openMs).put("onGpu", s.model.onGpu).put("fp16", s.fp16)
                    .put("scale", g.scale).put("trim", g.trim).put("context", g.context).put("margin", g.margin).put("tile", s.size)
                    .put("own", s.sizeFor(w, h)).put("pssOpenMb", (m1.pssKb - m0.pssKb) / 1024).put("graphicsOpenMb", (m1.graphicsKb - m0.graphicsKb) / 1024)
            )
            val page = SyntheticPage.draw(w, h)
            for (size in tiles.filter { (it == 0 || TilePlan.fits(it, g)) && !seamOnly }) {
                val waited = a3Cool(cool)
                val before = a3State()
                // 0: the session as opened, a page in one go where it runs untiled.
                val session = if (size == 0) s else Session(s.model, g, size)
                if (buffers) {
                    a3Buffers(name, session, page, size, reps, waited)
                    continue
                }
                val warmSampler = RunSampler()
                val w0 = SystemClock.elapsedRealtime()
                val warm = TileEngine.run(session, page, UNLIMITED)
                val warmMs = SystemClock.elapsedRealtime() - w0
                warmSampler.stop()
                warm.bitmap?.recycle()
                val pages = ArrayList<Long>()
                val tileMs = ArrayList<Long>()
                var planned = 0
                var fallback: Fallback? = warm.fallback
                val sampler = RunSampler()
                for (r in 0 until reps) {
                    val p0 = SystemClock.elapsedRealtime()
                    val run = TileEngine.run(session, page, UNLIMITED)
                    pages += SystemClock.elapsedRealtime() - p0
                    tileMs += run.stats.tileMs.toList()
                    planned = run.stats.planned
                    fallback = fallback ?: run.fallback
                    run.bitmap?.recycle()
                }
                sampler.stop()
                val after = a3State()
                // Pages canceled half way through, by the median page time.
                val median = Stats.percentile(pages.sorted(), 50)
                val stopped = (0 until stops).map { a3Stop(session, page, median / 2) }
                log(
                    JSONObject().put("a3time", name).put("kind", kind).put("page", "${w}x$h").put("tile", size).put("whole", size == 0 && s.whole(w, h)).put("pieces", if (size == 0) s.pieces(w, h)?.size ?: 0 else 0).put("tiles", planned).put("cooledS", waited)
                        .put("warmUpMs", warmMs).put("pages", JSONArray(pages)).put("pageMs", Stats.summary(pages)).put("tileMs", Stats.summary(tileMs))
                        .put("fallback", fallback?.name ?: JSONObject.NULL)
                        .put("memWarm", warmSampler.peaks.toJson()).put("mem", sampler.peaks.toJson()).put("sysRun", DeviceClocks.summary(sampler.clocks))
                        .put("stops", A3Runs.stopsJson(stopped)).put("before", before).put("after", after)
                )
            }
            page.recycle()
            if (seam != null) a3Seams(name, s, opened.cpuRef, tiles, seam[0], seam[1], seamCpu, save)
        }
        log(JSONObject().put("a3closed", name).put("graphicsMb", graphicsKb() / 1024))
    }

    /** A checksum of [b]'s pixels, read 64 rows at a time: a large page whole would crowd the Java heap. */
    private fun crcOf(b: Bitmap): Long {
        val crc = CRC32()
        val px = IntArray(b.width * 64)
        val bytes = ByteBuffer.allocate(px.size * 4)
        for (y in 0 until b.height step 64) {
            val rows = minOf(64, b.height - y)
            b.getPixels(px, 0, b.width, 0, y, b.width, rows)
            bytes.asIntBuffer().put(px, 0, b.width * rows)
            crc.update(bytes.array(), 0, b.width * rows * 4)
        }
        return crc.value
    }

    /** [page] through [session], its tiles [size] px, [reps] times each way: with shared GPU buffers and with ncnn's pool, in turns ([A3Runs.bothWays]). */
    private fun a3Buffers(name: String, session: Session, page: Bitmap, size: Int, reps: Int, waited: Long) {
        val times = mapOf(false to ArrayList<Long>(), true to ArrayList())
        val sums = HashSet<Long>()
        var whole = true
        try {
            for (shared in listOf(false, true)) {
                TileEngine.sharing = shared
                TileEngine.run(session, page, UNLIMITED).bitmap?.recycle()
            }
            for ((i, shared) in A3Runs.bothWays(reps).withIndex()) {
                TileEngine.sharing = shared
                val before = a3State()
                val sampler = RunSampler()
                val t0 = SystemClock.elapsedRealtime()
                val run = TileEngine.run(session, page, UNLIMITED)
                val ms = SystemClock.elapsedRealtime() - t0
                sampler.stop()
                val sum = run.bitmap?.let { b -> crcOf(b).also { b.recycle() } }
                if (sum == null) whole = false else sums += sum
                times.getValue(shared) += ms
                log(
                    JSONObject().put("a3page", name).put("n", i).put("shared", shared).put("page", "${page.width}x${page.height}").put("tile", size).put("tiles", run.stats.planned)
                        .put("ms", ms).put("tileMs", Stats.summary(run.stats.tileMs.drop(1))).put("fallback", run.fallback?.name ?: JSONObject.NULL).put("crc", sum ?: JSONObject.NULL)
                        .put("mem", sampler.peaks.toJson()).put("sysRun", DeviceClocks.summary(sampler.clocks)).put("before", before).put("after", a3State())
                )
            }
        } finally {
            TileEngine.sharing = null
        }
        log(
            JSONObject().put("a3buffers", name).put("page", "${page.width}x${page.height}").put("tile", size).put("cooledS", waited)
                .put("pooledMs", Stats.summary(times.getValue(false))).put("sharedMs", Stats.summary(times.getValue(true))).put("same", whole && sums.size == 1)
        )
    }

    /** [page] through [session], canceled [afterMs] after it starts: how long it took to stop; null when it ran to the end first. */
    private fun a3Stop(session: Session, page: Bitmap, afterMs: Long): A3Runs.Stop? {
        val cancelAt = SystemClock.elapsedRealtime() + afterMs
        var done = 0
        return try {
            TileEngine.run(session, page, UNLIMITED, canceled = { SystemClock.elapsedRealtime() >= cancelAt }, onTile = { d, _, _ -> done = d }).bitmap?.recycle()
            null
        } catch (e: CancellationException) {
            A3Runs.Stop(afterMs, SystemClock.elapsedRealtime() - cancelAt, done)
        }
    }

    /**
     * Seams at each tile size on a [w] x [h] synthetic page: ncnn against the CPU's fp32 run of the
     * whole page (with [cpuCheck]), split into pixels within 2 of a tile join and the rest (pass: joins no worse than
     * the rest plus one code); shaders against the same chain in other tiles (pass: at most 1 code).
     * A page run in pieces ([Session.pieces], size 0) against the next size's tiles: `cuts`, the
     * difference within [CUT_BAND] px of each cut against the rest ([cutBands]); with [save],
     * crops around each cut of both outputs, the page and their difference times 16 as PNG, and both whole outputs.
     */
    private fun a3Seams(name: String, s: Session, cpuRef: (() -> Session?)?, tiles: List<Int>, w: Int, h: Int, cpuCheck: Boolean = true, save: Boolean = false) {
        val page = SyntheticPage.draw(w, h)
        val g = s.geometry
        val ow = w * g.scale
        // CPU fp32 in 320 px tiles (joins apart from every size tested): a whole-page tile of a wide model needs gigabytes.
        val reference: IntArray? = cpuRef?.takeIf { cpuCheck }?.invoke()?.use { cpu ->
            val whole = Session(cpu.model, cpu.geometry, 320)
            TileEngine.run(whole, page, UNLIMITED).bitmap?.let { b -> pixels(b).also { b.recycle() } }
        }
        val outs = tiles.filter { it == 0 || TilePlan.fits(it, g) }.associateWith { size ->
            TileEngine.run(if (size == 0) s else Session(s.model, g, size), page, UNLIMITED).bitmap?.let { b -> pixels(b).also { b.recycle() } }
        }
        for ((size, out) in outs) {
            val line = JSONObject().put("a3seam", name).put("page", "${w}x$h").put("tile", size)
            if (out == null) {
                log(line.put("failed", true))
                continue
            }
            val pieces = if (size == 0) s.pieces(w, h) else null
            if (size == 0) line.put("pieces", pieces?.size ?: 0)
            val plan = pieces ?: if (size == 0) emptyList() else TilePlan.tiles(w, h, size, g)
            val joinX = plan.map { it.dx }.filter { it > 0 }.toSet()
            val joinY = plan.map { it.dy }.filter { it > 0 }.toSet()
            val nearX = BooleanArray(ow) { x -> joinX.any { abs(x - it) <= 2 } }
            val nearY = BooleanArray(h * g.scale) { y -> joinY.any { abs(y - it) <= 2 } }
            fun split(other: IntArray): Pair<Int, Int> {
                var atJoin = 0
                var rest = 0
                for (i in out.indices) {
                    var d = 0
                    for (sh in 0..16 step 8) d = max(d, abs(((out[i] shr sh) and 0xFF) - ((other[i] shr sh) and 0xFF)))
                    if (nearX[i % ow] || nearY[i / ow]) atJoin = max(atJoin, d) else rest = max(rest, d)
                }
                return atJoin to rest
            }
            if (reference != null) {
                val (j, r) = split(reference)
                line.put("vsCpuJoinMax", j).put("vsCpuRestMax", r).put("pass", j <= r + 1)
            }
            val otherSize = outs.keys.firstOrNull { it != size && outs[it] != null }
            if (otherSize != null) {
                val d = diff(out, outs[otherSize]!!)
                line.put("vsTile", otherSize).put("vsTileMax", d.max).put("vsTileOver2", d.over2).put("vsTileMean", Stats.round1(d.mean * 100) / 100)
                // Without a margin-wide border, where a page in one go sees the model's own padding and tiles the repeated edge.
                val inner = (g.margin * g.scale).let { b -> outs[otherSize]!!.indices.filter { i -> (i % ow) in b until ow - b && (i / ow) in b until h * g.scale - b } }
                if (inner.isNotEmpty()) line.put("vsTileInnerMax", diff(IntArray(inner.size) { out[inner[it]] }, IntArray(inner.size) { outs[otherSize]!![inner[it]] }).max)
                if (pieces != null && pieces.size > 1) {
                    val cutX = joinX.sorted()
                    val cutY = joinY.sorted()
                    line.put("cuts", cutBands(out, outs[otherSize]!!, ow, h * g.scale, cutX, cutY, g.margin * g.scale))
                    if (save) {
                        saveCuts(name, page, out, outs[otherSize]!!, ow, h * g.scale, cutX, cutY, otherSize)
                        for ((kind, px) in listOf("pieces" to out, "tiles$otherSize" to outs[otherSize]!!)) {
                            val full = Bitmap.createBitmap(px, ow, h * g.scale, Bitmap.Config.ARGB_8888)
                            save(full, "a3full-$name-$kind.png")
                            full.recycle()
                        }
                    }
                }
                if (reference == null) line.put("pass", d.max <= 1)
            }
            log(line)
        }
        page.recycle()
    }

    /** A shader chain against its ncnn twin on one synthetic page: PSNR (RGB and BT.601 luma), largest difference; both outputs saved. */
    private fun a3Psnr(shader: String, param: String, w: Int, h: Int, tile: Int, fp16: Boolean, threads: Int) {
        val page = SyntheticPage.draw(w, h)
        val outs = listOf("shader" to shader, "ncnn" to param).map { (kind, ref) ->
            a3Open(kind, ref, fp16, threads)?.session?.use { s ->
                val size = if (TilePlan.fits(tile, s.geometry)) tile else s.size
                TileEngine.run(Session(s.model, s.geometry, size), page, UNLIMITED).bitmap
            }
        }
        val (a, b) = outs
        val line = JSONObject().put("a3psnr", shader).put("twin", param.substringAfterLast('/')).put("page", "${w}x$h").put("tile", tile)
        if (a == null || b == null || a.width != b.width || a.height != b.height) {
            log(line.put("failed", true))
        } else {
            save(a, "a3-$shader-shader-${w}x$h.png")
            save(b, "a3-$shader-ncnn-${w}x$h.png")
            val pa = pixels(a)
            val pb = pixels(b)
            val ow = a.width
            val oh = a.height
            log(line.put("whole", psnr(pa, pb, ow, oh, 0)).put("inner16", psnr(pa, pb, ow, oh, 16 * ow / w)))
        }
        a?.recycle()
        b?.recycle()
        page.recycle()
    }

    // ------------------------------------------------------------------ gray

    private fun gray(ids: List<String>, param: File?, engines: List<Boolean>, w: Int, h: Int, fp16: Boolean, threads: Int, cool: Float) {
        val store = ModelStore.of(this)
        val models: List<Pair<String, ModelFiles?>> = if (param != null) {
            listOf(param.name to ModelFiles(param, File(param.path.removeSuffix(".param") + ".bin")).takeIf { param.isFile && it.bin.isFile })
        } else {
            val (chains, ncnn) = ids.partition { ShaderCatalog.byId(it) != null }
            for (id in chains) log(JSONObject().put("grayModel", id).put("failed", "a shader chain: gray runs ncnn models only"))
            ncnn.map { id -> id to ModelCatalog.byId(id)?.let(store::files) }
        }
        val page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(GrayRuns.screentone(w, h), 0, w, 0, 0, w, h)
            setHasAlpha(false)
        }
        save(page, "gray-page.png")
        log(
            JSONObject().put("gray", models.size).put("page", "${w}x$h").put("pageGray", GrayPages.isGray(page))
                .put("gpu", LibNcnn.gpu()?.name ?: JSONObject.NULL).put("state", state())
        )
        // Shown smaller than its pixels, as descreened pages usually are.
        val plan = Plan(w * 3 / 4, h * 3 / 4, 0.0, 0.0, w.toDouble(), h.toDouble())
        for ((name, files) in models) {
            if (files == null) {
                log(JSONObject().put("grayModel", name).put("failed", "not installed (do download --ez keep true)"))
                continue
            }
            for (gpu in engines) {
                val asked = if (gpu) "gpu" else "cpu"
                val session = Sessions.open(LibNcnn, files, threads, gpu = gpu, fp16 = fp16)
                if (session == null) {
                    log(JSONObject().put("grayModel", name).put("engine", asked).put("failed", "open"))
                    continue
                }
                session.use { s ->
                    val line = JSONObject().put("grayModel", name).put("engine", asked).put("onGpu", s.model.onGpu).put("fp16", s.fp16)
                        .put("tile", s.size).put("scale", s.geometry.scale)
                    GrayRuns.engineProblem(gpu, s.model.onGpu)?.let { log(line.put("failed", it)); return@use }
                    // The model's own output: gray false keeps its color, whatever the page is.
                    line.put("cooledS", coolDown(cool, COOL_TIME_MAX_S)).put("before", state())
                    val t0 = SystemClock.elapsedRealtime()
                    val rawRun = TileEngine.run(s, page, UNLIMITED, gray = false)
                    line.put("rawMs", SystemClock.elapsedRealtime() - t0).put("rawGray", rawRun.gray)
                    val raw = rawRun.bitmap?.let { b ->
                        val px = pixels(b)
                        val spread = GrayRuns.spread(px, b.width)
                        if (spread.max > 0) save(b, "gray-$name-$asked-raw.png")
                        b.recycle()
                        spread
                    }
                    // The page as the reader shows it: the chain finds the page gray and collapses each model's output.
                    line.put("shownCooledS", coolDown(cool, COOL_TIME_MAX_S))
                    val chain = AiPages.chain(listOf(s), page, plan, Scaling.DEFAULT, limits = UNLIMITED)
                    val shown = chain.bitmap?.let { b -> GrayRuns.spread(pixels(b), b.width).also { b.recycle() } }
                    line.put("raw", raw?.let(::spreadJson) ?: JSONObject.NULL).put("rawFallback", rawRun.fallback?.name ?: JSONObject.NULL)
                        .put("shown", shown?.let(::spreadJson) ?: JSONObject.NULL).put("chainRan", chain.ran)
                        .put("chainFallback", chain.fallback?.name ?: JSONObject.NULL).put("after", state())
                    GrayRuns.runProblem(rawRun.gray, rawRun.fallback, chain.ran, chain.fallback)?.let { line.put("failed", it) }
                    log(line)
                }
            }
        }
        page.recycle()
        log(JSONObject().put("grayed", models.size).put("state", state()))
    }

    private fun spreadJson(s: GrayRuns.Spread): JSONObject =
        JSONObject().put("max", s.max).put("mean", Stats.round1(s.mean * 100) / 100).put("over2", s.over2).put("over16", s.over16)
            .put("at", if (s.atX < 0) JSONObject.NULL else "${s.atX},${s.atY}")

    /**
     * Waits, up to [maxS] seconds, for the thermal headroom to fall below [below] (and with
     * [statusNone], the thermal status to be none); the seconds waited.
     */
    private fun coolDown(below: Float, maxS: Int = COOL_MAX_S, statusNone: Boolean = false): Long {
        if (Build.VERSION.SDK_INT < 30) return 0
        val power = getSystemService(PowerManager::class.java)
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < maxS * 1000L) {
            val h = power.getThermalHeadroom(0)
            if (!h.isNaN() && h < below && (!statusNone || power.currentThermalStatus == PowerManager.THERMAL_STATUS_NONE)) break
            Thread.sleep(5_000)
        }
        return (SystemClock.elapsedRealtime() - t0) / 1000
    }

    /**
     * [a] against [b] (both [ow] x [oh]) without a [border] px frame: per cut (vertical at
     * [cutX], horizontal at [cutY]) the pixels within [CUT_BAND] of it, `bands` all of those,
     * `rest` the pixels farther from every cut; each with its largest and mean difference and
     * pixels over 2 codes (max over RGB).
     */
    private fun cutBands(a: IntArray, b: IntArray, ow: Int, oh: Int, cutX: List<Int>, cutY: List<Int>, border: Int): JSONObject {
        class Acc { var max = 0; var sum = 0L; var n = 0L; var over2 = 0L
            fun add(d: Int) { max = max(max, d); sum += d; n++; if (d > 2) over2++ }
            fun json(): JSONObject = JSONObject().put("max", max).put("mean", if (n == 0L) 0.0 else Stats.round1(sum * 1000.0 / n) / 1000).put("over2", over2).put("px", n)
        }
        val perX = cutX.associateWith { Acc() }
        val perY = cutY.associateWith { Acc() }
        val bands = Acc()
        val rest = Acc()
        for (y in border until oh - border) for (x in border until ow - border) {
            val i = y * ow + x
            var d = 0
            for (sh in 0..16 step 8) d = max(d, abs(((a[i] shr sh) and 0xFF) - ((b[i] shr sh) and 0xFF)))
            var near = false
            for (c in cutX) if (abs(x - c) < CUT_BAND) { perX[c]!!.add(d); near = true }
            for (c in cutY) if (abs(y - c) < CUT_BAND) { perY[c]!!.add(d); near = true }
            if (near) bands.add(d) else rest.add(d)
        }
        val each = JSONArray()
        for ((c, acc) in perX) each.put(acc.json().put("x", c))
        for ((c, acc) in perY) each.put(acc.json().put("y", c))
        return JSONObject().put("band", CUT_BAND).put("bands", bands.json()).put("rest", rest.json()).put("each", each)
    }

    /** Crops [CUT_CROP] px square around the middle of each cut: [page], [pieces]' output, [tiles]' output and their difference times 16, as PNG. */
    private fun saveCuts(name: String, page: Bitmap, pieces: IntArray, tiles: IntArray, ow: Int, oh: Int, cutX: List<Int>, cutY: List<Int>, tile: Int) {
        val centers = cutX.map { "x$it" to (it to oh / 2) } + cutY.map { "y$it" to (ow / 2 to it) }
        for ((label, c) in centers) {
            val x0 = (c.first - CUT_CROP / 2).coerceIn(0, max(0, ow - CUT_CROP))
            val y0 = (c.second - CUT_CROP / 2).coerceIn(0, max(0, oh - CUT_CROP))
            val cw = minOf(CUT_CROP, ow)
            val ch = minOf(CUT_CROP, oh)
            fun crop(px: IntArray, f: (Int, Int) -> Int = { a, _ -> a }, other: IntArray? = null): Bitmap {
                val sub = IntArray(cw * ch) { k -> val i = (y0 + k / cw) * ow + x0 + k % cw; f(px[i], other?.get(i) ?: 0) }
                return Bitmap.createBitmap(sub, cw, ch, Bitmap.Config.ARGB_8888)
            }
            val diff16 = { a: Int, b: Int ->
                var d = 0
                for (sh in 0..16 step 8) d = max(d, abs(((a shr sh) and 0xFF) - ((b shr sh) and 0xFF)))
                val v = minOf(255, d * 16)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            val src = Bitmap.createBitmap(page, x0, y0, cw, ch)
            for ((kind, bmp) in listOf("page" to src, "pieces" to crop(pieces), "tiles$tile" to crop(tiles), "diff16" to crop(pieces, diff16, tiles))) {
                save(bmp, "a3cut-$name-$label-$kind.png")
                bmp.recycle()
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private class Diff(val max: Int, val mean: Double, val over2: Int)

    private fun diff(a: IntArray, b: IntArray): Diff {
        if (a.size != b.size) return Diff(255, 255.0, a.size)
        var worst = 0
        var sum = 0L
        var over = 0
        for (i in a.indices) {
            var d = 0
            for (s in 0..16 step 8) d = max(d, abs(((a[i] shr s) and 0xFF) - ((b[i] shr s) and 0xFF)))
            worst = max(worst, d)
            sum += d
            if (d > 2) over++
        }
        return Diff(worst, sum.toDouble() / a.size, over)
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun save(b: Bitmap, name: String) {
        runCatching { File(out.parentFile, name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    /** Resident memory of this process, in KB. */
    private fun rssKb(): Long = runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }.split(Regex("\\s+"))[1].toLong()
    }.getOrDefault(0L)

    /**
     * Starts the process's peak resident memory ([peakRssKb]) again from what it holds now, so
     * the next reading is one model's; false where the kernel refuses.
     */
    private fun resetPeakRss(): Boolean = runCatching { File("/proc/self/clear_refs").writeText("5") }.isSuccess

    /** The most resident memory this process has held since start or [resetPeakRss], in KB. */
    private fun peakRssKb(): Long = runCatching {
        File("/proc/self/status").readLines().first { it.startsWith("VmHWM:") }.split(Regex("\\s+"))[1].toLong()
    }.getOrDefault(0L)

    /** Graphics memory of this process as the system counts it (GPU buffers included), in KB. */
    private fun graphicsKb(): Long = runCatching {
        Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.getMemoryStat("summary.graphics").toLong()
    }.getOrDefault(0L)

    /** Whether timings taken now count: not debuggable, and the process in the foreground app's cpuset. */
    private fun conditions(): JSONObject {
        val cpuset = runCatching { File("/proc/self/cpuset").readText().trim() }.getOrDefault("?")
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return JSONObject().put("cpuset", cpuset).put("debuggable", debuggable).put("valid", !debuggable && cpuset == "/top-app")
    }

    private fun state(): JSONObject {
        val power = getSystemService(PowerManager::class.java)
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return JSONObject()
            .put("thermal", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1)
            .put("headroom", (if (Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(0) else Float.NaN).let { if (it.isNaN()) JSONObject.NULL else Stats.round1(it * 100.0) / 100 })
            .put("plugged", (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
            // Charging (2), discharging (3), not charging (4) or full (5). No temperature: the
            // sticky broadcast carries the one from its last level or status change.
            .put("batteryStatus", sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1)
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL) == null) {
            manager?.createNotificationChannel(NotificationChannel(CHANNEL, "AI check", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle("Checking image processing")
            .setOngoing(true)
            .build()
    }

    /** The check's own thread. */
    @Volatile private var checkTid = 0

    /** Whether the models run on the check's own thread (shader chains run on their caller), not ncnn's worker. */
    @Volatile private var shaderRun = false

    @Volatile private var ncnnTid: Int? = null

    /** Whether the model runs through LiteRT ([LiteRt.THREAD]), not ncnn. */
    @Volatile private var liteRun = false

    @Volatile private var liteTid: Int? = null

    /** The thread running the models: ncnn's or LiteRT's worker, else (shader chains, or before the worker starts) the check's own. */
    private fun runnerTid(): Int = when {
        shaderRun -> checkTid
        liteRun -> DeviceClocks.threadNamed(ROOT, LiteRt.THREAD, liteTid)?.also { liteTid = it } ?: checkTid
        else -> DeviceClocks.threadNamed(ROOT, NCNN_THREAD, ncnnTid)?.also { ncnnTid = it } ?: checkTid
    }

    /** How lines name [s]'s engine: `litert` while LiteRT runs, else ncnn's `gpu` or `cpu`. */
    private fun engineOf(s: Session): String = if (liteRun) LITERT else if (s.model.onGpu) "gpu" else "cpu"

    /**
     * [files]' LiteRT model ([ModelFiles.tflite]) on the GPU, in fp16 when [fp16], as a session
     * at its one tile size, with the geometry ncnn measures on [threads] CPU threads; null when
     * either does not open or the tile leaves no core.
     */
    private fun openLiteRt(files: ModelFiles, threads: Int, fp16: Boolean): Session? {
        val geometry = Sessions.open(LibNcnn, files, threads, gpu = false)?.use { it.geometry } ?: return null
        val model = LiteRt.open(files, gpu = true, threads = threads, fp16 = fp16) ?: return null
        val size = model.fixedSize ?: return null.also { model.close() }
        if (!TilePlan.fits(size, geometry)) {
            log(JSONObject().put("open", LITERT).put("tile", size).put("margin", geometry.margin).put("fits", false))
            model.close()
            return null
        }
        return Session(model, geometry, size, fp16 = fp16 && model.onGpu)
    }

    private fun clocksNow(): DeviceClocks.Snapshot = DeviceClocks.read(ROOT, runnerTid())

    /** [o], with the running thread's cpuset and the clocks now (`sys`), to the log and the results file. */
    private fun log(o: JSONObject) {
        o.put("sys", clocksNow().toJson())
        Log.i(TAG, o.toString())
        runCatching { out.appendText(o.toString() + "\n") }
    }

    private companion object {
        const val TAG = "AiCheck"
        const val CHANNEL = "ai_check"
        const val NOTIFICATION_ID = 7307

        /** The thermal headroom a survey waits below before each model by default, and its longest wait. */
        const val COOL_HEADROOM = 0.85f
        const val COOL_MAX_S = 180

        /** The longest a timed run waits to cool. */
        const val COOL_TIME_MAX_S = 900

        /** Limits no timed page reaches. */
        val UNLIMITED = PageLimits(timeoutMs = 3_600_000L)

        /** Output pixels each side of a piece cut counted as near it ([cutBands]). */
        const val CUT_BAND = 32

        /** Side of the crops saved around each piece cut ([saveCuts]). */
        const val CUT_CROP = 256

        /** The thermal headroom answers NaN when asked again sooner than this. */
        const val HEADROOM_GAP_MS = 1_100L

        /** Where procfs and sysfs are. */
        val ROOT = File("/")

        /** The name of [LibNcnn]'s worker thread, which runs every ncnn call. */
        const val NCNN_THREAD = "ai-ncnn"

        /** The engine name of LiteRT in `engines` and in lines. */
        const val LITERT = "litert"
    }
}
