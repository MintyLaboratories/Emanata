package minty.emanata.testing

import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Minimal ICC v2 display profiles made in tests. */
object IccProfiles {
    /** Adobe RGB (1998): its primaries adapted to D50, gamma 2.2 (563/256). */
    fun adobeRgb(): ByteArray = matrix(
        doubleArrayOf(0.60974, 0.31111, 0.01947), doubleArrayOf(0.20528, 0.62567, 0.06087), doubleArrayOf(0.14919, 0.06322, 0.74457), curve(563)
    )

    /** [adobeRgb] as ICC v4 of a length no multiple of 4, against that version: sound in structure, but Android does not apply it. */
    fun unapplied(): ByteArray = adobeRgb().let { it.copyOf(it.size + 2) }.also { ByteBuffer.wrap(it).putInt(0, it.size).put(8, 4) }

    /** sRGB: its primaries adapted to D50, its curve as a table, or as a [formula]. */
    fun srgb(formula: Boolean = false): ByteArray = matrix(
        doubleArrayOf(0.43607, 0.22249, 0.01392), doubleArrayOf(0.38515, 0.71687, 0.09708), doubleArrayOf(0.14307, 0.06061, 0.71410),
        if (formula) srgbFormula() else srgbTable()
    )

    private fun srgbTable(): ByteArray = curve(*IntArray(1024) { i ->
        val v = i / 1023.0
        ((if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)) * 65535).roundToInt()
    })

    /** A `para` tag of kind 3: gamma, a, b, c and d. */
    private fun srgbFormula(): ByteArray = ByteBuffer.allocate(32).put("para".toByteArray()).putInt(0).putShort(3).putShort(0)
        .apply { doubleArrayOf(2.4, 1 / 1.055, 0.055 / 1.055, 1 / 12.92, 0.04045).forEach { putInt((it * 65536).roundToInt()) } }.array()

    /** Gray samples of gamma [gamma] / 256. */
    fun gray(gamma: Int): ByteArray = profile("GRAY", listOf("wtpt" to D50, "kTRC" to curve(gamma)))

    /** Gray samples of a curve given as a table of [values], evenly spaced, of 65535. */
    fun grayTable(values: IntArray): ByteArray = profile("GRAY", listOf("wtpt" to D50, "kTRC" to curve(*values)))

    /** Gray as scanners and image editors tag it for print: dots grow by 20% of a page in the midtones. */
    fun dotGain(): ByteArray = grayTable(IntArray(256) { i ->
        val ink = 1 - i / 255.0
        ((1 - ink - 0.8 * ink * (1 - ink)) * 65535).roundToInt()
    })

    /** sRGB's primaries under a gamma of 1.8 stored as a table. */
    fun rgbTable(): ByteArray = matrix(
        doubleArrayOf(0.43607, 0.22249, 0.01392), doubleArrayOf(0.38515, 0.71687, 0.09708), doubleArrayOf(0.14307, 0.06061, 0.71410),
        curve(*IntArray(1024) { (Math.pow(it / 1023.0, 1.8) * 65535).roundToInt() })
    )

    /** Gray samples of sRGB's curve. */
    fun srgbGray(): ByteArray = profile("GRAY", listOf("wtpt" to D50, "kTRC" to srgbTable()))

    /** A profile of [space] samples through a table (`A2B0`) no decoder here reads. */
    fun table(space: String): ByteArray = profile(space, listOf("wtpt" to D50, "A2B0" to ByteArray(64)))

    /** A profile of [space] samples through [tables] (their tags and data), giving colors in [pcs]. */
    fun tables(space: String, pcs: String, vararg tables: Pair<String, ByteArray>, kind: String = "prtr"): ByteArray =
        profile(space, listOf("wtpt" to D50) + tables, pcs, kind)

    /**
     * An `mft1` table, or `mft2` with [wide], from [inputs] samples: straight curves, or [curve] for
     * each input, around a grid of two points along each, whose three values (0..1) [at] gives by the
     * inputs there (0 or 1).
     */
    fun lut(inputs: Int, wide: Boolean, curve: (Double) -> Double = { it }, at: (IntArray) -> DoubleArray): ByteArray {
        val bytes = if (wide) 2 else 1
        val entries = if (wide) 1024 else 256
        val corners = 1 shl inputs
        val out = ByteBuffer.allocate(((if (wide) 52 else 48) + bytes * (entries * (inputs + 3) + 3 * corners) + 3) / 4 * 4)
        out.put((if (wide) "mft2" else "mft1").toByteArray()).putInt(0).put(inputs.toByte()).put(3).put(2).put(0)
        for (i in 0 until 9) out.putInt(if (i % 4 == 0) 0x10000 else 0)
        if (wide) out.putShort(entries.toShort()).putShort(entries.toShort())
        fun value(v: Double) {
            if (wide) out.putShort((v * 65535).roundToInt().toShort()) else out.put((v * 255).roundToInt().toByte())
        }
        repeat(inputs) { for (i in 0 until entries) value(curve(i / (entries - 1.0))) }
        for (c in 0 until corners) at(corner(c, inputs)).forEach(::value)
        repeat(3) { for (i in 0 until entries) value(i / (entries - 1.0)) }
        return out.array()
    }

    /** An `mAB ` table of [inputs] samples: gamma 2 curves, the grid [lut] has, curves of no change, [matrix] and a formula of no change. */
    fun mab(inputs: Int, matrix: DoubleArray, at: (IntArray) -> DoubleArray): ByteArray {
        val straight = "curv".toByteArray() + ByteArray(8)
        val square = "curv".toByteArray() + ByteArray(4) + byteArrayOf(0, 0, 0, 1, 2, 0, 0, 0)
        val formula = "para".toByteArray() + ByteArray(8) + byteArrayOf(0, 1, 0, 0)
        val corners = 1 shl inputs
        val grid = ByteBuffer.allocate(20 + 6 * corners + 6 * corners % 4)
        for (i in 0 until inputs) grid.put(i, 2)
        grid.put(16, 2)
        for (c in 0 until corners) at(corner(c, inputs)).forEachIndexed { i, v -> grid.putShort(20 + 6 * c + 2 * i, (v * 65535).roundToInt().toShort()) }
        val b = 32
        val matrixAt = b + 3 * formula.size
        val m = matrixAt + 48
        val gridAt = m + 3 * straight.size
        val a = gridAt + grid.capacity()
        val out = ByteBuffer.allocate(a + inputs * square.size)
        out.put("mAB ".toByteArray()).putInt(0).put(inputs.toByte()).put(3).putShort(0).putInt(b).putInt(matrixAt).putInt(m).putInt(gridAt).putInt(a)
        repeat(3) { out.put(formula) }
        for (v in matrix) out.putInt((v * 65536).roundToInt())
        repeat(3) { out.put(straight) }
        out.put(grid.array())
        repeat(inputs) { out.put(square) }
        return out.array()
    }

    /** The place of grid point [c] along each of [inputs], the last fastest. */
    private fun corner(c: Int, inputs: Int) = IntArray(inputs) { c shr (inputs - 1 - it) and 1 }

    private fun matrix(red: DoubleArray, green: DoubleArray, blue: DoubleArray, curve: ByteArray): ByteArray =
        profile("RGB ", listOf("wtpt" to D50, "rXYZ" to xyz(red), "gXYZ" to xyz(green), "bXYZ" to xyz(blue), "rTRC" to curve, "gTRC" to curve, "bTRC" to curve))

    private val D50 = "XYZ ".toByteArray() + ByteArray(4) + ByteBuffer.allocate(12).putInt(0xF6D6).putInt(0x10000).putInt(0xD32D).array()

    private fun xyz(v: DoubleArray): ByteArray =
        "XYZ ".toByteArray() + ByteArray(4) + ByteBuffer.allocate(12).apply { v.forEach { putInt((it * 65536).roundToInt()) } }.array()

    /** A `curv` tag: one value is a gamma in 1/256, more a table. */
    private fun curve(vararg values: Int): ByteArray {
        val size = 12 + 2 * values.size
        return ByteBuffer.allocate((size + 3) / 4 * 4).put("curv".toByteArray()).putInt(0).putInt(values.size).apply { values.forEach { putShort(it.toShort()) } }.array()
    }

    private fun profile(space: String, tags: List<Pair<String, ByteArray>>, pcs: String = "XYZ ", kind: String = "mntr"): ByteArray {
        val table = 4 + 12 * tags.size
        val size = 128 + table + tags.sumOf { it.second.size }
        val out = ByteBuffer.allocate(size)
        out.putInt(size).putInt(0).putInt(0x02100000).put(kind.toByteArray()).put(space.toByteArray()).put(pcs.toByteArray())
        out.position(36)
        out.put("acsp".toByteArray())
        out.position(68)
        out.put(D50, 8, 12)
        out.position(128)
        out.putInt(tags.size)
        var at = 128 + table
        for ((name, data) in tags) {
            out.put(name.toByteArray()).putInt(at).putInt(data.size)
            at += data.size
        }
        for ((_, data) in tags) out.put(data)
        return out.array()
    }
}
