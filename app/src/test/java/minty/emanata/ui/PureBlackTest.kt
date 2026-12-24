package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.util.TypedValue
import android.view.View
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.TwoStatePreference
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Pure black in dark mode: black backgrounds, surfaces on distinct near-blacks; light mode unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PureBlackTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun color(activity: Activity, attr: Int): Int {
        val value = TypedValue()
        assertTrue(activity.theme.resolveAttribute(attr, value, true))
        return value.data
    }

    private val roles = listOf(
        android.R.attr.colorBackground,
        com.google.android.material.R.attr.colorSurface,
        com.google.android.material.R.attr.colorSurfaceContainerLowest,
        com.google.android.material.R.attr.colorSurfaceContainerLow,
        com.google.android.material.R.attr.colorSurfaceContainer,
        com.google.android.material.R.attr.colorSurfaceContainerHigh,
        com.google.android.material.R.attr.colorSurfaceContainerHighest,
        R.attr.colorBar,
    )

    /** Each of [roles] in [activity], with its window's background. */
    private fun colors(activity: Activity): List<Int> =
        roles.map { color(activity, it) } + (activity.window.decorView.background as ColorDrawable).color

    private fun settings() = Robolectric.buildActivity(SettingsActivity::class.java).setup().also { idle() }

    @Test
    fun inDarkModeBackgroundsTurnBlackAndSurfacesStepUpFromIt() {
        RuntimeEnvironment.setQualifiers("+night")
        val plain = colors(settings().get())
        Prefs(context).pureBlack = true
        val black = colors(settings().get())
        // Background, surface, lowest container and window: black.
        for (i in listOf(0, 1, 2, 8)) assertEquals(i.toString(), 0xFF000000.toInt(), black[i])
        // Surface, then the low to highest containers: lifted near-blacks, each a step above the last, all darker than without the switch.
        val steps = listOf(1, 3, 4, 5, 6).map { black[it] and 0xFF }
        assertEquals(steps.sorted().distinct(), steps)
        for (i in 3..6) assertTrue(i.toString(), black[i] and 0xFF < plain[i] and 0xFF)
        // The library's top bar sits on the low container.
        assertEquals(black[3], black[7])
    }

    @Test
    fun lightModeIsUnchanged() {
        val plain = colors(settings().get())
        Prefs(context).pureBlack = true
        assertEquals(plain, colors(settings().get()))
    }

    @Test
    fun theSwitchSitsUnderThemeOffAndAppliesAtOnce() {
        RuntimeEnvironment.setQualifiers("+night")
        val controller = settings()
        val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val general = fragment.preferenceScreen.getPreference(0) as androidx.preference.PreferenceGroup
        val keys = (0 until general.preferenceCount).map { general.getPreference(it).key }
        assertEquals(keys.indexOf("pref_theme") + 1, keys.indexOf(Prefs.KEY_PURE_BLACK))
        val switch = fragment.findPreference<TwoStatePreference>(Prefs.KEY_PURE_BLACK)!!
        assertFalse(switch.isChecked)
        assertNotEquals(0xFF000000.toInt(), color(controller.get(), com.google.android.material.R.attr.colorSurface))
        val before = controller.get()
        switch.performClick()
        idle()
        assertTrue(Prefs(context).pureBlack)
        assertNotSame(before, controller.get())
        assertEquals(0xFF000000.toInt(), color(controller.get(), com.google.android.material.R.attr.colorSurface))
    }

    @Test
    fun theReaderShownAgainAfterTheChangeTakesItInPlace() {
        RuntimeEnvironment.setQualifiers("+night")
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), Fixtures.entry("p1.png", TestImages.png(40, 60)))
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)).setup()
        val reader = controller.get()
        idleUntil("the book open") { reader.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && reader.openSettled() }
        val plain = color(reader, com.google.android.material.R.attr.colorSurface)
        for (on in listOf(true, false)) {
            controller.pause()
            Prefs(context).pureBlack = on
            controller.resume()
            idle()
            assertSame(reader, controller.get())
            assertEquals(if (on) 0xFF000000.toInt() else plain, color(reader, com.google.android.material.R.attr.colorSurface))
        }
    }

    @Test
    fun anActivityShownAgainAfterTheChangeTakesIt() {
        RuntimeEnvironment.setQualifiers("+night")
        val controller = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val before = controller.get()
        controller.pause()
        Prefs(context).pureBlack = true
        controller.resume()
        idle()
        assertNotSame(before, controller.get())
        assertEquals(0xFF000000.toInt(), color(controller.get(), android.R.attr.colorBackground))
    }
}
