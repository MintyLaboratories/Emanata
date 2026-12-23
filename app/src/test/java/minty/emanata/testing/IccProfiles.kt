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

    /** Gray samples of sRGB's curve. */
    fun srgbGray(): ByteArray = profile("GRAY", listOf("wtpt" to D50, "kTRC" to srgbTable()))

    /** A profile of [space] samples through a table (`A2B0`) no decoder here reads. */
    fun table(space: String): ByteArray = profile(space, listOf("wtpt" to D50, "A2B0" to ByteArray(64)))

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

    private fun profile(space: String, tags: List<Pair<String, ByteArray>>): ByteArray {
        val table = 4 + 12 * tags.size
        val size = 128 + table + tags.sumOf { it.second.size }
        val out = ByteBuffer.allocate(size)
        out.putInt(size).putInt(0).putInt(0x02100000).put("mntr".toByteArray()).put(space.toByteArray()).put("XYZ ".toByteArray())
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
