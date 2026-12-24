package minty.emanata.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs

/**
 * An ICC profile of [gray] or RGB samples whose structure holds ([of]), and the way from its
 * colors to sRGB: Android's own color management, which image decoding goes through. Samples
 * are handed to it as uncompressed PNGs carrying the profile, a strip at a time ([toSrgb]).
 * [bytes] is the profile alone, without anything stored after it.
 */
class IccProfile private constructor(val bytes: ByteArray, val gray: Boolean) {

    /**
     * Whether colors in this profile are sRGB's within rounding ([ROUNDING]); null when Android
     * does not apply it. It may pass over a profile without a word, colors unchanged: one that
     * changes none counts as sRGB's only when it does with another curve ([otherCurve]).
     */
    private val srgb: Boolean? by lazy {
        val levels = if (gray) IntArray(256) { it * GRAY } else IntArray(216) { (it / 36 * 51 shl 16) or (it / 6 % 6 * 51 shl 8) or (it % 6 * 51) }
        fun changes(profile: IccProfile): Boolean? {
            val shown = levels.copyOf()
            if (!profile.convert(shown, levels.size, 1)) return null
            return levels.indices.any { i -> (0..16 step 8).any { s -> abs((levels[i] shr s and 0xFF) - (shown[i] shr s and 0xFF)) > ROUNDING } }
        }
        when (changes(this)) {
            null -> null
            true -> false
            false -> if (otherCurve()?.let(::changes) == true) true else null
        }
    }

    /** True when colors in this profile are known to be sRGB's, as most profiles stored say; false too when Android cannot apply it. */
    val isSrgb: Boolean get() = srgb == true

    /** [bitmap] made sRGB for showing ([converted]), or as it is where that fails. */
    fun toSrgb(bitmap: Bitmap): Bitmap = converted(bitmap) ?: bitmap

    /**
     * [bitmap], whose pixels hold samples in this profile, as sRGB in a new bitmap, [bitmap]
     * recycled; [bitmap] itself when nothing changes ([isSrgb]). Null, with [bitmap] left as it
     * is, when Android cannot apply the profile or a strip fails. Alpha stays.
     */
    fun converted(bitmap: Bitmap): Bitmap? {
        if (srgb ?: return null) return bitmap
        val w = bitmap.width
        val rows = (STRIP_PIXELS / w).coerceIn(1, bitmap.height)
        val out = Bitmap.createBitmap(w, bitmap.height, Bitmap.Config.ARGB_8888, bitmap.hasAlpha())
        var done = false
        try {
            val strip = IntArray(w * rows)
            for (y in 0 until bitmap.height step rows) {
                val h = minOf(rows, bitmap.height - y)
                bitmap.getPixels(strip, 0, w, 0, y, w, h)
                if (!convert(strip, w, h)) return null
                out.setPixels(strip, 0, w, 0, y, w, h)
            }
            done = true
            return out
        } finally {
            (if (done) bitmap else out).recycle()
        }
    }

    /** The first [w] x [h] of [colors] made sRGB in place, each alpha kept; false, with them as they were, when Android does not decode them. */
    private fun convert(colors: IntArray, w: Int, h: Int): Boolean {
        val png = png(colors, w, h)
        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            inScaled = false
        })
        if (decoded == null || decoded.width != w || decoded.height != h) {
            Log.w(TAG, "Color profile not applied")
            decoded?.recycle()
            return false
        }
        val row = IntArray(w)
        for (y in 0 until h) {
            decoded.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val i = y * w + x
                // Gray stays gray whatever the conversion rounds.
                val rgb = if (gray) (row[x] shr 8 and 0xFF) * GRAY else row[x] and 0xFFFFFF
                colors[i] = (colors[i] and OPAQUE) or rgb
            }
        }
        decoded.recycle()
        return true
    }

    /** This profile with the values of its gray or red curve changed and all else as it is, so that Android applies both or neither; null without a curve of a known kind. */
    private fun otherCurve(): IccProfile? {
        val name = if (gray) "kTRC" else "rTRC"
        val tag = (0 until be32(bytes, HEADER).toInt()).map { HEADER + 4 + it * TAG_BYTES }.firstOrNull { text(bytes, it) == name } ?: return null
        val start = be32(bytes, tag + 4).toInt()
        val end = start + be32(bytes, tag + 8).toInt()
        if (end - start < CURVE_HEADER + 4) return null
        val changed = bytes.copyOf()
        when (text(bytes, start)) {
            // A table, all black.
            "curv" -> changed.fill(0, start + CURVE_HEADER, end)
            // A formula, its gamma 1.
            "para" -> ByteBuffer.wrap(changed).putInt(start + CURVE_HEADER, 0x10000)
            else -> return null
        }
        return IccProfile(changed, gray)
    }

    /** This profile as a PNG's `iCCP` data: its name, then the profile deflated. */
    private val chunk: ByteArray by lazy { byteArrayOf('p'.code.toByte(), 0, 0) + deflated(bytes, Deflater.BEST_SPEED) }

    /** The first [w] x [h] of [colors], without alpha, as an uncompressed PNG in this profile. */
    private fun png(colors: IntArray, w: Int, h: Int): ByteArray {
        val raw = ByteArray((w * (if (gray) 1 else 3) + 1) * h)
        var o = 0
        for (y in 0 until h) {
            // Filter type 0: samples as they are.
            o++
            for (i in y * w until y * w + w) {
                val c = colors[i]
                if (!gray) {
                    raw[o++] = (c shr 16).toByte()
                    raw[o++] = (c shr 8).toByte()
                }
                raw[o++] = c.toByte()
            }
        }
        val out = ByteArrayOutputStream(raw.size + raw.size / 1000 + chunk.size + 256)
        out.write(PNG_SIGNATURE)
        chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(byteArrayOf(8, if (gray) 0 else 2, 0, 0, 0)).array())
        chunk(out, "iCCP", chunk)
        chunk(out, "IDAT", deflated(raw, Deflater.NO_COMPRESSION))
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "IccProfile"

        /** Largest profile read; a larger one counts as unusable. */
        const val MAX_BYTES = 4 * 1024 * 1024

        /** Pixels converted at a time: about 7 MB of arrays each. */
        private const val STRIP_PIXELS = 1 shl 19

        /** Largest difference of a channel, in 8-bit steps, that conversion rounding explains. */
        private const val ROUNDING = 1

        private const val HEADER = 128
        private const val TAG_BYTES = 12
        private const val MAX_TAGS = 1024

        /** Bytes of a curve tag before its values. */
        private const val CURVE_HEADER = 12
        private const val GRAY = 0x010101
        private const val OPAQUE = 0xFF shl 24
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

        /** Kinds of profile images hold: display, input, output and color space ones. */
        private val CLASSES = setOf("mntr", "scnr", "prtr", "spac")
        private val RGB_TAGS = setOf("rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC")

        /**
         * The profile [stored] holds; null for one damaged (cut short, its signature or tags
         * wrong), over [MAX_BYTES], or for other than gray or RGB samples (CMYK and Lab: [IccTable]).
         */
        fun of(stored: ByteArray): IccProfile? {
            val tags = tagsIn(stored, CLASSES)?.keys ?: return null
            val gray = when (text(stored, 16)) {
                "GRAY" -> true
                "RGB " -> false
                else -> return null
            }
            if ("A2B0" !in tags && !(if (gray) "kTRC" in tags else tags.containsAll(RGB_TAGS))) return null
            return IccProfile(stored.copyOf(be32(stored, 0).toInt()), gray)
        }

        /** Where each tag of the profile [stored] holds lies, as its start and length, by its name; null for one damaged, over [MAX_BYTES] or of a kind not in [classes]. */
        internal fun tagsIn(stored: ByteArray, classes: Set<String>): Map<String, Pair<Int, Int>>? {
            if (stored.size < HEADER + 4 || stored.size > MAX_BYTES) return null
            val size = be32(stored, 0)
            if (size < HEADER + 4 || size > stored.size || text(stored, 36) != "acsp" || text(stored, 12) !in classes) return null
            val count = be32(stored, HEADER)
            if (count !in 1..MAX_TAGS || HEADER + 4 + count * TAG_BYTES > size) return null
            val tags = HashMap<String, Pair<Int, Int>>()
            for (i in 0 until count.toInt()) {
                val at = HEADER + 4 + i * TAG_BYTES
                val start = be32(stored, at + 4)
                val length = be32(stored, at + 8)
                if (start < HEADER || length < 8 || start + length > size) return null
                tags[text(stored, at)] = start.toInt() to length.toInt()
            }
            return tags
        }

        internal fun text(b: ByteArray, at: Int) = String(b, at, 4, Charsets.ISO_8859_1)

        private fun be32(b: ByteArray, at: Int): Long = ByteBuffer.wrap(b, at, 4).int.toLong() and 0xFFFFFFFFL

        private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
            val name = type.toByteArray(Charsets.ISO_8859_1)
            out.write(ByteBuffer.allocate(4).putInt(data.size).array())
            out.write(name)
            out.write(data)
            val crc = CRC32().apply {
                update(name)
                update(data)
            }
            out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
        }

        private fun deflated(data: ByteArray, level: Int): ByteArray {
            val deflater = Deflater(level)
            try {
                deflater.setInput(data)
                deflater.finish()
                val out = ByteArrayOutputStream(if (level == Deflater.NO_COMPRESSION) data.size + data.size / 1000 + 64 else data.size / 2 + 64)
                val buffer = ByteArray(64 * 1024)
                while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }
    }
}
