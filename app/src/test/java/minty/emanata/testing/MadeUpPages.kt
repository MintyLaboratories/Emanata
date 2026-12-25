package minty.emanata.testing

import android.graphics.Bitmap
import minty.emanata.compact.AndroidImages
import minty.emanata.compact.JxlCodec
import minty.emanata.compact.JxlInfo
import minty.emanata.compact.PageProbe
import minty.emanata.compact.Pixels
import minty.emanata.compact.PlatformImages
import minty.emanata.compact.Png
import minty.emanata.compact.WebpIcc
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import org.w3c.dom.Element
import java.awt.image.BufferedImage
import java.awt.image.IndexColorModel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * Made-up pages as many programs write them: every format the app converts, in its odder forms (gray, palettes,
 * transparency, 16 bits, color profiles, turned, animated, of several images). Page `n` shows a picture of its own.
 */
internal class MadeUpPages(private val codec: StandInJxl) {
    /** A page's [bytes], called [ext], of the [kind] made. */
    class Made(val kind: String, val ext: String, val bytes: ByteArray)

    /** Colors that tell page [n] from others, whichever way up it is, varying little from pixel to pixel. */
    class Picture(n: Int, val width: Int, val height: Int, private val gray: Boolean) {
        private val base = intArrayOf(60 + n * 67 % 140, 60 + n * 101 % 140, 60 + n * 41 % 140)

        fun rgb(x: Int, y: Int): Int {
            val corner = if (x < width / 2 && y < height / 2) 45 else 0
            fun c(i: Int) = (base[i] + corner + (12 * sin(x / 5.0 + i) + 12 * sin(y / 7.0)).toInt()).coerceIn(0, 255)
            return if (gray) c(0) * 0x010101 else (c(0) shl 16) or (c(1) shl 8) or c(2)
        }
    }

    private class Kind(val name: String, val weight: Int, val make: (Int, Random) -> Made)

    private val kinds = listOf(
        Kind("jpeg", 22, ::jpeg), Kind("png", 22, ::png), Kind("webp", 12, ::webp), Kind("bmp", 6, ::bmp), Kind("gif", 4, ::gif), Kind("tiff", 9, ::tiff),
        Kind("jxl", 9, ::jxl), Kind("iso", 4, ::iso), Kind("jp2", 3, ::jp2)
    )
    private val bag = kinds.flatMap { k -> List(k.weight) { k } }

    /** Page [n], drawn from [r]. */
    fun page(n: Int, r: Random): Made = bag.random(r).make(n, r)

    private fun picture(n: Int, r: Random, gray: Boolean = r.nextInt(4) == 0): Picture {
        val (w, h) = when (r.nextInt(30)) {
            0 -> 1 to 1
            1 -> 3 to 400
            2 -> 61 to 2
            in 3..7 -> r.nextInt(40, 70) to r.nextInt(16, 34)
            else -> r.nextInt(9, 40) to r.nextInt(16, 60)
        }
        return Picture(n, w, h, gray)
    }

    // ---------------------------------------------------------------- JPEG

    private fun jpeg(n: Int, r: Random): Made {
        val gray = r.nextInt(3) == 0
        val pic = picture(n, r, gray)
        val image = BufferedImage(pic.width, pic.height, if (gray) BufferedImage.TYPE_BYTE_GRAY else BufferedImage.TYPE_INT_RGB)
        for (y in 0 until pic.height) for (x in 0 until pic.width) if (gray) image.raster.setSample(x, y, 0, pic.rgb(x, y) and 0xFF) else image.setRGB(x, y, pic.rgb(x, y))
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val param = writer.defaultWriteParam
        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
        param.compressionQuality = 0.75f + r.nextInt(25) / 100f
        if (r.nextInt(4) == 0) param.progressiveMode = ImageWriteParam.MODE_DEFAULT
        val meta = writer.getDefaultImageMetadata(ImageTypeSpecifier(image), param)
        val sampling = if (gray) "1x1" else listOf("1x1", "2x1", "2x2", "1x2").random(r)
        if (!gray) {
            val tree = meta.getAsTree(JPEG_TREE) as Element
            (tree.getElementsByTagName("componentSpec").item(0) as Element).apply {
                setAttribute("HsamplingFactor", sampling.substring(0, 1))
                setAttribute("VsamplingFactor", sampling.substring(2))
            }
            meta.setFromTree(JPEG_TREE, tree)
        }
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use {
            writer.output = it
            writer.write(null, IIOImage(image, null, meta), param)
        }
        writer.dispose()
        var bytes = out.toByteArray()
        fun segment(marker: Int, data: ByteArray) {
            bytes = bytes.copyOf(2) + byteArrayOf(0xFF.toByte(), marker.toByte(), ((data.size + 2) shr 8).toByte(), (data.size + 2).toByte()) + data + bytes.copyOfRange(2, bytes.size)
        }
        var kind = "jpeg ${if (gray) "gray" else sampling}"
        if (r.nextInt(5) == 0) {
            segment(0xE2, "ICC_PROFILE".toByteArray() + byteArrayOf(0, 1, 1) + if (gray) IccProfiles.gray(563) else listOf(IccProfiles.adobeRgb(), IccProfiles.srgb()).random(r))
            kind += " profile"
        }
        if (r.nextInt(6) == 0) segment(0xFE, "a comment".toByteArray())
        if (r.nextInt(4) == 0) {
            val turned = r.nextInt(1, 9)
            bytes = TestImages.oriented(bytes, turned)
            kind += " turned $turned"
        }
        if (r.nextInt(12) == 0) bytes += "after its end".toByteArray()
        return Made(kind, if (r.nextInt(5) == 0) "jpeg" else "jpg", bytes)
    }

    // ---------------------------------------------------------------- PNG

    private fun png(n: Int, r: Random): Made {
        val form = PNG_FORMS.random(r)
        val (type, bits) = form
        val gray = type == 0 || type == 4
        val pic = picture(n, r, gray)
        val max = (1 shl bits) - 1
        val alpha = type == 4 || type == 6
        fun opacity(x: Int, y: Int) = if ((x + y) % 5 == 0) 0 else if (x < pic.width / 3) max / 2 else max
        val colors = if (type == 3) (0 until (1 shl bits)).map { i -> pic.rgb(i * pic.width / (1 shl bits), i * pic.height / (1 shl bits)) } else emptyList()
        // The samples of a pixel: a palette's place, or the picture's colors in as many bits, then opacity.
        fun samples(x: Int, y: Int): IntArray {
            if (type == 3) return intArrayOf((x / 2 + y / 3 + (if (x < pic.width / 2 && y < pic.height / 2) 0 else max / 2)) % (max + 1))
            val c = pic.rgb(x, y)
            val color = if (gray) intArrayOf(c and 0xFF) else intArrayOf(c shr 16, c shr 8 and 0xFF, c and 0xFF)
            return IntArray(color.size) { if (bits == 16) color[it] * 257 else color[it] shr (8 - bits) } + if (alpha) intArrayOf(opacity(x, y)) else IntArray(0)
        }
        val interlaced = r.nextInt(6) == 0
        val raw = ByteArrayOutputStream()
        for ((x0, y0, dx, dy) in if (interlaced) ADAM7 else listOf(listOf(0, 0, 1, 1))) {
            if (x0 >= pic.width) continue
            for (y in y0 until pic.height step dy) {
                raw.write(0)
                var held = 0L
                var count = 0
                for (x in x0 until pic.width step dx) for (s in samples(x, y)) {
                    held = held shl bits or s.toLong()
                    count += bits
                    while (count >= 8) {
                        count -= 8
                        raw.write((held shr count).toInt())
                    }
                    held = held and ((1L shl count) - 1)
                }
                if (count > 0) raw.write((held shl (8 - count)).toInt())
            }
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        TestImages.chunk(out, "IHDR", TestImages.be32(pic.width.toLong()) + TestImages.be32(pic.height.toLong()) + byteArrayOf(bits.toByte(), type.toByte(), 0, 0, if (interlaced) 1 else 0))
        var kind = "png type $type of $bits${if (interlaced) " interlaced" else ""}"
        when (r.nextInt(8)) {
            0, 1 -> {
                val icc = if (gray) IccProfiles.gray(563) else listOf(IccProfiles.adobeRgb(), IccProfiles.srgb()).random(r)
                TestImages.chunk(out, "iCCP", "a profile".toByteArray() + byteArrayOf(0, 0) + FakeJxl.deflate(icc))
                kind += " profile"
            }
            2 -> {
                TestImages.chunk(out, "gAMA", TestImages.be32(listOf(45_455L, 55_556L, 100_000L).random(r)))
                kind += " gamma"
            }
            3 -> TestImages.chunk(out, "sRGB", byteArrayOf(0))
        }
        if (type == 3) TestImages.chunk(out, "PLTE", ByteArray(colors.size * 3) { (colors[it / 3] shr (16 - 8 * (it % 3))).toByte() })
        if (!alpha && r.nextInt(4) == 0) {
            // One color seen through, or some of the palette's.
            val clear = if (type == 3) ByteArray(colors.size) { if (it % 3 == 0) 0x40 else 0xFF.toByte() } else samples(0, 0).flatMap { listOf((it shr 8).toByte(), it.toByte()) }.toByteArray()
            TestImages.chunk(out, "tRNS", clear)
            kind += " see-through"
        }
        if (r.nextInt(12) == 0) {
            val turned = r.nextInt(1, 9)
            TestImages.chunk(out, "eXIf", exif(turned))
            kind += " turned $turned"
        }
        if (r.nextInt(6) == 0) TestImages.chunk(out, "tEXt", "Software".toByteArray() + 0 + "a program".toByteArray())
        TestImages.chunk(out, "IDAT", FakeJxl.deflate(raw.toByteArray()))
        TestImages.chunk(out, "IEND", ByteArray(0))
        return Made(kind, "png", out.toByteArray())
    }

    /** A TIFF structure holding [orientation] alone, as EXIF data is. */
    private fun exif(orientation: Int) = byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)

    // ---------------------------------------------------------------- what the platform writes

    private fun webp(n: Int, r: Random): Made {
        val pic = picture(n, r)
        val lossless = r.nextInt(3) > 0
        val alpha = r.nextInt(4) == 0
        val image = Bitmap.createBitmap(pic.width, pic.height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(pic.width * pic.height) { i -> (if (alpha && i % 7 == 0) 0x80 else 0xFF) shl 24 or pic.rgb(i % pic.width, i / pic.width) }
        image.setPixels(pixels, 0, pic.width, 0, 0, pic.width, pic.height)
        var bytes = ByteArrayOutputStream().also { image.compress(if (lossless) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY, 90, it) }.toByteArray()
        image.recycle()
        var kind = "webp ${if (lossless) "lossless" else "lossy"}${if (alpha) " see-through" else ""}"
        when (r.nextInt(5)) {
            0 -> {
                bytes = WebpIcc.embed(bytes, IccProfiles.adobeRgb())!!
                kind += " profile"
            }
            1, 2 -> {
                val turned = r.nextInt(1, 9)
                val at = generateSequence(12) { it + 8 + le32(bytes, it + 4).let { size -> size + (size and 1) } }.takeWhile { it + 8 <= bytes.size }.first { String(bytes, it, 3) == "VP8" && bytes[it + 3] != 'X'.code.toByte() }
                val head = byteArrayOf(if (alpha) 0x18 else 0x08, 0, 0, 0) + le(pic.width - 1, 3) + le(pic.height - 1, 3)
                val body = "WEBP".toByteArray() + riff("VP8X", head) + bytes.copyOfRange(at, bytes.size) + riff("EXIF", exif(turned))
                bytes = "RIFF".toByteArray() + le(body.size, 4) + body
                kind += " turned $turned"
            }
        }
        // What a program notes at length, which only a page made anew is without.
        if (r.nextBoolean()) {
            val more = riff("XMP ", ByteArray(3000) { (it % 60 + 32).toByte() })
            bytes = "RIFF".toByteArray() + le(bytes.size - 8 + more.size, 4) + bytes.copyOfRange(8, bytes.size) + more
        }
        return Made(kind, "webp", bytes)
    }

    private fun riff(kind: String, data: ByteArray) = kind.toByteArray() + le(data.size, 4) + data + ByteArray(data.size and 1)

    private fun le(v: Int, bytes: Int) = ByteArray(bytes) { (v shr (8 * it)).toByte() }

    private fun le32(b: ByteArray, at: Int) = ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun bmp(n: Int, r: Random): Made {
        val pic = picture(n, r)
        val palette = r.nextInt(3) == 0
        val image = if (palette) {
            val colors = List(256) { pic.rgb(it * pic.width / 256, it * pic.height / 256) }
            fun channel(shift: Int) = ByteArray(256) { (colors[it] shr shift).toByte() }
            BufferedImage(pic.width, pic.height, BufferedImage.TYPE_BYTE_INDEXED, IndexColorModel(8, 256, channel(16), channel(8), channel(0))).also {
                for (y in 0 until pic.height) for (x in 0 until pic.width) it.raster.setSample(x, y, 0, (x + 3 * y + n) % 256)
            }
        } else {
            BufferedImage(pic.width, pic.height, BufferedImage.TYPE_3BYTE_BGR).also { for (y in 0 until pic.height) for (x in 0 until pic.width) it.setRGB(x, y, pic.rgb(x, y)) }
        }
        val writer = ImageIO.getImageWritersByFormatName("bmp").next()
        val param = writer.defaultWriteParam
        val packed = palette && r.nextBoolean()
        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
        param.compressionType = if (packed) "BI_RLE8" else "BI_RGB"
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use {
            writer.output = it
            writer.write(null, IIOImage(image, null, null), param)
        }
        writer.dispose()
        return Made("bmp${if (palette) " palette" else ""}${if (packed) " packed" else ""}", "bmp", out.toByteArray())
    }

    private fun gif(n: Int, r: Random): Made {
        val pic = picture(n, r)
        val moving = r.nextInt(3) == 0
        val colors = if (moving) intArrayOf(pic.rgb(0, 0), 0xFFFFFF) else intArrayOf(pic.rgb(0, 0))
        return Made(if (moving) "gif animated" else "gif", "gif", TestImages.gif(pic.width, pic.height, *colors))
    }

    // ---------------------------------------------------------------- TIFF

    private fun tiff(n: Int, r: Random): Made {
        val gray = r.nextInt(3) == 0
        val pic = picture(n, r, gray)
        val bits = listOf(8, 8, 8, 16).random(r)
        val alpha = r.nextInt(5) == 0
        val channels = (if (gray) 1 else 3) + (if (alpha) 1 else 0)
        val order = if (r.nextBoolean()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val samples = ByteBuffer.allocate(pic.width * pic.height * channels * bits / 8).order(order)
        for (y in 0 until pic.height) for (x in 0 until pic.width) {
            val c = pic.rgb(x, y)
            for (i in 0 until channels) {
                val s = if (alpha && i == channels - 1) (if ((x + y) % 3 == 0) 0x90 else 0xFF) else if (gray) c and 0xFF else c shr (16 - 8 * i) and 0xFF
                if (bits == 8) samples.put(s.toByte()) else samples.putShort((s * 257).toShort())
            }
        }
        val icc = if (r.nextInt(5) == 0) if (gray) IccProfiles.gray(563) else IccProfiles.adobeRgb() else null
        val turned = if (r.nextInt(6) == 0) r.nextInt(1, 9) else 1
        val pages = if (r.nextInt(10) == 0) 2 else 1
        val tags = ArrayList<Triple<Int, Int, Any>>()
        tags += Triple(256, 4, pic.width)
        tags += Triple(257, 4, pic.height)
        tags += Triple(258, 3, ShortArray(channels) { bits.toShort() })
        tags += Triple(259, 3, 1)
        tags += Triple(262, 3, if (gray) 1 else 2)
        tags += Triple(273, 4, STRIP)
        tags += Triple(274, 3, turned)
        tags += Triple(277, 3, channels)
        tags += Triple(278, 4, pic.height)
        tags += Triple(279, 4, samples.capacity())
        if (alpha) tags += Triple(338, 3, 2)
        if (icc != null) tags += Triple(34675, 7, icc)
        val out = ByteArrayOutputStream()
        fun put(v: Int, bytes: Int) = out.write(ByteBuffer.allocate(4).order(order).putInt(v).array().let { if (order == ByteOrder.LITTLE_ENDIAN) it.copyOf(bytes) else it.copyOfRange(4 - bytes, 4) })
        out.write((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray())
        put(42, 2)
        val directory = 8 + samples.capacity()
        put(directory, 4)
        out.write(samples.array())
        for (page in 0 until pages) {
            val start = out.size()
            val size = 2 + 12 * tags.size + 4
            val long = ByteArrayOutputStream()
            put(tags.size, 2)
            for ((tag, type, value) in tags) {
                put(tag, 2)
                put(type, 2)
                val data = when (value) {
                    is ByteArray -> value
                    is ShortArray -> ByteBuffer.allocate(2 * value.size).order(order).apply { value.forEach { putShort(it) } }.array()
                    STRIP -> ByteBuffer.allocate(4).order(order).putInt(8).array()
                    else -> if (type == 3) ByteBuffer.allocate(2).order(order).putShort((value as Int).toShort()).array() else ByteBuffer.allocate(4).order(order).putInt(value as Int).array()
                }
                put(data.size / (if (type == 3) 2 else if (type == 4) 4 else 1), 4)
                if (data.size <= 4) {
                    out.write(data.copyOf(4))
                } else {
                    put(start + size + long.size(), 4)
                    long.write(data)
                    if (long.size() % 2 == 1) long.write(0)
                }
            }
            put(if (page < pages - 1) start + size + long.size() else 0, 4)
            long.writeTo(out)
        }
        val kind = "tiff ${if (gray) "gray" else "rgb"} of $bits${if (alpha) " see-through" else ""}${if (icc != null) " profile" else ""}${if (turned > 1) " turned $turned" else ""}${if (pages > 1) " of two" else ""}"
        return Made(kind, if (r.nextInt(3) == 0) "tiff" else "tif", out.toByteArray())
    }

    // ---------------------------------------------------------------- what the stand-ins write

    private fun jxl(n: Int, r: Random): Made {
        if (r.nextInt(3) == 0) return jpeg(n, r).let { Made("jxl of ${it.kind}", "jxl", codec.jxl.transcode(it.bytes, 1)) }
        val gray = r.nextInt(3) == 0
        val pic = picture(n, r, gray)
        val lossy = r.nextInt(3) == 0
        val alpha = lossy || r.nextInt(4) == 0
        val channels = (if (gray && !lossy) 1 else 3) + (if (alpha) 1 else 0)
        val data = ByteArray(pic.width * pic.height * channels) { i ->
            val p = i / channels
            val c = i % channels
            if (alpha && c == channels - 1) (if (!lossy && p % 5 == 0) 0x60 else 0xFF).toByte() else (pic.rgb(p % pic.width, p / pic.width) shr (16 - 8 * c)).toByte()
        }
        val pixels = Pixels(pic.width, pic.height, channels, 8, data)
        if (lossy) return Made("jxl lossy", "jxl", codec.jxl.lossy(pixels))
        val icc = if (r.nextInt(4) == 0) if (channels <= 2) IccProfiles.gray(563) else IccProfiles.adobeRgb() else null
        val made = codec.encoded(pixels, icc, spare = if (r.nextBoolean()) 200 else 0)
        return Made("jxl lossless of $channels${if (icc != null) " profile" else ""}", "jxl", made)
    }

    private fun iso(n: Int, r: Random): Made {
        val name = ISO.random(r)
        val file = javaClass.getResourceAsStream("/avif/$name.avif")!!.use { it.readBytes() }
        return Made("avif $name", "avif", file + Jp2Streams.box("free", ByteBuffer.allocate(4).putInt(n).array()))
    }

    private fun jp2(n: Int, r: Random): Made {
        val pic = picture(n, r)
        val reversible = r.nextBoolean()
        val stream = Jp2Streams.codestream(pic.width, pic.height, bits = if (r.nextInt(3) == 0) listOf(8) else listOf(8, 8, 8), reversible = reversible)
        val file = Jp2Streams.boxed(stream, listOf(Jp2Streams.space(16)), after = Jp2Streams.box("uuid", ByteArray(16) + ByteBuffer.allocate(4).putInt(n).array()))
        return Made("jp2 ${if (reversible) "reversible" else "irreversible"}", "jp2", file)
    }

    private companion object {
        const val JPEG_TREE = "javax_imageio_jpeg_image_1.0"
        const val STRIP = -8

        /** Color type and bits per sample. */
        val PNG_FORMS = listOf(0 to 1, 0 to 2, 0 to 4, 0 to 8, 0 to 8, 0 to 16, 2 to 8, 2 to 8, 2 to 8, 2 to 16, 3 to 1, 3 to 4, 3 to 8, 3 to 8, 4 to 8, 4 to 16, 6 to 8, 6 to 8, 6 to 16)
        val ADAM7 = listOf(listOf(0, 0, 8, 8), listOf(4, 0, 8, 8), listOf(0, 4, 4, 8), listOf(2, 0, 4, 4), listOf(0, 2, 2, 4), listOf(1, 0, 2, 2), listOf(0, 1, 1, 2))
        val ISO = listOf("lossless", "lossy", "layered-tiny", "lossless-gray")
    }
}

/**
 * [FakeJxl] whose files keep their color profile, as real ones do, and which can fail from some call on: it
 * then [breaks] as told, once, or time after time.
 */
internal class StandInJxl(val jxl: FakeJxl = FakeJxl()) : JxlCodec by jxl {
    enum class Fault { NOTHING, THROWS, MEMORY, WRONG }

    /** Hears each call that makes or reads pixels; what it answers is done to that call. */
    @Volatile
    var breaks: () -> Fault? = { null }

    /** [work], or what goes wrong with it: only what is [written] may come out wrong, as nothing tells what is read. */
    private inline fun faulty(written: Boolean, work: () -> ByteArray?): ByteArray? = when (breaks()) {
        null -> work()
        Fault.NOTHING -> null
        Fault.THROWS -> throw IllegalStateException("odd page")
        Fault.MEMORY -> throw OutOfMemoryError("page too large")
        Fault.WRONG -> if (written) work()?.let(::spoiled) else null
    }

    /** [file] with one byte of its picture changed. */
    private fun spoiled(file: ByteArray): ByteArray = jxl.reconstruct(file)?.let { jpeg -> jxl.transcode(jpeg.also { it[it.size - 1]++ }, 1) } ?: jxl.info(file)!!.let { info ->
        val data = jxl.decode(file, info.channels, info.bits)!!.copyOf().also { it[0]++ }
        encoded(Pixels(info.width, info.height, info.channels, info.bits, data), iccIn(file))
    }

    override fun transcode(jpeg: ByteArray, effort: Int): ByteArray? = faulty(written = true) { jxl.transcode(jpeg, effort) }

    override fun reconstruct(jxl: ByteArray): ByteArray? = faulty(written = false) { this.jxl.reconstruct(jxl) }

    override fun decode(jxl: ByteArray, channels: Int, bits: Int, srgb: Boolean): ByteArray? = faulty(written = false) { this.jxl.decode(jxl, channels, bits, srgb) }

    override fun profile(jxl: ByteArray): ByteArray = iccIn(jxl)?.let { byteArrayOf(JxlCodec.PROFILE_ICC) + it } ?: SRGB

    override fun iccOfPixels(jxl: ByteArray): ByteArray = iccIn(jxl) ?: SRGB

    override fun encode(pixels: ByteArray, width: Int, height: Int, channels: Int, bits: Int, profile: ByteArray?, effort: Int, tier: Int): ByteArray? =
        faulty(written = true) { encoded(Pixels(width, height, channels, bits, pixels), profile?.takeUnless { it.contentEquals(SRGB) }?.let { it.copyOfRange(1, it.size) }) }

    /** [pixels] in [icc] (sRGB when null) as a lossless JPEG XL, [spare] bytes larger than it need be. */
    fun encoded(pixels: Pixels, icc: ByteArray?, spare: Int = 0): ByteArray {
        val file = jxl.encode(pixels.data, pixels.width, pixels.height, pixels.channels, pixels.bits, icc, 7, 0) + ByteArray(spare)
        return if (icc == null) file else FakeJxl.deflate(icc).let { file + it + ByteBuffer.allocate(4).putInt(it.size).array() + MARK }
    }

    /** The color profile kept at the end of [file]; null without one. */
    fun iccIn(file: ByteArray): ByteArray? {
        if (file.size < 8 || !file.copyOfRange(file.size - 4, file.size).contentEquals(MARK)) return null
        val size = ByteBuffer.wrap(file, file.size - 8, 4).int
        return FakeJxl.inflate(file.copyOfRange(file.size - 8 - size, file.size - 8))
    }

    /** What [file] shows, to be read by the platform: the JPEG it holds, else its pixels as a PNG. */
    fun shown(file: ByteArray): ByteArray = jxl.reconstruct(file) ?: jxl.info(file)!!.let { info: JxlInfo ->
        Png.encode(Pixels(info.width, info.height, info.channels, info.bits, jxl.decode(file, info.channels, info.bits)!!), iccIn(file))
    }

    private companion object {
        val MARK = "icc!".toByteArray()
        val SRGB = byteArrayOf(0)
    }
}

/** The platform's codecs as the tests have them, those missing there (AVIF, JPEG 2000) drawing a picture told by the file's bytes. */
internal class StandInImages : PlatformImages by AndroidImages {
    /** True where bitmaps lie in memory blue first, as on a PC, not red first as on Android. */
    private val blueFirst: Boolean by lazy {
        val red = Bitmap.createBitmap(intArrayOf(0xFFFF0000.toInt()), 1, 1, Bitmap.Config.ARGB_8888)
        ByteBuffer.allocate(4).also(red::copyPixelsToBuffer).get(0).toInt() == 0
    }

    private fun Pixels.asOnAndroid() = if (!blueFirst) this else Pixels(width, height, channels, bits, ByteArray(data.size) { data[if (it % 4 == 3 || it % 4 == 1) it else it xor 2] })

    override fun decode(bytes: ByteArray): Pixels? = AndroidImages.decode(bytes)?.asOnAndroid()

    override fun webp(pixels: Pixels, lossless: Boolean, quality: Int): ByteArray? = AndroidImages.webp(pixels.asOnAndroid(), lossless, quality)

    override fun jpeg(pixels: Pixels, quality: Int): ByteArray? = AndroidImages.jpeg(pixels.asOnAndroid(), quality)

    override fun isoPixels(page: ByteArray): Pixels? = drawn(page)

    override fun jp2Pixels(page: ByteArray, asStored: Boolean): Pixels? = drawn(page)

    fun drawn(page: ByteArray): Pixels {
        val (w, h) = PageProbe.sizeOf(page)!!
        val pic = MadeUpPages.Picture(CRC32().apply { update(page) }.value.toInt() ushr 8, w, h, gray = false)
        return Pixels(w, h, 4, 8, ByteArray(w * h * 4) { i -> if (i % 4 == 3) -1 else (pic.rgb(i / 4 % w, i / 4 / w) shr (16 - 8 * (i % 4))).toByte() })
    }
}

/** What a page shows: its pixels as the reader decodes them, turned and in its colors as the file says. */
internal class Look(val width: Int, val height: Int, private val argb: IntArray) {
    /** The largest difference of one sample, as much of it as its opacity lets show; [Int.MAX_VALUE] for another size. */
    fun most(other: Look): Int {
        if (width != other.width || height != other.height) return Int.MAX_VALUE
        fun shown(color: Int, s: Int) = (color ushr s and 0xFF).let { if (s == 24) it else (it * (color ushr 24) + 127) / 255 }
        var most = 0
        for (i in argb.indices) if (argb[i] != other.argb[i]) for (s in 0..24 step 8) most = maxOf(most, abs(shown(argb[i], s) - shown(other.argb[i], s)))
        return most
    }

    /** The mean difference of the samples; infinite for another size. */
    fun mean(other: Look): Double {
        if (width != other.width || height != other.height) return Double.POSITIVE_INFINITY
        var sum = 0L
        for (i in argb.indices) for (s in 0..24 step 8) sum += abs((argb[i] ushr s and 0xFF) - (other.argb[i] ushr s and 0xFF))
        return sum / (argb.size * 4.0)
    }

    val opaque: Boolean get() = argb.all { it ushr 24 == 0xFF }

    /** This, each pixel [scale] times as wide and tall. */
    fun times(scale: Int) = Look(width * scale, height * scale, IntArray(argb.size * scale * scale) { argb[it / (width * scale) / scale * width + it % (width * scale) / scale] })

    fun bitmap(): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setPixels(argb, 0, width, 0, 0, width, height) }

    companion object {
        /** What the image file [page] shows; [codec] and [images] read what the platform here does not. */
        fun of(page: ByteArray, codec: StandInJxl, images: StandInImages): Look {
            val file = when (ImageKind.sniff(page)) {
                ImageKind.JXL -> codec.shown(page)
                ImageKind.AVIF, ImageKind.HEIF, ImageKind.JP2 -> Png.encode(images.drawn(page))
                else -> page
            }
            val bitmap = Decoders.decode(file, Target())
            val argb = IntArray(bitmap.width * bitmap.height)
            // Not every bitmap decoded can be read as it is.
            val soft = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
            soft.getPixels(argb, 0, soft.width, 0, 0, soft.width, soft.height)
            return Look(bitmap.width, bitmap.height, argb)
        }
    }
}
