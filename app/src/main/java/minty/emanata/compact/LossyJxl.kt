package minty.emanata.compact

import android.graphics.Bitmap

/** Pages with new pixels, as upscaled ones, kept as lossy JPEG XL. */
class LossyJxl(private val jxl: JxlCodec) {
    /**
     * [page], ARGB_8888 taken as opaque and in sRGB, as JPEG XL at [quality] ([QUALITIES]) and
     * [effort] (1-9): one gray channel with [gray], where its red, green and blue are the same,
     * else color. Only once the file decodes back whole at the page's size; null when not, or
     * when the page is recycled or of another kind, or libjxl is missing.
     */
    fun encode(page: Bitmap, gray: Boolean, quality: Int = QUALITY, effort: Int = EFFORT): ByteArray? {
        if (!jxl.available || page.isRecycled || page.config != Bitmap.Config.ARGB_8888 || quality !in QUALITIES || effort !in 1..9) return null
        val made = jxl.encodeLossy(page, gray, quality, effort, TIER) ?: return null
        return made.takeIf { jxl.difference(it, page) != null }
    }

    companion object {
        /** libjxl's qualities that are lossy: 100 is lossless. */
        val QUALITIES = 1..99

        /** A butteraugli distance of 1, where libjxl puts the first visible differences. */
        const val QUALITY = 90

        const val EFFORT = 7

        /**
         * libjxl's faster-decoding tier: none, as tier 1 decodes a lossy page only about 8 %
         * faster for 4 % more size, and tier 2 turns off its edge-preserving filter.
         */
        const val TIER = 0
    }
}
