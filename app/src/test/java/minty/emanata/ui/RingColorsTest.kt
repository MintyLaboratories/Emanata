package minty.emanata.ui

import android.app.Application
import android.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.R as M
import minty.emanata.R
import minty.emanata.theme.Oklab
import minty.emanata.theme.ThemeDerivation
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeResources
import minty.emanata.theme.ThemeRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The view ring's icons and words are readable in every built-in theme, dark and light, and in pure black. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RingColorsTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val roles = mapOf(
        androidx.appcompat.R.attr.colorPrimary to ThemeRole.PRIMARY,
        M.attr.colorOnPrimary to ThemeRole.ON_PRIMARY,
        M.attr.colorPrimaryContainer to ThemeRole.PRIMARY_CONTAINER,
        M.attr.colorOnPrimaryContainer to ThemeRole.ON_PRIMARY_CONTAINER,
        M.attr.colorSecondaryContainer to ThemeRole.SECONDARY_CONTAINER,
        M.attr.colorOnSecondaryContainer to ThemeRole.ON_SECONDARY_CONTAINER,
        M.attr.colorSurfaceContainerHigh to ThemeRole.SURFACE_HIGH,
        M.attr.colorSurfaceContainerHighest to ThemeRole.SURFACE_HIGHEST,
        M.attr.colorOnSurface to ThemeRole.ON_SURFACE,
        M.attr.colorOnSurfaceVariant to ThemeRole.ON_SURFACE_VARIANT
    )

    /** The ring's colors in every built-in theme and mode, and in pure black with each theme's other colors. */
    private fun everywhere(): Map<String, RingColors> = ThemePresets.all(context).flatMap { preset ->
        val colors = ThemeDerivation.derive(preset)
        val black = ContextThemeWrapper(ThemeResources.inMode(context, dark = true), R.style.Theme_Emanata).apply { theme.applyStyle(R.style.ThemeOverlay_Emanata_PureBlack, true) }
        val surfaces = setOf(M.attr.colorSurfaceContainerHigh, M.attr.colorSurfaceContainerHighest)
        fun of(dark: Boolean) = { attr: Int -> roles[attr]?.let { colors.of(dark).getValue(it) } ?: BLACK }
        listOf(
            "${preset.id} light" to RingColors(of(false)),
            "${preset.id} dark" to RingColors(of(true)),
            "${preset.id} black" to RingColors { if (it in surfaces) black.obtainStyledAttributes(intArrayOf(it)).use { a -> a.getColor(0, 0) } else of(true)(it) }
        )
    }.toMap()

    @Test
    fun iconsAndWordsAreReadableInEveryTheme() {
        val all = everywhere()
        assertEquals(ThemePresets.ORDER.size * 3, all.size)
        for ((theme, c) in all) {
            fun check(what: String, on: Int, back: Int) = assertTrue("$theme: $what ${Oklab.contrast(on, back)}", Oklab.contrast(on, back) >= RingColors.READABLE)
            for (n in 3..6) for (i in 0 until n) c.section(i / (n - 1f)).let { check("section $i of $n", it.on, it.fill) }
            check("lit", c.lit.on, c.lit.fill)
            val hints = mapOf("lit" to c.litHint, "gray" to c.grayHint, "done first" to c.doneHint(0f), "done middle" to c.doneHint(0.5f), "done last" to c.doneHint(1f))
            for ((name, h) in hints) {
                check("$name hint's name", h.name, h.fill)
                check("$name hint's value", h.now, h.fill)
                check("$name hint's next value", h.next, h.fill)
                if (name != "gray") check("$name hint's icon", h.disc.on, h.disc.fill)
            }
        }
    }

    @Test
    fun aSectionAtItsEndIsGrayAndTheLitOneStandsOut() {
        for ((theme, c) in everywhere()) {
            val fills = List(5) { c.section(it / 4f).fill }
            assertTrue(theme, c.gray.fill !in fills)
            assertTrue(theme, c.lit.fill !in fills)
            // Faint, as disabled buttons are, yet to be seen.
            val faint = Oklab.contrast(c.gray.on, c.gray.fill)
            assertTrue("$theme $faint", faint in 1.5..RingColors.READABLE)
        }
    }

    @Test
    fun theAppsOwnThemeKeepsItsRolesWhereTheyAreReadable() {
        val shipped = ThemeResources.shipped(context)
        for (dark in listOf(false, true)) {
            val roleOf = shipped.of(dark)
            val c = RingColors { attr -> roles[attr]?.let(roleOf::getValue) ?: BLACK }
            assertEquals(roleOf.getValue(ThemeRole.PRIMARY_CONTAINER), c.section(0f).fill)
            assertEquals(roleOf.getValue(ThemeRole.ON_PRIMARY_CONTAINER), c.section(0f).on)
            assertEquals(roleOf.getValue(ThemeRole.SECONDARY_CONTAINER), c.section(1f).fill)
            assertEquals(roleOf.getValue(ThemeRole.ON_SECONDARY_CONTAINER), c.section(1f).on)
            assertEquals(roleOf.getValue(ThemeRole.PRIMARY), c.litHint.fill)
            assertEquals(roleOf.getValue(ThemeRole.ON_PRIMARY), c.litHint.next)
        }
    }

    private companion object {
        const val BLACK = 0xFF shl 24
    }
}
