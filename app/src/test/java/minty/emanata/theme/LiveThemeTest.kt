package minty.emanata.theme

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.util.TypedValue
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.ui.AboutActivity
import minty.emanata.ui.SettingsActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A preset's colors laid over the app's resources, in light and dark, applied without restarting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveThemeTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        LiveTheme.resetForTest()
    }

    @After
    fun tearDown() = LiveTheme.resetForTest()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun color(activity: Activity, attr: Int): Int {
        val value = TypedValue()
        assertTrue(activity.theme.resolveAttribute(attr, value, true))
        return value.data
    }

    private val primary = androidx.appcompat.R.attr.colorPrimary

    private fun choose(id: String) {
        Prefs(context).themePreset = id
        LiveTheme.reload(context)
    }

    @Test
    fun aChosenPresetColorsNewActivitiesInLightAndDark() {
        val strawberry = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.STRAWBERRY)!!)
        val before = color(Robolectric.buildActivity(AboutActivity::class.java).setup().get(), primary)
        choose(ThemePresets.STRAWBERRY)
        val light = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        assertNotEquals(before, color(light, primary))
        assertEquals(strawberry.light.getValue(ThemeRole.PRIMARY), color(light, primary))
        assertEquals(strawberry.light.getValue(ThemeRole.FOLDER), color(light, R.attr.colorIconFolder))
        RuntimeEnvironment.setQualifiers("+night")
        val dark = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        assertEquals(strawberry.dark.getValue(ThemeRole.PRIMARY), color(dark, primary))
        assertEquals(strawberry.dark.getValue(ThemeRole.SURFACE), color(dark, com.google.android.material.R.attr.colorSurface))
    }

    @Test
    fun theShownActivityIsMadeAgainWithTheNewColorsAndKeepsItsState() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val old = controller.get()
        choose(ThemePresets.PUMPKIN)
        idle()
        val now = controller.get()
        assertTrue(old !== now)
        val pumpkin = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.PUMPKIN)!!)
        assertEquals(pumpkin.light.getValue(ThemeRole.PRIMARY), color(now, primary))
    }
}
