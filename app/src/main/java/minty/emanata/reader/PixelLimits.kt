package minty.emanata.reader

/**
 * The most pixels an image may have to be decoded, by its header, so that a small file saying it is
 * huge is refused first. Both are above any page or scan. AVIF and JPEG XL have lower limits of their own
 * ([Avif.MAX_PIXELS], [Decoders.MAX_JXL_PIXELS]).
 */
object PixelLimits {
    /** An image decoded a few rows at a time and sampled down on the way: an A0 sheet at 600 dpi is 558 megapixels. */
    const val BY_ROWS = 1_000_000_000L

    /** An image its decoder holds whole, however small it comes out: a 200-megapixel photo. At 4 bytes a pixel that is 840 MB. */
    const val WHOLE = 210_000_000L

    /**
     * True when an image of [kind] starting with [head] decodes a few rows at a time, or by resolution
     * levels: a JPEG 2000, TIFF (the JPEGs in one are asked about alone), BMP, sequential JPEG or PNG
     * that is not interlaced.
     */
    fun byRows(kind: ImageKind?, head: ByteArray): Boolean = when (kind) {
        ImageKind.JPEG -> ImageHeaders.jpegByRows(head)
        ImageKind.PNG -> !ImageHeaders.pngInterlaced(head)
        ImageKind.TIFF, ImageKind.JP2, ImageKind.BMP -> true
        else -> false
    }

    /** True when a [w] x [h] image of [kind] may be decoded; [head], its first bytes, is asked for only where they decide. */
    fun allows(kind: ImageKind?, w: Int, h: Int, head: () -> ByteArray): Boolean {
        val pixels = w.toLong() * h
        return pixels <= WHOLE || pixels <= BY_ROWS && byRows(kind, head())
    }

    /** Throws a [DecodeException] that says so for a [w] x [h] image of [kind] that is too large ([allows]). */
    fun check(kind: ImageKind?, w: Int, h: Int, head: () -> ByteArray) {
        if (!allows(kind, w, h, head)) throw tooLarge(kind, w, h)
    }

    internal fun tooLarge(kind: ImageKind?, w: Int, h: Int) = DecodeException(
        "${kind?.name ?: "This"} image is too large ($w x $h)", why = DecodeException.Why.TOO_LARGE, facts = listOf(w, h)
    )
}
