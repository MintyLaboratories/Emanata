package minty.emanata.theme

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Decoders
import minty.emanata.reader.Fit
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.Target
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Private copies of the pictures added as theme backgrounds. A picture may come from anywhere and be of
 * any size: it is decoded once, within limits, and kept as a WebP of the app's own making of at most
 * [MAX_SIDE] pixels a side and [MAX_BYTES], without its metadata, named by its content. The original is
 * never read again.
 */
class BackgroundImages(private val dir: File) {
    constructor(context: Context) : this(File(context.filesDir, DIR))

    /** The copy called [name], or null when there is none. */
    fun file(name: String): File? = File(dir, name + EXTENSION).takeIf { isName(name) && it.isFile }

    fun bytes(name: String): ByteArray? = file(name)?.let { f -> runCatching { f.readBytes() }.getOrNull() }

    /** Keeps the picture [input] holds; see [keep]. */
    fun keep(input: InputStream): String? = attempt { BitmapUtils.readCapped(input) }?.let(::keep)

    /**
     * Keeps a copy of the picture in [bytes] and returns its name; null when it is no JPEG, PNG, WebP,
     * AVIF or JPEG XL, does not decode, or has more than [maxPixels]. Blocking.
     */
    fun keep(bytes: ByteArray): String? = keep(bytes, Int.MAX_VALUE)

    /** Keeps the copy [bytes] of a theme file or backup as [keep] does; null when it is larger than any copy. */
    fun keepCopy(bytes: ByteArray): String? = keep(bytes, MAX_SIDE)

    private fun keep(bytes: ByteArray, maxSide: Int): String? = attempt {
        if (ImageKind.sniff(bytes) !in KINDS) return null
        val size = Decoders.size(bytes) ?: return null
        if (size[0] !in 1..maxSide || size[1] !in 1..maxSide || size[0].toLong() * size[1] > maxPixels(bytes)) return null
        val picture = Decoders.decode(bytes, Target(MAX_SIDE, MAX_SIDE, Fit.SHRINK, linear = true, capPixels = MAX_DECODED_PIXELS))
        try {
            // A copy this app made comes back as it was, not encoded once more.
            if (isOwn(bytes, size)) store(bytes) else encode(picture)?.let(::store)
        } finally {
            picture.recycle()
        }
    }

    /** Deletes the copies not [used] and last kept before [before]. */
    fun trim(used: Set<String>, before: Long) {
        dir.listFiles()?.filter { it.name.removeSuffix(EXTENSION) !in used && it.lastModified() < before }?.forEach { it.delete() }
    }

    private fun store(webp: ByteArray): String? {
        val name = nameOf(webp)
        val file = File(dir, name + EXTENSION)
        if (file.isFile && file.length() == webp.size.toLong()) {
            // Kept from [trim] until its theme is stored.
            file.setLastModified(System.currentTimeMillis())
            return name
        }
        dir.mkdirs()
        val partial = File.createTempFile("new", ".part", dir)
        try {
            partial.writeBytes(webp)
            return name.takeIf { partial.renameTo(file) }
        } finally {
            partial.delete()
        }
    }

    /** [picture] as a WebP of at most [MAX_BYTES], at the best quality, then size, that fits. */
    private fun encode(picture: Bitmap): ByteArray? {
        var shown = picture
        try {
            while (true) {
                for (quality in QUALITIES) {
                    val out = ByteArrayOutputStream()
                    if (!shown.compress(FORMAT, quality, out)) return null
                    if (out.size() <= MAX_BYTES) return out.toByteArray()
                }
                if (shown.width <= 1 || shown.height <= 1) return null
                val half = Bitmap.createScaledBitmap(shown, shown.width / 2, shown.height / 2, true)
                if (shown !== picture) shown.recycle()
                shown = half
            }
        } finally {
            if (shown !== picture) shown.recycle()
        }
    }

    /** [block]'s result, or null when it fails; a picture too large for memory counts as unreadable. */
    private inline fun <T> attempt(block: () -> T?): T? = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "Background picture not kept", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "Background picture not kept", e)
        null
    }

    companion object {
        private const val TAG = "BackgroundImages"
        const val DIR = "theme-backgrounds"
        private const val EXTENSION = ".webp"
        private val NAME = Regex("[0-9a-f]{32}")
        private val KINDS = setOf(ImageKind.JPEG, ImageKind.PNG, ImageKind.WEBP, ImageKind.AVIF, ImageKind.JXL)

        /** Longest side of a kept copy, in pixels: above a large tablet's screen. */
        const val MAX_SIDE = 3840

        /** Largest kept copy; a theme file carries it as text. */
        const val MAX_BYTES = 2 * 1024 * 1024

        /** Largest picture taken that decodes a few rows at a time: a 200-megapixel photo. */
        const val MAX_ROWS_PIXELS = 210_000_000L

        /** Largest picture taken that its decoder holds whole, at up to 8 bytes a pixel, however small it comes out. */
        const val MAX_WHOLE_PIXELS = 40_000_000L

        /** The most pixels the picture in [bytes] may have, by how it decodes. */
        internal fun maxPixels(bytes: ByteArray): Long {
            val byRows = when (ImageKind.sniff(bytes)) {
                ImageKind.JPEG -> ImageHeaders.jpegByRows(bytes)
                ImageKind.PNG -> !ImageHeaders.pngInterlaced(bytes)
                else -> false
            }
            return if (byRows) MAX_ROWS_PIXELS else MAX_WHOLE_PIXELS
        }

        /** Most pixels a picture is decoded to (128 MB); a larger one is sampled down as it decodes, to no less than a quarter of it. */
        private const val MAX_DECODED_PIXELS = 32_000_000L
        private val QUALITIES = listOf(92, 80, 65, 50)

        @Suppress("DEPRECATION")
        private val FORMAT =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

        /** The parts of a WebP that hold a still picture and its color profile. */
        private val PICTURE_CHUNKS = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ICCP")

        /** True for a name [keep] gives, and for nothing that leads elsewhere. */
        fun isName(name: String): Boolean = NAME.matches(name)

        private fun nameOf(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).take(16).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }

        /** True for a WebP within the limits holding a still picture alone: no metadata, no animation. */
        private fun isOwn(bytes: ByteArray, size: IntArray): Boolean =
            bytes.size <= MAX_BYTES && maxOf(size[0], size[1]) <= MAX_SIDE && webpChunks(bytes)?.let { it.isNotEmpty() && PICTURE_CHUNKS.containsAll(it) } == true

        /** The names of a WebP file's parts, or null when they do not add up to the file. */
        private fun webpChunks(bytes: ByteArray): List<String>? {
            if (ImageKind.sniff(bytes) != ImageKind.WEBP) return null
            val out = ArrayList<String>()
            var at = 12L
            while (at < bytes.size) {
                if (at + 8 > bytes.size) return null
                val i = at.toInt()
                out += String(bytes, i, 4, Charsets.US_ASCII)
                val length = (0..3).sumOf { (bytes[i + 4 + it].toLong() and 0xFF) shl (8 * it) }
                at += 8 + length + (length and 1)
            }
            return out.takeIf { at == bytes.size.toLong() }
        }
    }
}
