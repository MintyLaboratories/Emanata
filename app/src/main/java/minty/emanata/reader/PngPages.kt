package minty.emanata.reader

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.CancellationException

/**
 * What the headers of a PNG tell ([PngKernel.open]): [handle] holds it for decoding, 0 when it was
 * refused, [result] then says why.
 */
internal class PngHead(
    val handle: Long,
    val result: Int,
    val width: Int = 0,
    val height: Int = 0,
    /** Rows the bitmap to decode into must have: a few more than [height] where the inflated image needs the room. */
    val rows: Int = height,
    val alpha: Boolean = false,
    /** Its gAMA or cHRM chunks give it a color space of its own. */
    val tagged: Boolean = false,
    /** It has a color profile and is of one channel or RGB: only the platform tells its colors ([PngColors]). */
    val profiled: Boolean = false,
    /** The chunk it was refused for. */
    val chunk: String? = null
)

/**
 * What [PngPages] needs of native code (`src/main/cpp/png_page.h`). On the device this is
 * [LibPng]; JVM tests stand in their own.
 */
internal interface PngKernel {
    /** Reads the headers of [png], not its pixels; one of more than [mostPixels] is refused. */
    fun open(png: ByteArray, mostPixels: Long): PngHead

    /**
     * Decodes [png], which [handle] was opened from, once, into the first rows of [out], an ARGB_8888 bitmap of
     * [PngHead.rows] rows; [stop] is asked before inflating and every few rows after. [colors], when
     * given, are the pixels of each sample value of a page of one channel ([PngColors.pixels]). One of the results below.
     */
    fun decode(handle: Long, png: ByteArray, out: Bitmap, colors: ByteArray?, stop: PixelKernels.Stop): Int

    fun close(handle: Long)

    companion object {
        const val DONE = 0
        const val CANCELED = 1
        const val NO_MEMORY = 2
        const val DAMAGED = 3
        const val CHUNK = 4
        const val TOO_LARGE = 5
        const val BITMAP = 6
        const val DEEP = 7
    }
}

/** libspng over libdeflate, built from source (`src/main/cpp`), through JNI. */
internal object LibPng : PngKernel {
    init {
        System.loadLibrary("avifjni")
    }

    override fun open(png: ByteArray, mostPixels: Long): PngHead {
        val v = IntArray(8)
        val handle = nOpen(png, mostPixels, v)
        val chunk = v[7].takeIf { it != 0 }?.let { type -> String(CharArray(4) { (type ushr (24 - 8 * it) and 0xFF).toChar() }) }
        return PngHead(handle, v[0], v[1], v[2], v[3], v[4] != 0, v[5] != 0, v[6] != 0, chunk)
    }

    override fun decode(handle: Long, png: ByteArray, out: Bitmap, colors: ByteArray?, stop: PixelKernels.Stop): Int = nDecode(handle, png, out, colors, stop)

    override fun close(handle: Long) = nClose(handle)

    @JvmStatic
    private external fun nOpen(png: ByteArray, mostPixels: Long, out: IntArray): Long

    @JvmStatic
    private external fun nDecode(handle: Long, png: ByteArray, out: Bitmap, colors: ByteArray?, stop: PixelKernels.Stop): Int

    @JvmStatic
    private external fun nClose(handle: Long)
}

/**
 * PNG pages decoded natively, whole, on one thread, straight into the bitmap that holds them: a
 * candidate beside the platform's decoder, off ([enabled]) until measured faster on devices. It
 * inflates the image at once (libdeflate), at the end of the bitmap itself, then makes each row's
 * pixels from the start, so an 8-bit page takes no memory but the bitmap and its compressed bytes.
 *
 * Pixels, alpha and color space are the platform decoder's. An image not known to come out so
 * returns null, for the platform to decode: a damaged or cut one, one with an
 * EXIF or animation chunk or one unknown, one with 16-bit color, one past [PixelLimits.WHOLE], one with an
 * ICC profile the platform converts from, unless it is gray or has a palette ([PngColors]). So
 * does one decoded sampled ([takes]): the platform reads it a row at a time, where inflating it whole
 * would take more memory.
 */
object PngPages {
    /** On sends PNG pages through this decoder. For debug and bench builds. */
    @Volatile
    var enabled: Boolean = false

    internal var kernel: PngKernel? = null
        get() = field ?: loaded

    private val loaded: PngKernel? by lazy { runCatching<PngKernel> { LibPng }.getOrNull() }

    /** Why this thread's last [decode] returned null; null after one that decoded. For benchmarks. */
    internal val refusal = ThreadLocal<String?>()

    /** True when a PNG of [size] (width, height), asked for only when on, is this decoder's to try under [capPixels]: at full size. */
    fun takes(capPixels: Long, size: () -> IntArray?): Boolean =
        enabled && size()?.let { Decoders.capSample(it[0], it[1], capPixels) == 1 } == true

    /**
     * [bytes], a PNG, decoded whole into a new ARGB_8888 bitmap; null when off or refused, so the
     * caller decodes it another way. Throws [CancellationException] once [canceled] returns true.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    fun decode(bytes: ByteArray, canceled: () -> Boolean = Cancellation.current()): Bitmap? {
        refusal.set("off")
        if (!enabled) return null
        val k = kernel ?: return null
        val head = k.open(bytes, PixelLimits.WHOLE)
        if (head.handle == 0L) return refuse(head.result, head.chunk)
        try {
            val colors = if (head.profiled) PngColors.of(bytes) ?: return refuse(PROFILE, null) else null
            val out = bitmapFor(bytes, head, colors) ?: return null
            val result = try {
                k.decode(head.handle, bytes, out, colors?.pixels) { canceled() }
            } catch (t: Throwable) {
                out.recycle()
                throw t
            }
            if (result == PngKernel.DONE) return finished(out, head).also { refusal.set(null) }
            out.recycle()
            if (result == PngKernel.CANCELED) throw CancellationException("PNG decode canceled")
            return refuse(result, null)
        } finally {
            k.close(head.handle)
        }
    }

    /** Refused for a color profile the platform converts RGB from; no result of [PngKernel]'s. */
    private const val PROFILE = -1

    private fun refuse(result: Int, chunk: String?): Bitmap? {
        refusal.set(
            when (result) {
                PngKernel.NO_MEMORY -> "memory"
                PngKernel.DAMAGED -> "damaged"
                PngKernel.CHUNK -> "chunk $chunk"
                PngKernel.TOO_LARGE -> "size"
                PngKernel.DEEP -> "16-bit color"
                PROFILE -> "profile"
                else -> "result $result"
            }
        )
        return null
    }

    /** The bitmap [head]'s image decodes into; null, with the [refusal], when it must be the platform's. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun bitmapFor(bytes: ByteArray, head: PngHead, colors: PngColors?): Bitmap? {
        val space = if (colors != null) colors.space else if (head.tagged) Decoders.platformColorSpace(bytes) else ColorSpace.get(ColorSpace.Named.SRGB)
        val out = space?.let {
            // A color space without the plain curve bitmaps need throws. Made with alpha: without, it would be filled black first.
            try {
                Bitmap.createBitmap(head.width, head.rows, Bitmap.Config.ARGB_8888, true, it)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        if (out == null) refusal.set("color space")
        return out
    }

    /** [out] as the platform's decode is: [head]'s size and alpha, no density. */
    private fun finished(out: Bitmap, head: PngHead): Bitmap = out.apply {
        if (head.rows != head.height) reconfigure(head.width, head.height, Bitmap.Config.ARGB_8888)
        setHasAlpha(head.alpha)
        density = Bitmap.DENSITY_NONE
    }
}
