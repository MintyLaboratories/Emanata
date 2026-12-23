package minty.emanata.theme

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.random.Random

/** Presets derived from their key colors stay readable in light and dark; Infinity stays the app's own colors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeDerivationTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** The pairs of [colors] below their required contrast, as "mode: role on role = ratio". */
    private fun shortfalls(name: String, colors: ThemeColors): List<String> = listOf(false, true).flatMap { dark ->
        val c = colors.of(dark)
        val mode = if (dark) "dark" else "light"
        fun check(pairs: List<Pair<ThemeRole, ThemeRole>>, min: Double) = pairs.mapNotNull { (fg, bg) ->
            val ratio = Oklab.contrast(c.getValue(fg), c.getValue(bg))
            if (ratio + 1e-9 < min) "$name $mode: ${fg.res} on ${bg.res} = ${"%.2f".format(Locale.ROOT, ratio)}" else null
        }
        check(ThemeDerivation.TEXT_PAIRS, ThemeDerivation.TEXT) + check(ThemeDerivation.UI_PAIRS, ThemeDerivation.UI)
    }

    /** The lowest contrast of each pair list per mode, for the record. */
    private fun lowest(colors: ThemeColors, dark: Boolean): String {
        val c = colors.of(dark)
        fun min(pairs: List<Pair<ThemeRole, ThemeRole>>) = pairs.minOf { (fg, bg) -> Oklab.contrast(c.getValue(fg), c.getValue(bg)) }
        return "text %.2f, ui %.2f".format(Locale.ROOT, min(ThemeDerivation.TEXT_PAIRS), min(ThemeDerivation.UI_PAIRS))
    }

    @Test
    fun everyHandmadePresetIsReadableInBothModes() {
        val presets = ThemePresets.handmade()
        assertEquals(listOf("strawberry", "emanata", "newsprint", "ink", "pumpkin", "anaglyph"), presets.map { it.id })
        val found = presets.flatMap { shortfalls(it.id, ThemeDerivation.derive(it)) }
        for (p in presets) {
            val colors = ThemeDerivation.derive(p)
            println("CONTRAST ${p.id}: light ${lowest(colors, false)}; dark ${lowest(colors, true)}")
        }
        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun everyRoleIsDerivedOpaqueAndModesDiffer() {
        for (p in ThemePresets.handmade()) {
            val colors = ThemeDerivation.derive(p)
            for (dark in listOf(false, true)) {
                assertEquals(p.id, ThemeRole.entries.toSet(), colors.of(dark).keys)
                assertTrue(p.id, colors.of(dark).values.all { it ushr 24 == 0xFF })
            }
            // Light surfaces are light, dark ones dark; the reader's accent is the same in both.
            assertTrue(p.id, Oklab.lch(colors.light.getValue(ThemeRole.SURFACE)).l > 0.85)
            assertTrue(p.id, Oklab.lch(colors.dark.getValue(ThemeRole.SURFACE)).l < 0.3)
            assertEquals(colors.light.getValue(ThemeRole.READER_ACCENT), colors.dark.getValue(ThemeRole.READER_ACCENT))
        }
    }

    @Test
    fun containersStepAwayFromTheBackgroundInOrder() {
        for (p in ThemePresets.handmade()) {
            val colors = ThemeDerivation.derive(p)
            val steps = listOf(ThemeRole.SURFACE_LOW, ThemeRole.SURFACE_CONTAINER, ThemeRole.SURFACE_HIGH, ThemeRole.SURFACE_HIGHEST)
            val light = steps.map { Oklab.lch(colors.light.getValue(it)).l }
            val dark = steps.map { Oklab.lch(colors.dark.getValue(it)).l }
            assertEquals(p.id, light.sortedDescending(), light)
            assertEquals(p.id, dark.sorted(), dark)
        }
    }

    @Test
    fun infinityIsTheAppsOwnColorsExactly() {
        val infinity = ThemePresets.infinity(context)
        assertEquals(ThemeResources.shipped(context), ThemeDerivation.derive(infinity))
        // Its keys come from the same resources.
        assertEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY), infinity.palette(false)[ThemeKey.PRIMARY])
    }

    @Test
    fun infinityKeepsUpstreamsLowContrastPairsAsTheyAre() {
        // Upstream's light secondary and tertiary carry white text below 4.5:1, its amber tertiary and red error are faint as text on light containers, and its teal secondary (the archive icon) on the highest container; Infinity keeps them (F1023).
        val found = shortfalls("infinity", ThemeResources.shipped(context))
        println("CONTRAST infinity: light ${lowest(ThemeResources.shipped(context), false)}; dark ${lowest(ThemeResources.shipped(context), true)}")
        found.forEach { println("CONTRAST $it") }
        assertEquals(INFINITY_SHORTFALLS, found.map { it.substringBefore(" =") }.toSet())
    }

    @Test
    fun aCopyOfInfinityLooksTheSameUntilAKeyChanges() {
        val copy = ThemePresets.infinity(context).copy(id = "c", builtIn = false)
        assertEquals(ThemeResources.shipped(context), ThemeDerivation.derive(copy))
        val pink = 0xFFDB2777.toInt()
        val edited = copy.with(dark = false, ThemeKey.PRIMARY, pink)
        val colors = ThemeDerivation.derive(edited)
        assertNotEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY), colors.light.getValue(ThemeRole.PRIMARY))
        // The primary's roles are derived now, the others still Infinity's own.
        val backs = listOf(ThemeRole.BACKGROUND, ThemeRole.SURFACE, ThemeRole.SURFACE_HIGH, ThemeRole.SURFACE_HIGHEST).map { colors.light.getValue(it) }.distinct()
        assertEquals(ThemeDerivation.pair(pink, backs, ThemeDerivation.TEXT).first, colors.light.getValue(ThemeRole.PRIMARY))
        assertEquals(ThemeResources.shipped(context).light.getValue(ThemeRole.SECONDARY), colors.light.getValue(ThemeRole.SECONDARY))
        assertEquals(ThemeResources.shipped(context).dark.getValue(ThemeRole.SURFACE), colors.dark.getValue(ThemeRole.SURFACE))
        assertTrue(shortfalls("edited", colors).none { "md_primary" in it || "md_on_primary" in it })
    }

    @Test
    fun aCopyOfInfinityWithItsNeutralChangedIsReadable() {
        val copy = ThemePresets.infinity(context).copy(id = "c", builtIn = false)
        // Light grays and tints, some at the lightness floor (L 0.80); dark ones, some at the ceiling (L 0.35).
        val light = listOf(0xC0C0C8, 0xD8D0C0, 0xBDBDBD, 0xC4BFB0, 0xFFFFFF, 0xF0E8FF)
        val dark = listOf(0x505060, 0x3A3A3A, 0x404850, 0x000000, 0x202830)
        val both = light.flatMap { l -> dark.map { d -> copy.with(dark = false, ThemeKey.NEUTRAL, l).with(dark = true, ThemeKey.NEUTRAL, d) } }
        assertEquals(emptyList<String>(), both.flatMap { shortfalls("light and dark", ThemeDerivation.derive(it)) })
        // Nothing of Infinity's is kept by hand then.
        assertTrue(both.all { it.light!!.fixed.isEmpty() && it.dark!!.fixed.isEmpty() })
    }

    @Test
    fun aNeutralChangedInOneModeLeavesTheOtherAsItWas() {
        val copy = ThemePresets.infinity(context).copy(id = "c", builtIn = false)
        val shipped = ThemeResources.shipped(context)
        val light = ThemeDerivation.derive(copy.with(dark = false, ThemeKey.NEUTRAL, 0xF0E8FF))
        assertEquals(shipped.dark, light.dark)
        assertNotEquals(shipped.light.getValue(ThemeRole.SURFACE), light.light.getValue(ThemeRole.SURFACE))
        assertTrue(shortfalls("light", light).none { "light light" in it })
        // The reader's accent alone is shared: dark mode's.
        val dark = ThemeDerivation.derive(copy.with(dark = true, ThemeKey.NEUTRAL, 0x202830))
        assertEquals(shipped.light - ThemeRole.READER_ACCENT, dark.light - ThemeRole.READER_ACCENT)
        assertTrue(shortfalls("dark", dark).none { "dark dark" in it })
    }

    @Test
    fun aThemeWithOneModeGetsTheOtherByInversionAndStaysReadable() {
        for (p in ThemePresets.handmade()) {
            val lightOnly = p.copy(dark = null, builtIn = false)
            val darkOnly = p.copy(light = null, builtIn = false)
            assertEquals(emptyList<String>(), shortfalls(p.id + " light only", ThemeDerivation.derive(lightOnly)))
            assertEquals(emptyList<String>(), shortfalls(p.id + " dark only", ThemeDerivation.derive(darkOnly)))
            val made = lightOnly.palette(dark = true)
            assertTrue(p.id, Oklab.lch(made[ThemeKey.NEUTRAL]).l < 0.2)
            // Accents come out light on dark: lighter than the light mode's.
            assertTrue(p.id, Oklab.lch(made[ThemeKey.PRIMARY]).l > Oklab.lch(p.palette(false)[ThemeKey.PRIMARY]).l)
        }
    }

    @Test
    fun anyKeyColorsGiveReadableThemes() {
        val random = Random(7)
        repeat(60) { i ->
            fun color() = (0xFF shl 24) or random.nextInt(0x1000000)
            val keys = ThemeKey.entries.associateWith { color() }
            val preset = ThemePreset("r$i", "", ThemePalette(keys), ThemePalette(ThemeKey.entries.associateWith { color() }))
            assertEquals(emptyList<String>(), shortfalls("random $i", ThemeDerivation.derive(preset)))
        }
    }

    @Test
    fun changingAKeyDropsItsOwnFixedRolesAndTheNeutralAll() {
        val keys = ThemePresets.handmade().first().palette(false).keys
        val fixed = mapOf(ThemeRole.PRIMARY to 1, ThemeRole.ON_PRIMARY to 2, ThemeRole.SECONDARY to 3)
        val p = ThemePalette(keys, fixed).with(ThemeKey.PRIMARY, 0x123456)
        assertEquals(mapOf(ThemeRole.SECONDARY to 3), p.fixed)
        assertEquals(0xFF123456.toInt(), p[ThemeKey.PRIMARY])
        assertEquals(emptyMap<ThemeRole, Int>(), ThemePalette(keys, fixed + (ThemeRole.BACKGROUND to 4)).with(ThemeKey.NEUTRAL, 0x123456).fixed)
    }

    @Test
    fun oklabRoundTripsSrgb() {
        val random = Random(3)
        repeat(500) {
            val color = (0xFF shl 24) or random.nextInt(0x1000000)
            val back = Oklab.of(Oklab.lch(color))
            for (shift in listOf(16, 8, 0)) assertTrue(Integer.toHexString(color), kotlin.math.abs((color shr shift and 0xFF) - (back shr shift and 0xFF)) <= 1)
        }
        assertEquals(21.0, Oklab.contrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 1e-9)
    }

    @Test
    fun apartMovesTheLeastThatReaches() {
        val surface = 0xFFFBFAFF.toInt()
        val amber = 0xFFFCD34D.toInt()
        val moved = Oklab.apart(amber, surface, 3.0)
        assertTrue(Oklab.contrast(moved, surface) >= 3.0)
        // Barely past 3: a slightly lighter color falls short.
        assertTrue(Oklab.contrast(Oklab.withL(moved, Oklab.lch(moved).l + 0.01), surface) < 3.0)
        // Hue kept within a few degrees.
        assertEquals(Oklab.lch(amber).h, Oklab.lch(moved).h, 6.0)
    }

    private companion object {
        val INFINITY_SHORTFALLS = setOf(
            "infinity light: md_on_secondary on md_secondary",
            "infinity light: md_on_tertiary on md_tertiary",
            "infinity light: status_on_read on status_read",
            "infinity light: md_tertiary on md_surface",
            "infinity light: md_tertiary on md_surface_container_high",
            "infinity light: md_tertiary on md_surface_container_highest",
            "infinity light: md_error on md_surface_container_high",
            "infinity light: md_error on md_surface_container_highest",
            "infinity light: md_secondary on md_surface_container_highest",
            "infinity light: icon_archive on md_surface_container_highest",
        )
    }
}
