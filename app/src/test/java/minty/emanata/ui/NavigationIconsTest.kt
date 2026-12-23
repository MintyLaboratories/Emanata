package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Dark navigation icons on light screens alone, on Android 8.0 too, whose themes cannot ask for them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 27])
class NavigationIconsTest {

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(ApplicationProvider.getApplicationContext<Application>()).edit().clear().commit()
    }

    private fun darkIcons(screen: Class<out Activity>): Boolean {
        val window = Robolectric.buildActivity(screen).setup().get().window
        @Suppress("DEPRECATION")
        return window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR != 0
    }

    @Test
    @Config(qualifiers = "notnight")
    fun darkOnALightScreen() = assertEquals(true, darkIcons(AboutActivity::class.java))

    @Test
    @Config(qualifiers = "night")
    fun lightOnADarkScreen() = assertEquals(false, darkIcons(AboutActivity::class.java))

    @Test
    @Config(qualifiers = "notnight")
    fun lightInTheReadersCropScreen() = assertEquals(false, darkIcons(CropActivity::class.java))
}
