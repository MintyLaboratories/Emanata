package minty.emanata.ai

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import minty.emanata.util.Traces
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Emanata Quick Descreen: print halftone screens taken out of a page classically, without a
 * model (prototype "o"). Its screens are found per tile on the CPU ([ScreenFinder]); the
 * rest runs as GPU passes ([DescreenPlan] on [DescreenGpu]). Luma is descreened, chroma kept: a
 * gray page stays gray. A page with no screen, or where the GPU cannot run, is left as it is.
 */
internal object QuickDescreen {
    private const val TAG = "QuickDescreen"

    /** GPU memory a tile's textures may hold at once; a larger page runs in tiles. */
    const val MAX_BYTES = 256L shl 20

    /**
     * True when a [w] x [h] page runs as one tile with any one screen ([DescreenPlan.mostBytes]),
     * so it is uploaded ahead, beside the screen search. One whose screens need more runs in
     * tiles and lets go of that upload.
     */
    fun uploadsAhead(w: Int, h: Int, accumulator: DescreenPlan.Format): Boolean = DescreenPlan.mostBytes(w, h, 1, accumulator) <= MAX_BYTES

    /**
     * [page] (ARGB_8888) descreened on [gpu]; null when it has no screen or the GPU failed (the
     * page passes on as it is). The screen search runs on [threads] threads; [split] hears the
     * time of each part, [failed] that the page has a screen and a GPU made for it failed, now or
     * before: another time it may not. Throws [java.util.concurrent.CancellationException] once [canceled].
     */
    fun filter(
        page: Bitmap, threads: Int, canceled: () -> Boolean, gpu: DescreenGpu = GlesDescreen, split: DescreenSplit? = null,
        screens: List<Screen>? = null, failed: () -> Unit = {}
    ): Bitmap? {
        if (page.config != Bitmap.Config.ARGB_8888 || page.isRecycled) return null
        val unusable = gpu.unusable
        if (unusable != null && gpu.lacking) {
            Log.w(TAG, "skipped: GPU unusable ($unusable)")
            return null
        }
        val w = page.width
        val h = page.height
        val rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        page.copyPixelsToBuffer(rgba)
        rgba.rewind()
        // The upload and the luma pass run on the GPU while the CPU looks for screens.
        // Only a page that may run as one tile: a larger one's tiles are uploaded one by one.
        if (unusable == null && uploadsAhead(w, h, gpu.accumulator)) gpu.prepare(rgba, w, h)
        val t0 = SystemClock.elapsedRealtime()
        val found = try {
            screens ?: Traces.section("descreen screens") { ScreenFinder.find(rgba, w, h, threads, canceled) }
        } catch (t: Throwable) {
            gpu.discard()
            throw t
        }
        split?.let { it.screens = SystemClock.elapsedRealtime() - t0 }
        if (found.isEmpty()) {
            gpu.discard()
            return null
        }
        if (unusable != null) {
            Log.w(TAG, "not descreened: GPU unusable ($unusable)")
            failed()
            return null
        }
        val t1 = SystemClock.elapsedRealtime()
        val tiles = DescreenPlan.tiles(w, h, found, MAX_BYTES, gpu.maxSide, gpu.accumulator)
        split?.let {
            it.setup = SystemClock.elapsedRealtime() - t1
            it.tiles = tiles.size
            it.peakBytes = tiles.maxOf { t -> t.peakBytes }
        }
        val out = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        if (!Traces.section("descreen gpu") { gpu.run(tiles, rgba, out, w, h, canceled, split) }) {
            failed()
            return null
        }
        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.rewind()
        result.copyPixelsFromBuffer(out)
        Log.d(TAG, "${w}x$h: ${DescreenPlan.running(found).joinToString { "%.2f px %.0f deg".format(it.period, it.angle) }}${split?.let { "; $it" } ?: ""}")
        return result
    }
}
