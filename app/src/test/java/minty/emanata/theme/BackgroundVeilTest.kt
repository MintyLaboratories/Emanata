package minty.emanata.theme

import android.app.Application
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

/** Text over a background image keeps the theme's contrast, whatever the image and its opacity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundVeilTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val opacities = listOf(1, 12, 25, 40, 60, 80, 100)

    /** Colors an image may show: the extremes and a spread of others. */
    private val pixels = Random(7).let { r ->
        listOf(Color.BLACK, Color.WHITE, Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA, Color.GRAY) +
            List(120) { r.nextInt() or (0xFF shl 24) }
    }

    /** Checks each of [texts] on [surface] over every pixel, and returns the surface's alpha. */
    private fun check(name: String, surface: Int, base: Int, texts: List<Int>, opacity: Int, floor: Int): Int {
        val alpha = BackgroundVeil.alpha(surface, base, texts, opacity, floor)
        assertTrue(alpha in floor..255)
        for (text in texts) {
            // A preset's own pair below 4.5:1 (Infinity's, as upstream made it) is at least not made worse.
            val wanted = minOf(ThemeDerivation.TEXT, Oklab.contrast(text, surface))
            for (pixel in pixels) {
                val shown = BackgroundVeil.over(surface, BackgroundVeil.over(pixel, base, BackgroundVeil.imageAlpha(opacity)), alpha)
                val contrast = Oklab.contrast(text, shown)
                assertTrue("$name at $opacity %: $contrast < $wanted over ${ThemeJson.hex(pixel)}", contrast >= wanted)
            }
        }
        return alpha
    }

    @Test
    fun everyThemeStaysReadableAtEveryOpacity() {
        for (preset in ThemePresets.all(context)) for (dark in listOf(false, true)) for (black in listOf(false, true)) {
            if (black && !dark) continue
            val c = ThemeDerivation.derive(preset).of(dark)
            val base = if (black) Color.BLACK else c.getValue(ThemeRole.SURFACE)
            val card = if (black) 0xFF0E0F13.toInt() else c.getValue(ThemeRole.SURFACE_LOW)
            val texts = listOf(ThemeRole.ON_SURFACE, ThemeRole.ON_SURFACE_VARIANT).map(c::getValue)
            for (opacity in opacities) {
                val name = "${preset.id} ${if (black) "black" else if (dark) "dark" else "light"}"
                check("$name card", card, base, texts, opacity, BackgroundVeil.CARD_MIN)
                check("$name veil", base, base, texts + c.getValue(ThemeRole.PRIMARY), opacity, 0)
            }
        }
    }

    @Test
    fun surfacesCloseAsTheImageGrowsStronger() {
        val c = ThemeResources.shipped(context).light
        val surface = c.getValue(ThemeRole.SURFACE)
        val alphas = listOf(0, 10, 25, 50, 75, 100).map { BackgroundVeil.alpha(surface, surface, listOf(c.getValue(ThemeRole.ON_SURFACE_VARIANT)), it) }
        assertEquals(alphas.sorted(), alphas)
        assertEquals(0, alphas.first())
        assertTrue(alphas.last() in 128..254)
    }

    @Test
    fun aMidToneBetweenTheExtremesNeedsAnOpaqueSurface() {
        // Gray on gray: both extremes stand off it, the tones between do not; the surface itself does not either.
        assertEquals(255, BackgroundVeil.alpha(Color.GRAY, Color.GRAY, listOf(Color.GRAY), 100))
        // 4.5:1 on black and more on white, yet not on every gray between.
        val text = 0xFF767676.toInt()
        val alpha = BackgroundVeil.alpha(Color.WHITE, Color.WHITE, listOf(text), 100)
        assertTrue("$alpha", alpha > 250)
    }

    @Test
    fun opacityBecomesTheImagesAlpha() {
        assertEquals(listOf(0, 0, 64, 255, 255), listOf(-5, 0, 25, 100, 140).map(BackgroundVeil::imageAlpha))
    }
}
