package minty.emanata.ai

/**
 * What the light de-JPEG filter ([DeJpeg]) needs of a JPEG's header: the luma quantization
 * table ([luma], 64 steps in natural order: row by row, vertical frequency first), the number of
 * [components] (1: gray, 3: YCbCr), and whether its chroma is stored at less than full
 * resolution ([subsampled]). [width] x [height] is the image as stored.
 */
class JpegTables(val luma: FloatArray, val components: Int, val subsampled: Boolean, val width: Int, val height: Int) {
    companion object {
        /** Where the n-th step of a table, as a file stores it (zigzag), goes in natural order. */
        val ZIGZAG = intArrayOf(
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5,
            12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
            58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63
        )

        /**
         * The tables of the JPEG in [bytes], read from its markers up to its first scan; null for
         * anything else: no JPEG, lossless or hierarchical coding, other than 8-bit samples,
         * CMYK, RGB stored as such (Adobe transform 0), or a table missing.
         */
        fun parse(bytes: ByteArray): JpegTables? {
            if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return null
            val tables = arrayOfNulls<FloatArray>(4)
            var adobeTransform = -1
            // The frame header's start and end; tables may still follow it before the first scan.
            var frame: IntArray? = null
            var i = 2
            while (i < bytes.size) {
                if (u8(bytes, i) != 0xFF) return null
                while (i < bytes.size && u8(bytes, i) == 0xFF) i++
                if (i >= bytes.size) return null
                val marker = u8(bytes, i++)
                if (marker == 0x01 || marker in 0xD0..0xD7) continue
                if (marker == 0xD9) return null
                if (marker == 0xDA) return frame?.let { frameOf(bytes, it[0], it[1], tables, adobeTransform) }
                if (i + 2 > bytes.size) return null
                val length = u16(bytes, i)
                if (length < 2 || i + length > bytes.size) return null
                val start = i + 2
                val end = i + length
                when (marker) {
                    0xDB -> if (!readTables(bytes, start, end, tables)) return null
                    0xEE -> if (end - start >= 12 && String(bytes, start, 5, Charsets.US_ASCII) == "Adobe") adobeTransform = u8(bytes, start + 11)
                    0xC0, 0xC1, 0xC2, 0xC9, 0xCA -> if (frame == null) frame = intArrayOf(start, end) else return null
                    0xC3, 0xC5, 0xC6, 0xC7, 0xCB, 0xCD, 0xCE, 0xCF -> return null
                }
                i = end
            }
            return null
        }

        /** Reads the tables of a DQT segment into [tables] by their slot; false when it is malformed. */
        private fun readTables(bytes: ByteArray, start: Int, end: Int, tables: Array<FloatArray?>): Boolean {
            var p = start
            while (p < end) {
                val pq = u8(bytes, p) shr 4
                val tq = u8(bytes, p) and 0x0F
                p++
                if (tq > 3 || pq > 1) return false
                val size = if (pq == 0) 64 else 128
                if (p + size > end) return false
                val q = FloatArray(64)
                for (k in 0 until 64) q[ZIGZAG[k]] = (if (pq == 0) u8(bytes, p + k) else u16(bytes, p + 2 * k)).toFloat()
                if (q.any { it <= 0f }) return false
                tables[tq] = q
                p += size
            }
            return true
        }

        /** The tables of the frame header (SOF) from [start] to [end], given the [tables] defined before the first scan. */
        private fun frameOf(bytes: ByteArray, start: Int, end: Int, tables: Array<FloatArray?>, adobeTransform: Int): JpegTables? {
            if (end - start < 6 || u8(bytes, start) != 8) return null
            val height = u16(bytes, start + 1)
            val width = u16(bytes, start + 3)
            val n = u8(bytes, start + 5)
            if (n != 1 && n != 3) return null
            if (n == 3 && adobeTransform == 0) return null
            if (end - start < 6 + 3 * n) return null
            val sampling = IntArray(n) { u8(bytes, start + 7 + 3 * it) }
            val luma = tables[u8(bytes, start + 8) and 0x03] ?: return null
            val subsampled = n == 3 && (1 until n).any { sampling[it] != sampling[0] }
            return JpegTables(luma.copyOf(), n, subsampled, width, height)
        }

        private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

        private fun u16(b: ByteArray, i: Int): Int = (u8(b, i) shl 8) or u8(b, i + 1)
    }
}
