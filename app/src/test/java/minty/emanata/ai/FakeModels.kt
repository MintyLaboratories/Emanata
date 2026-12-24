package minty.emanata.ai

import android.graphics.Bitmap
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * A model as the JVM can have one: each output pixel is the mean, per channel, of the input
 * pixel it maps to and the four each of [taps] away from it up, down, left and right, so
 * content exactly that far away changes it; [reach] is the furthest. [padded] models keep the input's size times [scale] and
 * see black past the tile's edge, as zero padding does; others drop the [reach] pixels on each
 * side whose taps would leave the tile (their trim). Reads [src] past its edge as the native
 * code does: the nearest edge pixel. Like a GPU can, it may round by a pixel's place in its
 * tile ([phaseNoise], [edgeNoise]), go wrong on tiles wider than [breaksAbove], fail on those
 * wider than [failsAbove], throw [BufferTooLarge] on those wider than [bufferAbove], go wrong
 * where tiles share GPU buffers ([breaksShared]), or compute nonsense ([wrong]). Each run holds [bytesPerPixel] of working memory per input pixel
 * ([takePeak]), and its weights [weights] ([weightBytes]).
 */
internal class FakeModel(
    val scale: Int = 2,
    val reach: Int = 3,
    val padded: Boolean = true,
    val taps: IntArray = intArrayOf(reach),
    override val onGpu: Boolean = true,
    /** Fails the run with this index (0-based) when set. */
    private val failAt: Int = -1,
    /** Called at the start of every run, with the run's index. */
    private val onRun: (Int) -> Unit = {},
    /** Adds 3 codes to output from every fourth input column of a tile, as fp16 rounding by place can. */
    private val phaseNoise: Boolean = false,
    /** Adds 3 codes to output from every fifth input column counted from a tile's right edge, so by the tile's size. */
    private val edgeNoise: Boolean = false,
    /** Adds 3 codes to output from input this close to a tile's edge, as fp16 rounding of faint far context can. */
    private val borderNoise: Int = 0,
    /** [borderNoise] only on tiles wider than this. */
    private val borderNoiseAbove: Int = 0,
    /** Inverts the output of tiles wider than this, as a feature map past a GPU buffer can. */
    private val breaksAbove: Int = Int.MAX_VALUE,
    /** Fails runs on tiles wider than this, as an allocation past the GPU's memory can. */
    private val failsAbove: Int = Int.MAX_VALUE,
    /** Throws [BufferTooLarge] on tiles wider than this, as the engine does for a feature map past a GPU buffer. */
    private val bufferAbove: Int = Int.MAX_VALUE,
    /** Inverts the output of runs that share GPU buffers ([shareBuffers]), as a driver that mishandles them can. */
    private val breaksShared: Boolean = false,
    /** Writes mid-gray whatever the input. */
    private val wrong: Boolean = false,
    /** Adds this many codes to the red of every output pixel, as a GPU fault can color a gray page. */
    private val tint: Int = 0,
    /** Working bytes a run holds per input pixel; 0: not counted. */
    private val bytesPerPixel: Long = 0,
    /** Bytes its weights took as it opened; 0: not counted. */
    private val weights: Long = 0,
    /** Bytes per input pixel of a run's largest GPU buffer ([largestBuffer]); 0: not counted. */
    private val bufferBytesPerPixel: Long = 0,
    /** Called as it closes. */
    private val onClose: () -> Unit = {}
) : TileModel {
    val trim: Int get() = if (padded) 0 else reach * scale
    val runs = AtomicInteger()
    val trims = AtomicInteger()

    /** Whether each run was to share GPU buffers ([shareBuffers]), and whether the next is. */
    val shared = ArrayList<Boolean>()
    var sharing = false
        private set

    override fun shareBuffers(on: Boolean) {
        sharing = on
    }

    val inside = AtomicInteger()
    var mostInside = 0
    var closed = false
    private var peak = 0L
    private var largest = 0L
    val inputs = ArrayList<Box>()

    override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
        if (closed) return null
        val now = inside.incrementAndGet()
        synchronized(this) { mostInside = maxOf(mostInside, now) }
        try {
            val i = runs.getAndIncrement()
            onRun(i)
            synchronized(inputs) {
                inputs += input
                shared += sharing
            }
            synchronized(this) {
                peak = maxOf(peak, input.width.toLong() * input.height * bytesPerPixel)
                largest = input.width.toLong() * input.height * bufferBytesPerPixel
            }
            if (input.width > bufferAbove) throw BufferTooLarge(input.width.toLong() shl 20, bufferAbove.toLong() shl 20)
            if (i == failAt || input.width > failsAbove) return null
            val n = input.width
            val m = input.height
            val outW = n * scale - 2 * trim
            val outH = m * scale - 2 * trim
            if (outW <= 0 || outH <= 0) return null
            if (dst == null) return Dims(outW, outH)
            val c = crop!!
            val tile = read(src, input)
            // An output pixel depends on the input pixel it maps to alone: each is computed once, then repeated [scale] times each way.
            val out = IntArray(c.width * c.height)
            for (y in 0 until c.height) {
                val at = y * c.width
                val py = (c.y + y + trim) / scale
                if (y > 0 && (c.y + y - 1 + trim) / scale == py) {
                    out.copyInto(out, at, at - c.width, at)
                    continue
                }
                var last = -1
                var v = 0
                for (x in 0 until c.width) {
                    val px = (c.x + x + trim) / scale
                    if (px != last) {
                        last = px
                        v = shown(tile, n, m, px, py)
                    }
                    out[at + x] = v
                }
            }
            dst.setPixels(out, 0, c.width, dx, dy, c.width, c.height)
            return Dims(outW, outH)
        } finally {
            inside.decrementAndGet()
        }
    }

    /** The output pixel for tile input pixel ([px], [py]), its noise and faults included. */
    private fun shown(tile: IntArray, n: Int, m: Int, px: Int, py: Int): Int {
        var v = pixel(tile, n, m, px, py)
        if (phaseNoise && px % 4 == 0) v = brighter(v, 3)
        if (edgeNoise && (n - 1 - px) % 5 == 0) v = brighter(v, 3)
        if (n > borderNoiseAbove && minOf(px, py, n - 1 - px, m - 1 - py) < borderNoise) v = brighter(v, 3)
        if (n > breaksAbove || breaksShared && sharing) v = v xor 0xFFFFFF
        if (wrong) v = 0xFF808080.toInt()
        if (tint != 0) v = redder(v, tint)
        return v
    }

    /** [mean] of tile input pixel ([px], [py]) and its taps, black past the tile: the three channels summed side by side in one long. */
    private fun pixel(tile: IntArray, n: Int, m: Int, px: Int, py: Int): Int {
        val at = py * n + px
        var sum = apart(tile[at])
        for (d in taps) {
            if (px >= d) sum += apart(tile[at - d])
            if (px + d < n) sum += apart(tile[at + d])
            if (py >= d) sum += apart(tile[at - d * n])
            if (py + d < m) sum += apart(tile[at + d * n])
        }
        val count = 1 + 4 * taps.size
        val r = (sum shr 32).toInt() / count
        val g = ((sum shr 16) and 0xFFFF).toInt() / count
        val b = (sum and 0xFFFF).toInt() / count
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** The red, green and blue of [v], 16 bits each. */
    private fun apart(v: Int): Long = ((v and 0xFF0000).toLong() shl 16) or ((v and 0xFF00).toLong() shl 8) or (v and 0xFF).toLong()

    private fun redder(v: Int, by: Int): Int = (v and 0xFF00FFFF.toInt()) or (minOf(255, ((v shr 16) and 0xFF) + by) shl 16)

    private fun brighter(v: Int, by: Int): Int {
        var out = 0xFF shl 24
        for (shift in intArrayOf(16, 8, 0)) out = out or (minOf(255, ((v shr shift) and 0xFF) + by) shl shift)
        return out
    }

    override fun trim() {
        trims.incrementAndGet()
    }

    @Synchronized
    override fun takePeak(): Long = peak.also { peak = 0 }

    override fun weightBytes(): Long = weights

    @Synchronized
    override fun largestBuffer(): Long = largest

    override fun close() {
        closed = true
        onClose()
    }

    companion object {
        /** [input] of [src], pixels past its edge repeating the nearest edge pixel. */
        fun read(src: Bitmap, input: Box): IntArray {
            val left = input.x.coerceIn(0, src.width - 1)
            val top = input.y.coerceIn(0, src.height - 1)
            val w = (input.x + input.width - 1).coerceIn(0, src.width - 1) - left + 1
            val h = (input.y + input.height - 1).coerceIn(0, src.height - 1) - top + 1
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, left, top, w, h)
            if (w == input.width && h == input.height) return px
            return IntArray(input.width * input.height) { k ->
                val x = (input.x + k % input.width).coerceIn(0, src.width - 1) - left
                val y = (input.y + k / input.width).coerceIn(0, src.height - 1) - top
                px[y * w + x]
            }
        }

        /** What [FakeModel] computes for a whole page in one piece, edges repeated: what tiling must match. */
        fun reference(src: Bitmap, scale: Int, reach: Int, taps: IntArray = intArrayOf(reach)): IntArray {
            val w = src.width
            val h = src.height
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            val out = IntArray(w * scale * h * scale)
            for (oy in 0 until h * scale) for (ox in 0 until w * scale) {
                val cx = ox / scale
                val cy = oy / scale
                out[oy * w * scale + ox] = mean(taps) { x, y -> px[(cy + y).coerceIn(0, h - 1) * w + (cx + x).coerceIn(0, w - 1)] }
            }
            return out
        }

        /** The per-channel mean of the pixels [at] the center and each of [taps] away up, down, left and right. */
        private inline fun mean(taps: IntArray, at: (Int, Int) -> Int): Int {
            val values = IntArray(1 + 4 * taps.size)
            values[0] = at(0, 0)
            for ((i, d) in taps.withIndex()) {
                values[1 + 4 * i] = at(-d, 0)
                values[2 + 4 * i] = at(d, 0)
                values[3 + 4 * i] = at(0, -d)
                values[4 + 4 * i] = at(0, d)
            }
            var out = 0xFF shl 24
            for (shift in intArrayOf(16, 8, 0)) out = out or ((values.sumOf { (it shr shift) and 0xFF } / values.size) shl shift)
            return out
        }
    }
}

/** A runtime handing out [FakeModel]s: [gpu] when set, opening on it only when [gpuOpens]. */
internal class FakeRuntime(
    val gpu: GpuInfo? = GpuInfo("Test GPU", 2048, Fp16Modes.ALL, Long.MAX_VALUE),
    private val gpuOpens: Boolean = true,
    override val available: Boolean = true,
    private val make: (onGpu: Boolean, fp16: Boolean) -> TileModel? = { onGpu, _ -> FakeModel(onGpu = onGpu) }
) : InferenceRuntime {
    val opened = ArrayList<TileModel>()

    /** Each open's engine (true: the GPU) and precision (true: fp16). */
    val asked = ArrayList<Boolean>()
    val askedFp16 = ArrayList<Boolean>()

    override fun gpu(): GpuInfo? = gpu

    override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
        asked += gpu
        askedFp16 += fp16
        if (gpu && (this.gpu == null || !gpuOpens)) return null
        return make(gpu, fp16)?.also { opened += it }
    }
}

/** Model files whose `.param` names [channels]-wide convolutions and the layer lines [extra], under [dir]. */
internal fun fakeFiles(dir: File, channels: Int = 32, extra: String = ""): ModelFiles {
    val param = File(dir, "model.param").apply {
        writeText("7767517\n3 3\nInput in0 0 1 in0\nConvolution conv_1 1 1 in0 a 0=$channels 1=3 4=1 5=1 6=864\n${extra}PixelShuffle ps 1 1 a out0 0=2\n")
    }
    val bin = File(dir, "model.bin").apply { writeBytes(ByteArray(4)) }
    return ModelFiles(param, bin)
}
