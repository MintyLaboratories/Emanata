package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ColorSpace
import minty.emanata.testing.IccProfiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * What the platform's decoder does with PNGs that have a color profile, and that [PngColors] says it:
 * whole pages of random samples, against the pixel it gives for each sample.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PngColorsTest {
    private val random = Random(7)

    private fun raw(b: Bitmap) = ByteArray(b.byteCount).also { b.copyPixelsToBuffer(ByteBuffer.wrap(it)) }

    /** A page of [W] x [H] random samples of one channel, and the samples. */
    private fun page(depth: Int, color: Int, extra: List<Pair<String, ByteArray>>): Pair<ByteArray, IntArray> {
        val samples = IntArray(W * H) { random.nextInt(1 shl depth) }
        val line = 1 + (W * depth + 7) / 8
        val rows = ByteArray(line * H)
        for (i in samples.indices) {
            val bit = i % W * depth
            val at = i / W * line + 1 + bit / 8
            rows[at] = (rows[at].toInt() or (samples[i] shl (8 - depth - bit % 8))).toByte()
        }
        return TestImages.pngOf(W, H, depth, color, rows, extra) to samples
    }

    /** Asserts that the page's pixels are the platform's by [PngColors], and gives those colors. */
    private fun same(name: String, depth: Int, color: Int, extra: List<Pair<String, ByteArray>>): PngColors {
        val (png, samples) = page(depth, color, extra)
        val want = Decoders.decode(png, Target.NATIVE)
        val colors = PngColors.of(png)!!
        val pixels = colors.pixels!!
        assertEquals(name, 4 shl depth, pixels.size)
        assertArrayEquals(name, raw(want), ByteArray(4 * W * H) { pixels[4 * samples[it / 4] + it % 4] })
        assertEquals(name, want.colorSpace, colors.space)
        return colors
    }

    /** The largest change the pixels of 8-bit gray have from their samples. */
    private fun change(colors: PngColors) = (0 until 1024).filter { it % 4 != 3 }.maxOf { kotlin.math.abs((colors.pixels!![it].toInt() and 0xFF) - it / 4) }

    @Test
    fun grayPagesOfAnyProfileAreAsThePlatformsAtEveryDepth() {
        val profiles = mapOf(
            "gamma 2.2" to IccProfiles.gray(563), "gamma 1.8" to IccProfiles.gray(461), "linear" to IccProfiles.gray(256),
            "dot gain" to IccProfiles.dotGain(), "sRGB gray" to IccProfiles.srgbGray(),
            "for RGB" to IccProfiles.srgb(), "a table" to IccProfiles.table("GRAY"), "garbage" to ByteArray(200) { it.toByte() }
        )
        for ((name, profile) in profiles) {
            for (depth in listOf(1, 2, 4, 8)) {
                same("$name, $depth bits", depth, 0, listOf(TestImages.iccp(profile)))
                same("$name, $depth bits, a color key", depth, 0, listOf(TestImages.iccp(profile), "tRNS" to byteArrayOf(0, 1)))
            }
        }
    }

    @Test
    fun palettesAreToo() {
        for (depth in listOf(1, 2, 4, 8)) {
            // One entry fewer than there are values.
            val plte = "PLTE" to ByteArray(3 * ((1 shl depth) - if (depth > 1) 1 else 0)).also { random.nextBytes(it) }
            val alphas = "tRNS" to ByteArray(1) { 90 }
            for (profile in listOf(IccProfiles.srgb(), IccProfiles.adobeRgb(), IccProfiles.rgbTable(), IccProfiles.gray(563))) {
                same("$depth bits", depth, 3, listOf(TestImages.iccp(profile), plte))
                same("$depth bits, alpha", depth, 3, listOf(TestImages.iccp(profile), plte, alphas))
            }
        }
    }

    /** A gamma or sRGB's curve leaves the samples and goes into the color space; another table converts them, to Display P3. */
    @Test
    fun whatThePlatformDoesWithGray() {
        fun gray(profile: ByteArray) = same("", 8, 0, listOf(TestImages.iccp(profile)))
        fun curve(colors: PngColors) = (colors.space as ColorSpace.Rgb).transferParameters!!.g
        val gamma = gray(IccProfiles.gray(563))
        assertEquals(0, change(gamma))
        assertEquals(563 / 256.0, curve(gamma), 1e-3)
        val srgb = gray(IccProfiles.srgbGray())
        assertEquals(0, change(srgb))
        assertEquals(2.4, curve(srgb), 1e-3)
        val dots = gray(IccProfiles.dotGain())
        assertTrue("${change(dots)}", change(dots) > 5)
        assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), dots.space)
        // No profile at all.
        val none = gray(ByteArray(200))
        assertEquals(0, change(none))
        assertEquals(ColorSpace.get(ColorSpace.Named.SRGB), none.space)
    }

    /** Every one of 262144 colors comes out as stored where the 4352 asked for do. */
    @Test
    fun colorPagesAreTakenOnlyAsStored() {
        val rows = ByteArray(512 * (1 + 3 * 512))
        for (i in 0 until 512 * 512) {
            val at = i / 512 + 1 + 3 * i
            rows[at] = ((i shr 12) * 4 + random.nextInt(4)).toByte()
            rows[at + 1] = ((i shr 6 and 63) * 4 + random.nextInt(4)).toByte()
            rows[at + 2] = ((i and 63) * 4 + random.nextInt(4)).toByte()
        }
        val plain = raw(Decoders.decode(TestImages.pngOf(512, 512, 8, 2, rows), Target.NATIVE))
        fun changed(png: ByteArray) = !raw(Decoders.decode(png, Target.NATIVE)).contentEquals(plain)
        fun page(profile: ByteArray) = TestImages.pngOf(512, 512, 8, 2, rows, listOf(TestImages.iccp(profile)))
        for (profile in listOf(IccProfiles.srgb(), IccProfiles.srgb(formula = true), IccProfiles.adobeRgb(), IccProfiles.gray(563), IccProfiles.unapplied())) {
            val png = page(profile)
            assertFalse(changed(png))
            val colors = PngColors.of(png)
            assertNotNull(colors)
            assertNull(colors!!.pixels)
            assertEquals(Decoders.decode(png, Target.NATIVE).colorSpace, colors.space)
        }
        val converted = page(IccProfiles.rgbTable())
        assertTrue(changed(converted))
        assertNull(PngColors.of(converted))
    }

    @Test
    fun pagesOfTheSameProfileAskOnce() {
        fun gray(profile: ByteArray, depth: Int = 8) = page(depth, 0, listOf(TestImages.iccp(profile))).first
        PngColors.last = null
        val first = PngColors.of(gray(IccProfiles.dotGain()))
        assertSame(first, PngColors.of(gray(IccProfiles.dotGain())))
        // Another profile, another depth, or the same profile in RGB.
        same("gamma", 8, 0, listOf(TestImages.iccp(IccProfiles.gray(563))))
        same("4 bits", 4, 0, listOf(TestImages.iccp(IccProfiles.gray(563))))
        val rgb = TestImages.pngOf(2, 1, 8, 2, ByteArray(7), listOf(TestImages.iccp(IccProfiles.rgbTable())))
        assertNull(PngColors.of(rgb))
        // A refusal is kept too.
        val kept = PngColors.last
        assertNull(PngColors.of(rgb))
        assertSame(kept, PngColors.last)
        // Not of a palette.
        same("palette", 1, 3, listOf(TestImages.iccp(IccProfiles.srgb()), "PLTE" to byteArrayOf(1, 2, 3, 4, 5, 6)))
        assertSame(kept, PngColors.last)
    }

    private companion object {
        const val W = 203
        const val H = 61
    }
}
