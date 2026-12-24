package minty.emanata.reader

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.annotation.VisibleForTesting
import com.gemalto.jp2.JP2Decoder
import java.util.concurrent.Semaphore

/**
 * JPEG 2000 pages (JP2 and JPX files, bare codestreams) through OpenJPEG as JP2ForAndroid
 * bundles it. The library decodes into a Java `int[]` it then copies into the bitmap, so a
 * decode holds its pixels twice, once on the Java heap. Past the cap or [heapPixels], it
 * skips the image's finest resolution levels: OpenJPEG's own power-of-two reduction, which
 * also skips their decoding work. Quick previews and covers take the coarsest level that
 * still covers them ([preview], [coverLevels]). Zoom detail reads rectangles ([regions]), each
 * decoding only the code-blocks under it. OpenJPEG leaves samples in the file's ICC profile,
 * and CIELab ones, as they are; every bitmap given out is made sRGB after ([IccProfile], [IccTable]).
 * The library gets no image whose components it would read past ([Jp2Fit]).
 */
object Jp2 {
    /**
     * What a codestream's main header says: the image size, the most resolutions a decode can
     * skip ([levels]: the fewest wavelet levels of any component, or fewer where colors of less
     * detail would then start between two of their samples), whether any component uses
     * the irreversible 9/7 wavelet (the COD or COC transform byte 0), which is always [lossy],
     * else the reversible 5/3 one, the fewest bits per sample of any component or palette channel
     * ([depth]), the most of any component ([deepest]), and whether the image starts at the
     * reference grid's origin ([atOrigin]: SIZ's XOsiz and YOsiz 0), where decode areas are in
     * the image's own pixels.
     * [icc] is the ICC profile the file around it gives the colors in, as stored (empty when cut
     * short or over [IccProfile.MAX_BYTES]); null without one. [space] is the color space it names
     * by number instead ([CMYK], [CIELAB]), 0 without one, with CIELab's [ranges] where the file
     * gives them. [bits] are those of each component shown; [plain] when none is signed or of
     * another resolution, and no palette gives the colors. [fit] says how the library can take it,
     * null when it cannot, and [handed] makes the file it gets of the image's own.
     */
    class Header internal constructor(
        val width: Int,
        val height: Int,
        val levels: Int,
        val lossy: Boolean,
        val depth: Int,
        val deepest: Int = depth,
        val atOrigin: Boolean = true,
        val icc: ByteArray? = null,
        grayOnly: Boolean = false,
        val space: Int = 0,
        ranges: LongArray? = null,
        val bits: List<Int> = emptyList(),
        plain: Boolean = false,
        internal val fit: Jp2Fit? = null,
        internal val handed: (ByteArray) -> ByteArray = { it }
    ) {
        /** False when the library would read its components wrongly: it is not decoded. */
        val fits: Boolean get() = fit != null

        /** True when it shows without its transparency, which is of another resolution than its colors. */
        val opaqued: Boolean get() = fit?.kept != null

        /** [icc] where it can be used; null without one, or for one damaged, too large or not of the image's kind of samples (gray for a color image, or CMYK or Lab: [table]). */
        val profile: IccProfile? by lazy { icc?.let(IccProfile::of)?.takeIf { grayOnly || !it.gray } }

        /** True when the library gives a color image as gray, its first component alone: the first three differ in depth, and are not [CMYK], which it converts before. */
        private val grayed: Boolean get() = space != CMYK && bits.size >= 3 && (bits[0] != bits[1] || bits[1] != bits[2])

        /** How CMYK or Lab samples become sRGB: by [icc], or as [CIELAB] says; null for other samples, or where that cannot be used. */
        val table: IccTable? by lazy {
            if (!plain || bits.size < 3 || grayed) null
            else if (space == CIELAB) IccTable.cielab(ranges, bits[0])
            else icc?.let(IccTable::of)?.takeIf { !it.cmyk || bits.size >= 4 }
        }

        /** True when the file says what its colors are in a way that cannot be used, so they show as they are stored, or they are [grayed]. */
        val colorsUnknown: Boolean get() = grayed || (icc != null || space == CIELAB) && profile == null && table == null
    }

    /**
     * Decodes [bytes] skipping its [reduce] finest resolution levels, only the `[left, top,
     * right, bottom]` [area] of it when given; null when OpenJPEG cannot. With `raw`, not
     * premultiplied: the fourth sample is no alpha, and the others stay whatever it is. Tests stand
     * in for it: OpenJPEG does not load on the JVM.
     */
    @VisibleForTesting
    internal var openJpeg: (bytes: ByteArray, reduce: Int, area: IntArray?, raw: Boolean) -> Bitmap? = { bytes, reduce, area, raw ->
        JP2Decoder(bytes).setSkipResolutions(reduce)
            .apply { if (raw) disableBitmapPremultiplication() }
            .apply { if (area != null) setDecodingArea(Rect(area[0], area[1], area[2], area[3])) }
            .decode()
    }

    /** Whether OpenJPEG loads on this device. */
    val loads: Boolean by lazy {
        try {
            System.loadLibrary("openjpeg")
            true
        } catch (e: LinkageError) {
            false
        }
    }

    /** Most pixels one decode holds on the Java heap: a quarter of the heap, at 4 bytes each. */
    @VisibleForTesting
    internal var heapPixels: () -> Long = { Runtime.getRuntime().maxMemory() / 16 }

    /** Decodes running at once, bounding the heap their pixel arrays take. */
    private val gate = Semaphore(2)

    /**
     * [bytes] decoded whole, skipping as few resolution levels as brings it within
     * [capPixels] and [heapPixels], as far as its levels allow. Throws [DecodeException]
     * when it does not decode, still exceeds [heapPixels] at its smallest, has components the
     * library would read past ([Header.fits]), or one under 8 bits per sample: the library's
     * JNI then returns an uninitialized image and crashes the app. With a [coverW] x [coverH]
     * cover box ([Target.coverWidth]), it skips at least the levels [coverLevels] allows, calling [coverSkips] first when
     * that is more than the cap alone would and a [preview] can be made. In sRGB, or with
     * [asStored] in the image's own profile ([Header.profile]); CMYK and Lab in sRGB always.
     */
    fun decode(bytes: ByteArray, capPixels: Long, coverW: Int = 0, coverH: Int = 0, asStored: Boolean = false, coverSkips: () -> Unit = {}): Bitmap {
        val header = decodable(bytes)
        val heap = heapPixels()
        val capped = reduceFor(header.width, header.height, minOf(capPixels, heap))
        val reduce = maxOf(capped, coverLevels(header.width, header.height, coverW, coverH)).coerceAtMost(header.levels)
        val w = reduced(header.width, reduce)
        val h = reduced(header.height, reduce)
        if (w.toLong() * h > heap) throw tooLarge(header)
        if (reduce > capped && previewLevel(header, Previews.sizeOf(header.width, header.height)) != null) coverSkips()
        val decoded = whole(bytes, reduce, header)
        return if (asStored && header.table == null) decoded else shown(decoded, header)
    }

    /** [decoded], samples of the image of [header], in sRGB. */
    private fun shown(decoded: Bitmap, header: Header): Bitmap = header.table?.toSrgb(decoded) ?: header.profile?.toSrgb(decoded) ?: decoded

    /**
     * The preview ([Previews.TARGET]) of [bytes], made from its coarsest resolution level that
     * still covers it ([levelsCovering]), more levels skipped past [heapPixels]: OpenJPEG then
     * skips the finer levels' code-blocks and wavelet steps, so a 2000 x 3000 page decodes in
     * a fraction of the time of a whole decode. The level is resampled as [window] places it
     * on the image. Null, with nothing decoded, when the image has too few levels for that to
     * be quick ([previewLevel]). Throws [DecodeException] as [decode] does; a cut file does not
     * decode (OpenJPEG's strict mode, its default, refuses a codestream that ends early).
     */
    fun preview(bytes: ByteArray): Bitmap? {
        val header = decodable(bytes)
        val size = Previews.sizeOf(header.width, header.height)
        var reduce = previewLevel(header, size) ?: return null
        val heap = heapPixels()
        while (reduce < header.levels && header.pixelsAt(reduce) > heap) reduce++
        if (header.pixelsAt(reduce) > heap) throw tooLarge(header)
        val level = shown(whole(bytes, reduce, header), header)
        if (level.width == header.width && level.height == header.height && size[0] == header.width && size[1] == header.height) return level
        try {
            return Previews.make(level, size, if (header.atOrigin) window(header.width, header.height, level.width, level.height) else null)
        } finally {
            level.recycle()
        }
    }

    /**
     * Levels a [size] preview of the image of [header] skips: the most that still cover it, as
     * far as the image has them; null when what is left is neither small (at most
     * [MAX_PREVIEW_RATIO] times the preview's pixels) nor a small part of the image
     * ([QUICK_LEVELS] skipped): decoding it would hold up the page.
     */
    private fun previewLevel(header: Header, size: IntArray): Int? {
        val reduce = levelsCovering(header.width, header.height, size[0], size[1]).coerceAtMost(header.levels)
        return reduce.takeIf { it >= QUICK_LEVELS || header.pixelsAt(it) <= MAX_PREVIEW_RATIO * size[0] * size[1] }
    }

    /** Pixels the image holds with [reduce] levels skipped. */
    private fun Header.pixelsAt(reduce: Int): Long = reduced(width, reduce).toLong() * reduced(height, reduce)

    /** Pixels a preview is decoded from, times its own, that are always few enough. */
    private const val MAX_PREVIEW_RATIO = 16L

    /** Levels skipped that make a preview quick whatever is left, as of a tall strip: 3 leave 1/64 of the image's pixels. */
    private const val QUICK_LEVELS = 3

    /** The header of [bytes], which [decode] and [preview] go on with; throws [DecodeException] when it does not read, has a component under 8 bits or ones the library cannot take ([Header.fits]), or is past [PixelLimits]. */
    private fun decodable(bytes: ByteArray): Header {
        val header = header(bytes) ?: throw DecodeException("Not a valid JP2 image", why = DecodeException.Why.NOT_VALID)
        if (header.depth < 8) throw DecodeException("JP2 images under 8 bits per sample are not supported", why = DecodeException.Why.UNSUPPORTED)
        if (!header.fits) throw DecodeException("JP2 components of these resolutions are not supported", why = DecodeException.Why.UNSUPPORTED)
        PixelLimits.check(ImageKind.JP2, header.width, header.height) { bytes }
        return header
    }

    private fun tooLarge(header: Header) = PixelLimits.tooLarge(ImageKind.JP2, header.width, header.height)

    /** [bytes], an image of [header], decoded whole with [reduce] levels skipped, within the decode [gate]. */
    private fun whole(bytes: ByteArray, reduce: Int, header: Header): Bitmap {
        gate.acquireUninterruptibly()
        try {
            return openJpeg(header.handed(bytes), reduce, null, header.table != null) ?: throw DecodeException("Could not decode this JP2 image")
        } finally {
            gate.release()
        }
    }

    /**
     * Most levels a [w] x [h] image can skip and still cover a [boxW] x [boxH] box on both
     * sides ([reduced]: an image off the grid's origin may come a pixel short); 0 when it
     * does not cover it at full size.
     */
    internal fun levelsCovering(w: Int, h: Int, boxW: Int, boxH: Int): Int {
        var k = 0
        while (k < 30 && reduced(w, k + 1) >= maxOf(boxW, 1) && reduced(h, k + 1) >= maxOf(boxH, 1)) k++
        return k
    }

    /**
     * Where a [w] x [h] image lies on a [levelW] x [levelH] bitmap of one of its reduced
     * levels, in that bitmap's pixels; null when no level is that size. A level's sample n
     * sits on the image's pixel `n * 2^k`, not at the middle of the `2^k` pixels it stands
     * for, so the image starts `(2^k - 1) / 2` image pixels, `(2^k - 1) / 2^(k+1)` level
     * pixels, into the level: resampling the level as if it were a box average would move
     * the image that much right and down (3.5 pixels of the page at 3 levels).
     */
    internal fun window(w: Int, h: Int, levelW: Int, levelH: Int): Resampler.Window? {
        val k = (0..30).firstOrNull { reduced(w, it) == levelW && reduced(h, it) == levelH } ?: return null
        val step = (1L shl k).toDouble()
        val start = (step - 1) / (2 * step)
        return Resampler.Window(start, start, w / step, h / step)
    }

    /**
     * Levels a cover of a [w] x [h] image may skip to fill a [boxW] x [boxH] box: the most
     * that still cover it ([levelsCovering]); 0 without a box, or for an image wide enough
     * to be a wraparound ([Wraparound.isCandidate]), kept whole for its barcode and front.
     */
    internal fun coverLevels(w: Int, h: Int, boxW: Int, boxH: Int): Int =
        if (boxW <= 0 || boxH <= 0 || Wraparound.isCandidate(w, h)) 0 else levelsCovering(w, h, boxW, boxH)

    /** File extensions of JPEG 2000 images. */
    val EXTENSIONS = setOf("jp2", "j2k", "jpx")

    /**
     * A [RegionReader] over [bytes], a JPEG 2000 image [w] x [h]; null when its header does
     * not read whole, says another size, puts the image off the grid's origin, gives it fewer
     * samples than its size, or has components or too many pixels that [decode] refuses.
     */
    fun regions(bytes: ByteArray, w: Int, h: Int): RegionReader? {
        val header = header(bytes) ?: return null
        if (header.width != w || header.height != h || !header.atOrigin || header.depth < 8) return null
        val fit = header.fit?.takeIf { it.everyPixel } ?: return null
        if (!PixelLimits.allows(ImageKind.JP2, w, h) { bytes }) return null
        return Regions(header.handed(bytes), header, fit)
    }

    /**
     * Rectangles of [bytes], each decoded alone: sampled down by skipping as many resolution
     * levels as the sample's power of two, fewer where the image has fewer levels or the
     * rectangle would shrink under a pixel, more where it would exceed [heapPixels]: the
     * bitmap then differs from the size the sample asks ([RegionRead.local] scales by its size).
     * Where colors have less detail, less than two samples more are decoded left of and above the
     * rectangle, for it to start at one of theirs ([Jp2Fit]), and cut off after.
     */
    private class Regions(private val bytes: ByteArray, private val header: Header, private val fit: Jp2Fit) : RegionReader {
        override val width: Int get() = header.width
        override val height: Int get() = header.height

        override fun read(left: Int, top: Int, right: Int, bottom: Int, sample: Int): Bitmap {
            val w = right - left
            val h = bottom - top
            val most = minOf(header.levels, 31 - Integer.numberOfLeadingZeros(minOf(w, h)))
            var reduce = Integer.numberOfTrailingZeros(sample).coerceAtMost(most)
            val heap = heapPixels()
            fun startX(r: Int) = fit.startX(left, r)
            fun startY(r: Int) = fit.startY(top, r)
            fun pixels(r: Int) = reduced(right - startX(r), r).toLong() * reduced(bottom - startY(r), r)
            while (reduce < most && pixels(reduce) > heap) reduce++
            if (pixels(reduce) > heap) throw tooLarge(header)
            val x = startX(reduce)
            val y = startY(reduce)
            gate.acquireUninterruptibly()
            val part = try {
                openJpeg(bytes, reduce, intArrayOf(x, y, right, bottom), header.table != null) ?: throw DecodeException("Could not decode part of this JP2 image")
            } catch (e: LinkageError) {
                throw DecodeException("No JP2 decoder on this device", e)
            } finally {
                gate.release()
            }
            return shown(if (x == left && y == top) part else within(part, reduced(left, reduce) - reduced(x, reduce), reduced(top, reduce) - reduced(y, reduce)), header)
        }

        /** [part] without its [left] first columns and [top] first rows; recycles it. */
        private fun within(part: Bitmap, left: Int, top: Int): Bitmap {
            if (left == 0 && top == 0) return part
            try {
                if (part.width <= left || part.height <= top) throw DecodeException("Could not decode part of this JP2 image")
                return Bitmap.createBitmap(part, left, top, part.width - left, part.height - top)
            } finally {
                part.recycle()
            }
        }

        override fun close() = Unit
    }

    /** Levels to skip so a [w] x [h] image holds at most [capPixels]: the power of two of [Decoders.capSample]. */
    internal fun reduceFor(w: Int, h: Int, capPixels: Long): Int = Integer.numberOfTrailingZeros(Decoders.capSample(w, h, capPixels))

    /** A [side] long at full resolution, with [reduce] levels skipped, as OpenJPEG rounds it. */
    internal fun reduced(side: Int, reduce: Int): Int = ((side.toLong() + (1L shl reduce) - 1) shr reduce).toInt()

    /**
     * `[width, height]` from the image header box of a JP2 or JPX file, else from the
     * codestream's SIZ marker; null when [bytes] end before either.
     */
    fun size(bytes: ByteArray): IntArray? {
        val layout = layout(bytes) ?: return null
        return (layout.ihdr ?: layout.codestream.takeIf { it >= 0 }?.let { siz(bytes, it) })?.takeIf { it[0] > 0 && it[1] > 0 }
    }

    /** The main header of the codestream in [bytes]; null when not found whole. */
    fun header(bytes: ByteArray): Header? {
        val layout = layout(bytes) ?: return null
        val start = layout.codestream.takeIf { it >= 0 } ?: return null
        val size = siz(bytes, start) ?: return null
        if (size[0] <= 0 || size[1] <= 0) return null
        var components = 0
        var depths = emptyList<Byte>()
        var steps = emptyList<Jp2Fit.Step>()
        var levels = -1
        var lossy = false
        var at = start + 2
        while (at + 4 <= bytes.size) {
            if (bytes[at] != 0xFF.toByte()) return null
            val marker = bytes[at + 1].toInt() and 0xFF
            if (marker == SOT || marker == EOC) break
            val length = be16(bytes, at + 2)
            if (length < 2 || at + 2 + length > bytes.size) return null
            when (marker) {
                SIZ -> {
                    if (components > 0) return null
                    components = be16(bytes, at + 38)
                    // Ssiz per component: bit depth less one in its low 7 bits, the high bit for signed.
                    if (components == 0 || at + 40 + 3 * components > at + 2 + length) return null
                    depths = (0 until components).map { bytes[at + 40 + 3 * it] }
                    // Then how far apart its samples are, across and down.
                    steps = (0 until components).map { Jp2Fit.Step(bytes[at + 41 + 3 * it].toInt() and 0xFF, bytes[at + 42 + 3 * it].toInt() and 0xFF) }
                }
                COD, COC -> {
                    // COC names its component in one byte, two past 256 components.
                    val spcod = if (marker == COD) at + 9 else at + 5 + (if (components < 257) 1 else 2)
                    if (spcod + 5 > at + 2 + length) return null
                    val level = bytes[spcod].toInt() and 0xFF
                    levels = if (levels < 0) level else minOf(levels, level)
                    if (bytes[spcod + 4].toInt() == 0) lossy = true
                }
            }
            at += 2 + length
        }
        if (levels < 0 || components == 0) return null
        val offX = be32(bytes, start + 16)
        val offY = be32(bytes, start + 20)
        val boxes = layout.boxes
        val palette = boxes?.palette == true
        val fit = fit(layout, steps)
            // Even when no level is skipped, the image has to start at a sample of its colors.
            ?.also { levels = minOf(levels, it.levelsFrom(offX, offY)) }?.takeIf { levels >= 0 }
        val kept = fit?.kept ?: steps.indices.toList()
        val bits = depths.map { (it.toInt() and 0x7F) + 1 }
        val shown = kept.map { bits[it] }
        return Header(
            size[0], size[1], levels.coerceAtLeast(0), lossy, minOf(bits.min(), boxes?.paletteBits ?: Int.MAX_VALUE), bits.max(), offX == 0L && offY == 0L, boxes?.icc,
            grayOnly = components <= 2 && !palette, space = boxes?.space ?: 0, ranges = boxes?.ranges, bits = shown,
            plain = kept.all { depths[it] >= 0 && steps[it] == steps[kept[0]] } && !palette, fit = fit,
            handed = if (fit?.kept == null) { file -> file } else { file ->
                Jp2Fit.refit(file, start until layout.end, size[0], size[1], depths, kept, boxes?.parts.orEmpty())
            }
        )
    }

    /** How the library can take components of [steps] in a file of [layout]; null also where its boxes might read otherwise there than here. */
    private fun fit(layout: Layout, steps: List<Jp2Fit.Step>): Jp2Fit? {
        val even = steps.all { it == steps[0] }
        // A second header or a palette outside it: the library may take colors from there.
        if (layout.strays.any { it == "jp2h" || it == "pclr" } || !even && layout.strays.isNotEmpty()) return null
        val boxes = layout.boxes ?: return Jp2Fit.of(steps, 0, null, threeColors = true)
        if (!even && (boxes.palette || boxes.parts == null)) return null
        return Jp2Fit.of(steps, boxes.space, boxes.channels, boxes.threeColors)
    }

    private const val SIZ = 0x51
    private const val COD = 0x52
    private const val COC = 0x53
    private const val SOT = 0x90
    private const val EOC = 0xD9

    /**
     * What a file's JP2 header box holds: the size its image header box gives, if seen, the
     * ICC profile of the color specification box that counts ([Header.icc]) or the color
     * [space] it names, with CIELab's [ranges], and whether a [palette] gives the colors, with the
     * fewest bits of any of its channels ([paletteBits]). [channels] are its channel definitions,
     * empty when broken, null without them; [parts] where its boxes but those lie, null when they
     * do not read to its end.
     */
    private class Boxes(
        val ihdr: IntArray?, val icc: ByteArray?, val space: Int, val ranges: LongArray?, val palette: Boolean, val paletteBits: Int?,
        val channels: List<Jp2Fit.Channel>?, val parts: List<IntRange>?
    ) {
        /** False for a color space of four colors, or a profile not known to be of up to three. */
        val threeColors: Boolean get() = space != CMYK && space != YCCK && (icc == null || icc.size >= 20 && String(icc, 16, 4, Charsets.ISO_8859_1) in THREE_COLORS)
    }

    /**
     * Where a file's parts lie: its header's [boxes], if seen, and where its codestream starts
     * (-1 when past [bytes]) and ends. [strays] are the types of header boxes outside the header
     * before the codestream, and of a header after the first: the library takes some of those too.
     */
    private class Layout(val boxes: Boxes?, val codestream: Int, val end: Int, val strays: Set<String> = emptySet()) {
        val ihdr: IntArray? get() = boxes?.ihdr
    }

    /** The header boxes OpenJPEG reads outside the header too. */
    private val HEADER_BOXES = setOf("ihdr", "colr", "bpcc", "pclr", "cmap", "cdef")

    /** The [Layout] of a bare codestream or of a JP2 or JPX file's top-level boxes; null for other bytes or broken boxes. */
    private fun layout(bytes: ByteArray): Layout? {
        if (ImageKind.sniff(bytes) != ImageKind.JP2) return null
        if (bytes[0] == 0xFF.toByte()) return Layout(null, 0, bytes.size)
        var boxes: Boxes? = null
        val strays = HashSet<String>()
        var at = 0L
        // Not at + 8: a box running to the end of the file ends at Long.MAX_VALUE.
        while (at <= bytes.size - 8) {
            val box = box(bytes, at) ?: return null
            when (box.type) {
                "jp2h" -> if (boxes == null) boxes = boxesIn(bytes, box.content, box.end) else strays += box.type
                "jp2c" -> return Layout(boxes, box.content.toInt(), minOf(box.end, bytes.size.toLong()).toInt(), strays)
                in HEADER_BOXES -> strays += box.type
            }
            at = box.end
        }
        return Layout(boxes, -1, bytes.size, strays)
    }

    /**
     * The [Boxes] of [bytes] from [from] to [end], as far as they read. The first color
     * specification box naming a color space or a restricted ICC profile counts, as in
     * OpenJPEG; without one, the first with any ICC profile (JPX).
     */
    private fun boxesIn(bytes: ByteArray, from: Long, end: Long): Boxes {
        var ihdr: IntArray? = null
        var method = 0
        var icc: ByteArray? = null
        var space = 0
        var ranges: LongArray? = null
        var palette = false
        var paletteBits: Int? = null
        var channels: List<Jp2Fit.Channel>? = null
        val parts = ArrayList<IntRange>()
        var at = from
        val stop = minOf(end, bytes.size.toLong())
        while (at <= stop - 8) {
            val box = box(bytes, at) ?: break
            val start = box.content
            when (box.type) {
                "ihdr" -> if (ihdr == null && start + 8 <= stop) {
                    val h = be32(bytes, start.toInt())
                    val w = be32(bytes, start.toInt() + 4)
                    if (w in 1..Int.MAX_VALUE && h in 1..Int.MAX_VALUE) ihdr = intArrayOf(w.toInt(), h.toInt())
                }
                "colr" -> if (start + COLR_HEADER <= minOf(box.end, stop)) {
                    val m = bytes[start.toInt()].toInt()
                    if (m in COLR_ENUMERATED..COLR_RESTRICTED && method !in COLR_ENUMERATED..COLR_RESTRICTED || m == COLR_ANY_ICC && method == 0) {
                        method = m
                        val data = start + COLR_HEADER
                        icc = if (m == COLR_ENUMERATED) null else iccIn(bytes, data, box.end, stop)
                        space = if (m == COLR_ENUMERATED && data + 4 <= stop) be32(bytes, data.toInt()).toInt() else 0
                        ranges = if (space == CIELAB && data + 4 != box.end) rangesIn(bytes, data + 4, box.end, stop) else null
                    }
                }
                "pclr" -> {
                    palette = true
                    // Entries in two bytes, channels in one, then each channel's depth as in SIZ.
                    val depths = start + 3
                    if (depths <= minOf(box.end, stop)) {
                        val count = bytes[start.toInt() + 2].toInt() and 0xFF
                        paletteBits = (depths until minOf(depths + count, box.end, stop)).minOfOrNull { (bytes[it.toInt()].toInt() and 0x7F) + 1 }
                    }
                }
                "cdef" -> channels = channelsIn(bytes, start, minOf(box.end, stop))
            }
            if (box.type != "cdef") parts += at.toInt() until minOf(box.end, stop).toInt()
            at = box.end
        }
        return Boxes(ihdr, icc, space, ranges, palette, paletteBits, channels, parts.takeIf { at == end && ihdr != null })
    }

    /** The channel definitions in [bytes] from [from] to [end], six bytes each after their count; empty when cut short. */
    private fun channelsIn(bytes: ByteArray, from: Long, end: Long): List<Jp2Fit.Channel> {
        if (from + 2 > end) return emptyList()
        val first = from.toInt() + 2
        val count = be16(bytes, from.toInt())
        if (first + 6L * count > end) return emptyList()
        return List(count) { Jp2Fit.Channel(be16(bytes, first + 6 * it), be16(bytes, first + 6 * it + 2), be16(bytes, first + 6 * it + 4)) }
    }

    /** CIELab's ranges and offsets in [bytes] from [from] to [end]; all 0, which none can be used of, when they are cut short or against a white other than D50. */
    private fun rangesIn(bytes: ByteArray, from: Long, end: Long, stop: Long): LongArray {
        if (end > stop || end - from != RANGES_BYTES || be32(bytes, from.toInt() + 24) != WHITE_D50) return LongArray(6)
        return LongArray(6) { be32(bytes, from.toInt() + 4 * it) }
    }

    /** The profile in [bytes] from [from] to [end]; empty when it ends past [stop] or is over [IccProfile.MAX_BYTES]. */
    private fun iccIn(bytes: ByteArray, from: Long, end: Long, stop: Long): ByteArray =
        if (end > stop || end - from > IccProfile.MAX_BYTES) ByteArray(0) else bytes.copyOfRange(from.toInt(), end.toInt())

    /** A color specification box's method, precedence and approximation, a byte each, and its methods: a color space by number, a restricted ICC profile, any ICC profile. */
    private const val COLR_HEADER = 3
    private const val COLR_ENUMERATED = 1
    private const val COLR_RESTRICTED = 2
    private const val COLR_ANY_ICC = 3

    /** The numbers of the color spaces of CMYK, which OpenJPEG makes RGB itself, and CIELab. */
    const val CMYK = 12
    const val CIELAB = 14

    /** The number of YCCK, four colors, which OpenJPEG leaves as they are; and the ICC names of color spaces of up to three. */
    private const val YCCK = 13
    private val THREE_COLORS = setOf("RGB ", "GRAY", "Lab ")

    /** Range and offset of each of L, a and b, then the white, 4 bytes each; and D50's number. */
    private const val RANGES_BYTES = 28L
    private const val WHITE_D50 = 0x00443530L

    private class Box(val type: String, val content: Long, val end: Long)

    /** The box at [at]: its type, where its content starts and where it ends (a length of 0 runs to the end of the file). */
    private fun box(bytes: ByteArray, at: Long): Box? {
        val i = at.toInt()
        var length = be32(bytes, i)
        val type = String(bytes, i + 4, 4, Charsets.ISO_8859_1)
        var header = 8
        if (length == 1L) {
            if (i + 16 > bytes.size) return Box(type, at + 16, Long.MAX_VALUE)
            length = (be32(bytes, i + 8) shl 32) or be32(bytes, i + 12)
            header = 16
        } else if (length == 0L) {
            return Box(type, at + 8, Long.MAX_VALUE)
        }
        if (length < header || length > Long.MAX_VALUE - at) return null
        return Box(type, at + header, at + length)
    }

    /** `[width, height]` from the SIZ marker that must follow the codestream's start at [start]. */
    private fun siz(bytes: ByteArray, start: Int): IntArray? {
        if (start + 24 > bytes.size) return null
        if (be16(bytes, start) != 0xFF4F || be16(bytes, start + 2) != 0xFF51) return null
        val w = be32(bytes, start + 8) - be32(bytes, start + 16)
        val h = be32(bytes, start + 12) - be32(bytes, start + 20)
        return if (w in 1..Int.MAX_VALUE && h in 1..Int.MAX_VALUE) intArrayOf(w.toInt(), h.toInt()) else null
    }

    private fun be16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun be32(b: ByteArray, at: Int): Long = (be16(b, at).toLong() shl 16) or be16(b, at + 2).toLong()
}
