package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ColorSpace
import minty.emanata.testing.IccProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** CMYK and Lab samples made sRGB through a profile's table; Android's own color spaces give what to expect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IccTableTest {

    /** The first color a table gives for each corner of its inputs: lightness by the last one, a and b by the first two; far from sRGB's edges. */
    private val corners = { p: IntArray -> doubleArrayOf(0.35 + 0.4 * (1 - p.last()), 0.45 + 0.1 * p[0], 0.45 + 0.1 * p[1]) }

    /** What [corners] says between them, by hand: it is linear in each input. */
    private fun between(p: DoubleArray) = doubleArrayOf(0.35 + 0.4 * (1 - p.last()), 0.45 + 0.1 * p[0], 0.45 + 0.1 * p[1])

    private fun srgbOf(space: ColorSpace, vararg v: Double): Int {
        val rgb = ColorSpace.connect(space, ColorSpace.get(ColorSpace.Named.SRGB)).transform(v[0].toFloat(), v[1].toFloat(), v[2].toFloat())
        return (0..2).fold(0) { c, i -> (c shl 8) or (rgb[i].coerceIn(0f, 1f) * 255).roundToInt() }
    }

    private fun labColor(l: Double, a: Double, b: Double) = srgbOf(ColorSpace.get(ColorSpace.Named.CIE_LAB), l, a, b)

    private fun assertNear(what: String, expected: Int, actual: Int, most: Int = 1) {
        val off = (0..16 step 8).maxOf { abs((expected shr it and 0xFF) - (actual shr it and 0xFF)) }
        assertTrue("$what: %06x, not %06x".format(actual and 0xFFFFFF, expected and 0xFFFFFF), off <= most)
    }

    private val inks = listOf(intArrayOf(0, 0, 0, 0), intArrayOf(255, 255, 255, 255), intArrayOf(200, 30, 90, 0), intArrayOf(7, 250, 128, 77), intArrayOf(0, 0, 0, 254))

    private fun pixel(ink: IntArray) = (ink[3] shl 24) or (ink[0] shl 16) or (ink[1] shl 8) or ink[2]

    @Test
    fun everyKindOfCmykTableGivesTheColorItSays() {
        val none = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0)
        val moved = none.copyOf().also { it[9] = 0.1 }
        for (ink in inks) {
            val p = DoubleArray(4) { ink[it] / 255.0 }
            fun check(what: String, tag: ByteArray, expected: Int) = assertNear("$what ${ink.toList()}", expected, IccTable.of(IccProfiles.tables("CMYK", "Lab ", "A2B0" to tag))!!.srgbOf(pixel(ink)))
            val lab = between(p)
            check("mft1", IccProfiles.lut(4, wide = false, at = corners), labColor(lab[0] * 100, lab[1] * 255 - 128, lab[2] * 255 - 128))
            // Lab of 16 bits in the older tables: 0xFF00 is 100, 0x8000 is 0.
            check("mft2", IccProfiles.lut(4, wide = true, at = corners), labColor(lab[0] * 65535 / 652.8, lab[1] * 65535 / 256 - 128, lab[2] * 65535 / 256 - 128))
            val curved = between(DoubleArray(4) { p[it].pow(3.0) })
            check("mft1 curved", IccProfiles.lut(4, wide = false, curve = { it.pow(3.0) }, at = corners), labColor(curved[0] * 100, curved[1] * 255 - 128, curved[2] * 255 - 128))
            val squared = between(DoubleArray(4) { p[it] * p[it] })
            check("mAB", IccProfiles.mab(4, none, corners), labColor(squared[0] * 100, squared[1] * 255 - 128, squared[2] * 255 - 128))
            check("mAB moved", IccProfiles.mab(4, moved, corners), labColor(squared[0] * 100 + 10, squared[1] * 255 - 128, squared[2] * 255 - 128))
        }
    }

    @Test
    fun inksOnWhitePaperAreTheirSrgbColors() {
        // Red light is what cyan and black let through, and so on; in XYZ, of which the most is just under 2.
        val white = doubleArrayOf(0.9642, 1.0, 0.8249)
        val red = doubleArrayOf(0.43607, 0.22249, 0.01392)
        val green = doubleArrayOf(0.38515, 0.71687, 0.09708)
        val blue = white.indices.map { white[it] - red[it] - green[it] }
        val tag = IccProfiles.lut(4, wide = true) { p ->
            DoubleArray(3) { (1 - p[3]) * (red[it] * (1 - p[0]) + green[it] * (1 - p[1]) + blue[it] * (1 - p[2])) * 32768 / 65535 }
        }
        val table = IccTable.of(IccProfiles.tables("CMYK", "XYZ ", "A2B0" to tag))!!
        assertTrue(table.cmyk)
        fun encoded(v: Double) = ((if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055) * 255).roundToInt()
        for (ink in inks) {
            val expected = (0..2).fold(0) { c, i -> (c shl 8) or encoded((255 - ink[i]) / 255.0 * (255 - ink[3]) / 255.0) }
            assertNear("${ink.toList()}", expected, table.srgbOf(pixel(ink)))
        }
        assertEquals("white paper", -1, table.srgbOf(0))
    }

    @Test
    fun labProfilesOfEveryKindShowTheLabTheyHold() {
        // Samples of 8 bits: lightness in 255ths, a and b from -128.
        val straight = { p: IntArray -> DoubleArray(3) { p[it].toDouble() } }
        for (color in listOf(0x808080, 0xC8A070, 0x40708C, 0xFF8080, 0x008080)) {
            val expected = labColor((color shr 16) * 100 / 255.0, (color shr 8 and 0xFF) - 128.0, (color and 0xFF) - 128.0)
            for ((name, tag) in listOf("mft1" to IccProfiles.lut(3, wide = false, at = straight), "mft2" to IccProfiles.lut(3, wide = true, at = straight))) {
                for (kind in listOf("spac", "abst")) {
                    val table = IccTable.of(IccProfiles.tables("Lab ", "Lab ", "A2B0" to tag, kind = kind))!!
                    assertFalse(table.cmyk)
                    assertNear("$name %06x".format(color), expected, table.srgbOf(color or (0x55 shl 24)))
                    assertEquals("alpha stays", 0x55, table.srgbOf(color or (0x55 shl 24)) ushr 24)
                }
            }
        }
    }

    @Test
    fun jpeg2000sOwnLabByItsRangesAndOffsets() {
        val plain = IccTable.cielab(null, listOf(8, 8, 8))!!
        fun value(v: Int, range: Double, offset: Double, most: Double = 255.0) = range * (v / 255.0 - offset / most)
        for (c in listOf(0x808080, 0xC89060, 0x3070A0)) {
            val v = intArrayOf(c shr 16, c shr 8 and 0xFF, c and 0xFF)
            // Unless the file says otherwise: 100, 170 about 128 and 200 about 96.
            assertNear("%06x".format(c), labColor(value(v[0], 100.0, 0.0), value(v[1], 170.0, 128.0), value(v[2], 200.0, 96.0)), plain.srgbOf(c))
            val own = IccTable.cielab(longArrayOf(100, 0, 255, 2048, 255, 2048), listOf(12, 12, 12))!!
            assertNear("%06x".format(c), labColor(value(v[0], 100.0, 0.0), value(v[1], 255.0, 2048.0, 4095.0), value(v[2], 255.0, 2048.0, 4095.0)), own.srgbOf(c))
        }
        assertNull(IccTable.cielab(LongArray(6), listOf(8, 8, 8)))
    }

    @Test
    fun theFirstTableCountsElseTheSecond() {
        fun flat(l: Double) = IccProfiles.lut(4, wide = false) { doubleArrayOf(l, 128 / 255.0, 128 / 255.0) }
        fun shown(vararg tags: Pair<String, ByteArray>) = IccTable.of(IccProfiles.tables("CMYK", "Lab ", *tags))?.srgbOf(0)
        assertNear("A2B0", labColor(80.0, 0.0, 0.0), shown("A2B1" to flat(0.2), "A2B0" to flat(0.8))!!)
        assertNear("A2B1", labColor(20.0, 0.0, 0.0), shown("A2B1" to flat(0.2))!!)
        assertNull(shown("B2A0" to flat(0.2)))
    }

    @Test
    fun damagedTablesAreRefused() {
        val good = IccProfiles.lut(4, wide = true, at = corners)
        val new = IccProfiles.mab(4, DoubleArray(12), corners)
        fun table(tag: ByteArray) = IccTable.of(IccProfiles.tables("CMYK", "Lab ", "A2B0" to tag))
        fun changed(tag: ByteArray, at: Int, vararg v: Int) = tag.copyOf().also { b -> v.forEachIndexed { i, x -> b[at + i] = x.toByte() } }
        assertNotNull(table(good))
        assertNotNull(table(new))
        val bad = listOf(
            good.copyOf(60), good.copyOf(good.size - 40), changed(good, 0, 'x'.code), changed(good, 8, 3), changed(good, 9, 4),
            // A grid of one point, of far more than there are, curves of no point.
            changed(good, 10, 1), changed(good, 10, 255), changed(good, 48, 0, 0), changed(good, 50, 0xFF, 0xFF),
            // Parts said to be nowhere, past the end, before the start; a grid of no known kind.
            changed(new, 12, 0, 0, 0, 0), changed(new, 24, 0, 0, 0, 0), changed(new, 12, 0x7F, 0xFF, 0xFF, 0xFF), changed(new, 28, 0xFF, 0xFF, 0xFF, 0xFF), new.copyOf(new.size - 8)
        )
        for ((i, tag) in bad.withIndex()) assertNull("$i", table(tag))
        // Of other samples, or giving colors no profile connects by.
        assertNull(IccTable.of(IccProfiles.tables("RGB ", "Lab ", "A2B0" to IccProfiles.lut(3, wide = true, at = corners))))
        assertNull(IccTable.of(IccProfiles.tables("CMYK", "RGB ", "A2B0" to good)))
        assertNull(IccTable.of(ByteArray(20)))
    }

    @Test
    fun aPageIsConvertedPixelByPixelWhateverItsBlack() {
        val table = IccTable.of(IccProfiles.tables("CMYK", "Lab ", "A2B0" to IccProfiles.lut(4, wide = true, at = corners)))!!
        // Over 2^19 pixels, so in more than one strip, and more colors than are kept.
        val w = 1000
        val h = 600
        val colors = IntArray(w * h) { it * -0x61c88647 }
        val page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
            setPixels(colors, 0, w, 0, 0, w, h)
        }
        val out = table.toSrgb(page)
        assertTrue(page.isRecycled)
        assertFalse(out.hasAlpha())
        val got = IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) }
        for (i in 0 until w * h step 997) assertEquals("$i", table.srgbOf(colors[i]), got[i])
        assertEquals(table.srgbOf(0), got[0])
    }
}
