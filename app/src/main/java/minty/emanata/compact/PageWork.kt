package minty.emanata.compact

import minty.emanata.reader.Decoders
import minty.emanata.reader.IccProfile
import minty.emanata.reader.ImageKind
import minty.emanata.reader.Jp2
import minty.emanata.reader.PixelLimits
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Tiff
import java.io.File

/** What compaction needs of the platform's image codecs. */
interface PlatformImages {
    /**
     * A PNG, BMP or WebP as RGBA of 8 bits, not premultiplied; null unless decoded exactly
     * as stored, in sRGB.
     */
    fun decode(bytes: ByteArray): Pixels?

    /**
     * RGBA [pixels] (8 bits) as a WebP: lossless, else lossy at [quality]; null where the
     * platform cannot (lossless before Android 11, a side over [PageWork.WEBP_MAX_SIDE]).
     */
    fun webp(pixels: Pixels, lossless: Boolean, quality: Int): ByteArray?

    /** Opaque RGBA [pixels] (8 bits) as a JPEG at [quality]; null where the platform cannot. */
    fun jpeg(pixels: Pixels, quality: Int): ByteArray?

    /**
     * An AVIF (its full image, layered ones too) or HEIF page as RGBA of 8 bits, not
     * premultiplied, in sRGB; null where it does not decode.
     */
    fun isoPixels(page: ByteArray): Pixels?

    /**
     * A JPEG 2000 page decoded whole as RGBA of 8 bits, not premultiplied (samples over 8
     * bits cut to 8), in sRGB, or with [asStored] in its own color profile (CMYK and Lab in sRGB
     * always); null where it does not decode whole or its profile does not convert.
     */
    fun jp2Pixels(page: ByteArray, asStored: Boolean): Pixels?

    /** Whether colors in [profile] are known to be sRGB's ([IccProfile.isSrgb]). */
    fun isSrgb(profile: IccProfile): Boolean
}

/**
 * Each page made anew, or left alone (null). [compact]: a small page that decodes fast,
 * without a pixel changed, kept only when smaller. [compatible]: a page in a format few reader apps
 * open (JPEG XL, AVIF, HEIF, TIFF, JPEG 2000) as one every reader app opens. Every page made losslessly is
 * checked before it is kept: a JPEG rebuilt byte for byte, or the pixels decoded back the same.
 */
class PageWork(private val jxl: JxlCodec, private val images: PlatformImages) {
    /** A page made anew: its [bytes] and extension [ext]; [reencoded] when its pixels changed slightly; [file] when it is kept there too until its book is written. */
    class Made(val bytes: ByteArray, val ext: String, val reencoded: Boolean = false, val file: File? = null)

    /** A page that should have been made anew and could not: it stays as it is. [broken] when what makes it failed on it, rather than a rule leaving it out: another try may go otherwise. */
    class Unconverted(why: String, val broken: Boolean = false) : Exception(why)

    /**
     * About the memory (Java heap) making [page] anew takes at most: its bytes three times
     * over (the page, what it becomes, what that gives back), and for decoded pixels
     * [BYTES_PER_PIXEL] per pixel, more for a TIFF kept in 16 bits ([tiff16Bytes]);
     * [Long.MAX_VALUE] when its size is unknown.
     */
    fun memoryFor(page: ByteArray): Long {
        val bytes = page.size * 3L
        val kind = ImageKind.sniff(page)
        if (kind == ImageKind.JPEG) return bytes
        val size = PageProbe.sizeOf(page) ?: return Long.MAX_VALUE
        val perPixel = if (kind == ImageKind.TIFF) maxOf(BYTES_PER_PIXEL, tiff16Bytes(page)) else BYTES_PER_PIXEL
        return bytes + size[0].toLong() * size[1] * perPixel
    }

    /**
     * Bytes per pixel a TIFF page kept in 16 bits ([Tiff.Page.sixteenBit]) holds at most:
     * its samples, PNG's filtered rows of them, and what decodes back, 2 bytes a channel
     * each; 0 for any other page.
     */
    private fun tiff16Bytes(page: ByteArray): Int {
        val p = runCatching { Tiff.page(Tiff.ByteInput(page)) }.getOrNull()?.takeIf { it.sixteenBit } ?: return 0
        return 3 * p.channels * 2
    }

    /** The page last made anew on each thread, or tried, and its sides, where its pixels were decoded for it. */
    private val seen = ThreadLocal<Pair<ByteArray, SpreadSeams.Sides>?>()

    /**
     * The sides of [page], just given to [compact] or [compatible] on this thread, whether or
     * not it was made anew; told once. Known where that decoded its pixels in sRGB, all opaque at
     * the sides; nothing is decoded for them.
     */
    fun sides(page: ByteArray): SpreadSeams.Sides? {
        val found = seen.get()?.takeIf { it.first === page }?.second
        seen.remove()
        return found
    }

    /** [pixels], those of [page] in sRGB, looked at for its [sides]. */
    private fun Pixels.seenIn(page: ByteArray): Pixels {
        if (bits != 8) return this
        val color = channels >= 3
        val alpha = channels % 2 == 0
        var opaque = true
        val sides = SpreadSeams.sidesOf(width, height) { x, columns, out ->
            var o = 0
            for (y in 0 until height) for (column in x until x + columns) {
                val i = (y * width + column) * channels
                val r = data[i].toInt() and 0xFF
                val g = if (color) data[i + 1].toInt() and 0xFF else r
                val b = if (color) data[i + 2].toInt() and 0xFF else r
                if (alpha && data[i + channels - 1] != (-1).toByte()) opaque = false
                out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        if (sides != null && opaque) seen.set(page to sides)
        return this
    }

    /**
     * [page] made smaller without changing a pixel; null to keep it, as one over the most
     * pixels the reader shows of a JPEG XL ([Decoders.MAX_JXL_PIXELS]), which it shows as it is.
     */
    fun compact(page: ByteArray): Made? {
        seen.remove()
        val size = PageProbe.sizeOf(page)
        if (size != null && size[0].toLong() * size[1] > Decoders.MAX_JXL_PIXELS) return null
        val made = when (PageProbe.formOf(page)) {
            PageForm.JPEG -> transcode(page, EFFORT_TRANSCODE)
            PageForm.LOSSLESS -> losslessIn(page)
            PageForm.JXL -> recompress(page)
            PageForm.OTHER -> null
        }
        return made?.takeIf { it.bytes.size < page.size }
    }

    /**
     * [page] as one every reader app opens: a JPEG XL holding a JPEG as that JPEG, a lossless
     * one, and an AVIF stored lossless ([PageProbe.avifLossless]), as lossless WebP (PNG
     * before Android 11, for 16 bits, for a side too long, and where the WebP does not
     * decode back the same); a lossy JPEG XL, any other AVIF or a HEIF as very-high-quality
     * WebP ([lossy]); a TIFF as lossless WebP or PNG ([tiffOut]); a JPEG 2000 by its
     * wavelet ([jp2Out]); null for every other
     * page. Throws [Unconverted] for one it cannot make so, among them an animation and one of over
     * [PixelLimits.WHOLE] pixels, as all of them are held here.
     */
    fun compatible(page: ByteArray): Made? {
        seen.remove()
        // A JPEG held in JPEG XL is rebuilt without decoding it.
        if (needsCompatible(page) && !PageProbe.jxlHoldsJpeg(page)) {
            PageProbe.sizeOf(page)?.let { if (it[0].toLong() * it[1] > PixelLimits.WHOLE) throw Unconverted("Too large") }
        }
        when (ImageKind.sniff(page)) {
            ImageKind.JXL -> Unit
            ImageKind.TIFF -> return tiffOut(page)
            ImageKind.AVIF -> return if (PageProbe.avifLossless(page)) losslessIso(page) else reencoded(page)
            ImageKind.HEIF -> return reencoded(page)
            ImageKind.JP2 -> return jp2Out(page)
            else -> return null
        }
        if (PageProbe.jxlHoldsJpeg(page)) jxl.reconstruct(page)?.let { return Made(it, "jpg") }
        val info = jxl.info(page) ?: throw Unconverted("Unreadable JPEG XL")
        if (info.animated) throw Unconverted("Animated JPEG XL")
        return (if (info.lossless) losslessOut(page, info) else lossyOut(page, info)) ?: throw Unconverted("JPEG XL not converted")
    }

    /** An AVIF or HEIF still image made [lossy]. */
    private fun reencoded(page: ByteArray): Made = lossy(isoPixels(page), null) ?: throw Unconverted("Image not converted")

    /** A lossless AVIF still image as lossless WebP, else PNG. */
    private fun losslessIso(page: ByteArray): Made {
        val pixels = isoPixels(page)
        return losslessWebp(pixels, null) ?: png(reduced(pixels), null) ?: throw Unconverted("Image not converted")
    }

    /**
     * A JPEG 2000 page: one of the irreversible 9/7 wavelet (lossy) made [lossy], in sRGB; a
     * reversible (5/3) one as lossless WebP, else PNG (a gray profile too), its samples as they
     * are and its profile embedded unless sRGB, [Made.reencoded] when a component has over 8
     * bits, which the decoder cuts to 8, or its samples are CMYK or Lab, made sRGB. Throws
     * [Unconverted] for one whose color profile cannot be used ([Jp2.Header.colorsUnknown]) or, of
     * 9/7, does not convert, and for CMYK by a profile with a fifth component, which the four of a
     * bitmap have no place for: its colors or transparency would be lost. So for one shown without
     * its transparency ([Jp2.Header.opaqued]) or not at all ([Jp2.Header.fits]).
     */
    private fun jp2Out(page: ByteArray): Made {
        val header = Jp2.header(page) ?: throw Unconverted("Unreadable JPEG 2000")
        if (header.colorsUnknown) throw Unconverted("JPEG 2000 colors not known")
        if (header.table?.cmyk == true && header.bits.size > 4) throw Unconverted("JPEG 2000 of CMYK and more")
        if (!header.fits || header.opaqued) throw Unconverted("JPEG 2000 not decoded or converted")
        val pixels = images.jp2Pixels(page, asStored = !header.lossy) ?: throw Unconverted("JPEG 2000 not decoded or converted")
        if (header.lossy || header.profile == null) pixels.seenIn(page)
        if (header.lossy) return lossy(pixels, null) ?: throw Unconverted("JPEG 2000 not converted")
        val profile = header.profile?.takeUnless(images::isSrgb)
        val webp = if (profile?.gray == true) null else losslessWebp(pixels, profile?.bytes)
        val made = webp ?: png(reduced(pixels, allowGray = profile?.gray != false), profile?.bytes) ?: throw Unconverted("JPEG 2000 not converted")
        return if (header.deepest > 8 || header.space == Jp2.CMYK || header.table != null) Made(made.bytes, made.ext, reencoded = true) else made
    }

    private fun isoPixels(page: ByteArray): Pixels {
        if (PageProbe.isoSequence(page)) throw Unconverted("Animated image")
        return images.isoPixels(page)?.seenIn(page) ?: throw Unconverted("Image not decoded")
    }

    /** The JPEG [jpeg] transcoded at [effort], kept once it rebuilds byte for byte. */
    private fun transcode(jpeg: ByteArray, effort: Int): Made? {
        val out = jxl.transcode(jpeg, effort) ?: return null
        return if (jxl.reconstruct(out)?.contentEquals(jpeg) == true) Made(out, "jxl") else null
    }

    /** [pixels] in [profile] (sRGB when null) as lossless JPEG XL that decodes fast ([TIER_LOSSLESS]), kept once it decodes back the same. */
    private fun lossless(pixels: Pixels, profile: ByteArray?, effort: Int): Made? {
        val out = jxl.encode(pixels.data, pixels.width, pixels.height, pixels.channels, pixels.bits, profile, effort, TIER_LOSSLESS) ?: return null
        val back = jxl.decode(out, pixels.channels, pixels.bits) ?: return null
        return if (back.contentEquals(pixels.data)) Made(out, "jxl") else null
    }

    /** A JPEG XL made smaller: one holding a JPEG transcoded anew, a lossless one encoded anew in its own profile. */
    private fun recompress(page: ByteArray): Made? {
        if (PageProbe.jxlHoldsJpeg(page)) return jxl.reconstruct(page)?.let { transcode(it, EFFORT_REPACK) }
        val info = jxl.info(page) ?: return null
        if (!info.lossless || (info.bits != 8 && info.bits != 16) || (info.alphaBits != 0 && info.alphaBits != info.bits)) return null
        val data = jxl.decode(page, info.channels, info.bits) ?: return null
        val profile = jxl.profile(page) ?: return null
        val pixels = Pixels(info.width, info.height, info.channels, info.bits, data)
        if (info.srgb) pixels.seenIn(page)
        val made = lossless(pixels, profile, EFFORT_RECOMPRESS) ?: return null
        val icc = jxl.iccOfPixels(page) ?: return null
        return made.takeIf { jxl.iccOfPixels(it.bytes)?.contentEquals(icc) == true }
    }

    /**
     * A lossless JPEG XL as lossless WebP, else PNG (a gray profile, which Android ignores in a
     * WebP; the WebP encoder may change the color of pixels fully transparent); its profile
     * embedded unless sRGB.
     */
    private fun losslessOut(page: ByteArray, info: JxlInfo): Made? {
        val icc = if (info.srgb) null else jxl.iccOfPixels(page) ?: return null
        val bits = info.sampleBits
        if (bits == 8 && (icc == null || iccSpace(icc) != ICC_GRAY)) {
            val rgba = jxl.decode(page, 4, 8)?.let { Pixels(info.width, info.height, 4, 8, it) } ?: return null
            if (info.srgb) rgba.seenIn(page)
            losslessWebp(rgba, icc)?.let { return it }
        }
        val pixels = jxl.decode(page, info.channels, bits)?.let { Pixels(info.width, info.height, info.channels, bits, it) } ?: return null
        return png(pixels, icc)
    }

    /** RGBA [rgba] (8 bits) as lossless WebP, profile [icc] embedded, once it decodes back the same; else null. */
    private fun losslessWebp(rgba: Pixels, icc: ByteArray?): Made? {
        val webp = images.webp(rgba, lossless = true, quality = WEBP_LOSSLESS_EFFORT) ?: return null
        if (!rgba.same(images.decode(webp))) return null
        val out = if (icc == null) webp else WebpIcc.embed(webp, icc) ?: return null
        return Made(out, "webp")
    }

    /** [pixels] as PNG, profile [icc] embedded, [significant] bits noted ([Png.encode]), once it decodes back the same; else null. */
    private fun png(pixels: Pixels, icc: ByteArray?, significant: IntArray? = null): Made? {
        val png = Png.encode(pixels, icc, significant)
        return if (pixels.same(Png.decode(png))) Made(png, "png") else null
    }

    /** A lossy JPEG XL made [lossy], in sRGB where it converts, else in its own profile. */
    private fun lossyOut(page: ByteArray, info: JxlInfo): Made? {
        var icc: ByteArray? = null
        val data = jxl.decode(page, 4, 8, srgb = true) ?: run {
            if (!info.srgb) icc = jxl.iccOfPixels(page) ?: return null
            jxl.decode(page, 4, 8)
        } ?: return null
        val pixels = Pixels(info.width, info.height, 4, 8, data)
        if (icc == null) pixels.seenIn(page)
        return lossy(pixels, icc)
    }

    /**
     * The decoded RGBA pixels of a lossy page, in sRGB or in profile [icc] (embedded), as
     * very-high-quality WebP ([LOSSY_QUALITY], [Made.reencoded]); where a side is too long
     * for WebP ([WEBP_MAX_SIDE]), as a JPEG ([JPEG_QUALITY]) when opaque, in sRGB and
     * short enough ([JPEG_MAX_SIDE]), else as a PNG of those pixels.
     */
    private fun lossy(pixels: Pixels, icc: ByteArray?): Made? {
        val side = maxOf(pixels.width, pixels.height)
        if (side <= WEBP_MAX_SIDE) {
            val webp = images.webp(pixels, lossless = false, quality = LOSSY_QUALITY) ?: return null
            val out = icc?.let { WebpIcc.embed(webp, it) ?: return null } ?: webp
            return Made(out, "webp", reencoded = true)
        }
        if (icc == null && side <= JPEG_MAX_SIDE && !hasAlpha(pixels)) images.jpeg(pixels, JPEG_QUALITY)?.let { return Made(it, "jpg", reencoded = true) }
        // Fewer channels only in sRGB: a color profile takes color samples.
        return png(if (icc == null) reduced(pixels) else pixels, icc)
    }

    /**
     * A lossless page as lossless JPEG XL: a PNG with a color profile read here, its samples
     * as stored and the profile kept as it is; any other as the platform decodes it, in sRGB.
     */
    private fun losslessIn(page: ByteArray): Made? {
        val icc = if (ImageKind.sniff(page) == ImageKind.PNG) PageProbe.pngIcc(page) else null
        if (icc == null) return exactPixels(page)?.let { lossless(reduced(it), null, EFFORT_LOSSLESS) }
        // Unreadable, or with a transparent color, which this reading leaves out.
        if (icc.isEmpty() || PageProbe.pngChunk(page, "tRNS") != null) return null
        val pixels = Png.decode(page)?.takeIf { it.bits == 8 } ?: return null
        val made = lossless(pixels, byteArrayOf(JxlCodec.PROFILE_ICC) + icc, EFFORT_LOSSLESS) ?: return null
        return made.takeIf { jxl.iccOfPixels(it.bytes)?.contentEquals(icc) == true }
    }

    /**
     * A TIFF as lossless WebP, else PNG (a gray profile, a side too long, a WebP that does
     * not decode back the same), checked pixel for pixel: samples finer than 8 bits hold
     * (16-bit, gray of 9-15 bits, palette colors not of 8 bits; [Tiff.Page.sixteenBit]) as a
     * 16-bit PNG, the bits stored noted; samples that decode as stored ([Tiff.samplesExact])
     * as they are; any other (CMYK, premultiplied alpha) as the reader shows them,
     * [Made.reencoded]. Its profile is kept when it suits the samples (gray or RGB). Throws
     * [Unconverted] for a JPEG-compressed one, one that does not decode whole, and one of
     * several pages or turned by its Orientation tag ([Tiff.alone]), which would lose them.
     */
    private fun tiffOut(page: ByteArray): Made {
        val input = Tiff.ByteInput(page)
        val p = try {
            Tiff.page(input)
        } catch (e: Exception) {
            throw Unconverted("TIFF not decoded")
        }
        if (p.jpegCompressed) throw Unconverted("JPEG-compressed TIFF")
        if (!Tiff.alone(input)) throw Unconverted("TIFF of several pages, or turned")
        val icc = Tiff.icc(input)?.takeIf { iccSpace(it) == if (p.isGray) ICC_GRAY else ICC_RGB }
        if (p.sixteenBit) return tiff16(input, p)?.let { png(it, icc, p.significantBits) } ?: throw Unconverted("TIFF not converted")
        val rgba = tiff(page) ?: throw Unconverted("TIFF not decoded")
        if (Tiff.icc(input) == null) rgba.seenIn(page)
        val webp = if (icc == null || !p.isGray) losslessWebp(rgba, icc) else null
        val made = webp ?: png(reduced(rgba, allowGray = icc == null || p.isGray), icc) ?: throw Unconverted("TIFF not converted")
        return if (Tiff.samplesExact(input)) made else Made(made.bytes, made.ext, reencoded = true)
    }

    /** The samples of a [Tiff.Page.sixteenBit] page as 16 bits ([Tiff.decodeSamples]); null unless decoded whole. */
    private fun tiff16(input: Tiff.Input, p: Tiff.Page): Pixels? = try {
        val n = p.channels
        val out = ByteArray(p.width * p.height * n * 2)
        Tiff.decodeSamples(input, p) { x, y, samples, count ->
            var o = (y * p.width + x) * n * 2
            for (i in 0 until count * n) {
                val v = samples[i]
                out[o++] = v.toByte()
                out[o++] = (v shr 8).toByte()
            }
        }
        Pixels(p.width, p.height, n, 16, out)
    } catch (e: Exception) {
        null
    }

    /** A lossless page's pixels as stored; null unless decoded exactly and whole. */
    private fun exactPixels(page: ByteArray): Pixels? =
        if (ImageKind.sniff(page) != ImageKind.TIFF) page.takeIf(PageProbe::whole)?.let(images::decode)?.seenIn(page)
        else tiff(page)?.also { if (Tiff.icc(Tiff.ByteInput(page)) == null) it.seenIn(page) }

    /** A TIFF as the reader shows it, as RGBA; null unless it decodes whole. */
    private fun tiff(page: ByteArray): Pixels? = try {
        val input = Tiff.ByteInput(page)
        val p = Tiff.page(input)
        val out = ByteArray(p.width * p.height * 4)
        Tiff.decode(input, p, 1, { _, _ -> throw IllegalStateException("JPEG in TIFF") }, whole = true) { x, y, pixels, count ->
            var o = (y * p.width + x) * 4
            for (i in 0 until count) {
                val c = pixels[i]
                out[o++] = (c shr 16).toByte()
                out[o++] = (c shr 8).toByte()
                out[o++] = c.toByte()
                out[o++] = (c ushr 24).toByte()
            }
        }
        Pixels(p.width, p.height, 4, 8, out)
    } catch (e: Exception) {
        null
    }

    companion object {
        /** libjxl efforts: JPEG transcode and lossless as quick as useful, and higher for files already JPEG XL, which a quick pass would not shrink. */
        const val EFFORT_TRANSCODE = 7
        const val EFFORT_LOSSLESS = 7
        const val EFFORT_REPACK = 9
        const val EFFORT_RECOMPRESS = 9

        /** libjxl's faster-decoding tier of lossless pages: about a third less decode time for a few percent more size. */
        const val TIER_LOSSLESS = 1

        /** WebP quality of a lossy page made compatible: very high, the smallest that shows no loss in comparisons. */
        const val LOSSY_QUALITY = 90

        /** JPEG quality of a lossy page too tall or wide for WebP: very high too. */
        const val JPEG_QUALITY = 95

        /** Longest side WebP holds. */
        const val WEBP_MAX_SIDE = 16_383

        /** Longest side the platform's JPEG encoder (libjpeg-turbo) writes. */
        const val JPEG_MAX_SIDE = 65_500

        /** Android's lossless WebP takes its effort as "quality": 100 is the smallest. */
        const val WEBP_LOSSLESS_EFFORT = 100

        /** Bytes per pixel decoded pages hold at most: RGBA, its fewest channels and what decodes back, or RGBA and PNG's filtered rows. */
        const val BYTES_PER_PIXEL = 16

        /** Color spaces of ICC profiles ([iccSpace]). */
        const val ICC_GRAY = "GRAY"
        const val ICC_RGB = "RGB "

        /** The color space an ICC profile's header names, as `RGB `, `GRAY`, `CMYK`. */
        fun iccSpace(icc: ByteArray): String = if (icc.size < 20) "" else String(icc, 16, 4, Charsets.ISO_8859_1)

        /** True for a page, by its first bytes, in a format few reader apps open: one [compatible] makes anew. */
        fun needsCompatible(head: ByteArray): Boolean = ImageKind.sniff(head) in FEW_OPEN

        private val FEW_OPEN = setOf(ImageKind.JXL, ImageKind.TIFF, ImageKind.AVIF, ImageKind.HEIF, ImageKind.JP2)

        /** True when any pixel of RGBA [rgba] (8 bits) is not opaque. */
        fun hasAlpha(rgba: Pixels): Boolean {
            require(rgba.channels == 4 && rgba.bits == 8)
            val d = rgba.data
            var i = 3
            while (i < d.size) {
                if (d[i] != (-1).toByte()) return true
                i += 4
            }
            return false
        }

        /**
         * RGBA [rgba] in the fewest channels that hold it: gray when every pixel is and
         * [allowGray] lets it, alpha only when any is not opaque.
         */
        fun reduced(rgba: Pixels, allowGray: Boolean = true): Pixels {
            require(rgba.channels == 4 && rgba.bits == 8)
            val d = rgba.data
            var gray = allowGray
            var alpha = false
            var i = 0
            while (i < d.size && (gray || !alpha)) {
                if (d[i] != d[i + 1] || d[i] != d[i + 2]) gray = false
                if (d[i + 3] != (-1).toByte()) alpha = true
                i += 4
            }
            val channels = (if (gray) 1 else 3) + (if (alpha) 1 else 0)
            if (channels == 4) return rgba
            val out = ByteArray(rgba.width * rgba.height * channels)
            var o = 0
            i = 0
            while (i < d.size) {
                out[o++] = d[i]
                if (!gray) {
                    out[o++] = d[i + 1]
                    out[o++] = d[i + 2]
                }
                if (alpha) out[o++] = d[i + 3]
                i += 4
            }
            return Pixels(rgba.width, rgba.height, channels, 8, out)
        }
    }
}
