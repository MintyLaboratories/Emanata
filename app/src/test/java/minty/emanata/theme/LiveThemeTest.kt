package minty.emanata.theme

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.util.TypedValue
import android.view.View
import androidx.appcompat.widget.SearchView
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.ui.AboutActivity
import minty.emanata.ui.SettingsActivity
import minty.emanata.ui.SettingsFragment
import minty.emanata.ui.ThemedActivity
import minty.emanata.ui.ViewerActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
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
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.time.Duration
import javax.xml.parsers.DocumentBuilderFactory

/** A preset's colors laid over the app's resources, in light and dark, applied without restarting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveThemeTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule
    val tmp = TemporaryFolder()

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

    /** Reads the manifest source: every screen the app ships carries the chosen colors. */
    @Test
    fun everyActivityIsAThemedActivity() {
        val android = "http://schemas.android.com/apk/res/android"
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("activity")
        val names = (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(android, "name") }
            .map { if (it.startsWith(".")) "minty.emanata$it" else it }
        assertTrue(names.size >= 10)
        val plain = names.filterNot { ThemedActivity::class.java.isAssignableFrom(Class.forName(it, false, javaClass.classLoader)) }
        assertEquals(emptyList<String>(), plain)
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
    fun contextsMadeFromAnActivitysCarryThePresetInEitherMode() {
        // As AppCompat makes one for the app's own Dark or Light over the system's: the loader goes along.
        choose(ThemePresets.ANAGLYPH)
        val anaglyph = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.ANAGLYPH)!!)
        val base = LiveTheme.attach(context.createConfigurationContext(context.resources.configuration))
        assertEquals(anaglyph.dark.getValue(ThemeRole.PRIMARY), ThemeResources.inMode(base, dark = true).resources.getColor(R.color.md_primary, null))
        assertEquals(anaglyph.light.getValue(ThemeRole.BACKGROUND), ThemeResources.inMode(base, dark = false).resources.getColor(R.color.md_background, null))
    }

    @Test
    fun theShownActivityIsMadeAgainWithTheNewColorsAndKeepsItsState() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        val old = controller.get()
        // A search typed in Settings.
        val search = old.findViewById<MaterialToolbar>(R.id.settings_toolbar).menu.findItem(R.id.settings_search)
        search.expandActionView()
        idle()
        (search.actionView as SearchView).setQuery("gliding", false)
        idle()
        choose(ThemePresets.PUMPKIN)
        idle()
        val now = controller.get()
        assertTrue(old !== now)
        val pumpkin = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.PUMPKIN)!!)
        assertEquals(pumpkin.light.getValue(ThemeRole.PRIMARY), color(now, primary))
        // The search is still open with its results.
        assertTrue(now.findViewById<MaterialToolbar>(R.id.settings_toolbar).menu.findItem(R.id.settings_search).isActionViewExpanded)
        val fragment = now.supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        assertEquals(listOf("pref_fling"), fragment.shownResults().map { it.key })
    }

    @Test
    fun backToInfinityTheShownScreenDropsThePresetsColors() {
        val shipped = ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY)
        choose(ThemePresets.STRAWBERRY)
        val controller = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val shown = controller.get()
        assertNotEquals(shipped, color(shown, primary))
        // Made again, it may get back the resources that carried the preset.
        choose(ThemePresets.INFINITY)
        idle()
        assertTrue(shown !== controller.get())
        assertEquals(shipped, color(controller.get(), primary))
        assertEquals(shipped, color(Robolectric.buildActivity(SettingsActivity::class.java).setup().get(), primary))
    }

    @Test
    fun aLoaderThatCannotBeMadeLeavesTheAppsOwnColorsWithoutThrowing() {
        val shipped = ThemeResources.shipped(context).light.getValue(ThemeRole.PRIMARY)
        LiveTheme.tableOf = { _, _ -> throw IOException("no room") }
        Prefs(context).themePreset = ThemePresets.STRAWBERRY
        assertFalse(LiveTheme.reload(context))
        assertNull(LiveTheme.colors)
        assertTrue(LiveTheme.failed(context))
        val first = Robolectric.buildActivity(AboutActivity::class.java).setup()
        assertEquals(shipped, color(first.get(), primary))
        first.pause().stop().destroy()
        // From a preset that applied: back to the app's own, the shown screen made again.
        LiveTheme.tableOf = { c, colors -> LiveTheme.table(c, colors) }
        assertTrue(LiveTheme.reload(context))
        val controller = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val shown = controller.get()
        LiveTheme.tableOf = { _, _ -> throw IOException("no room") }
        Prefs(context).themePreset = ThemePresets.PUMPKIN
        assertTrue(LiveTheme.reload(context))
        idle()
        assertTrue(shown !== controller.get())
        assertNull(LiveTheme.colors)
        assertEquals(shipped, color(controller.get(), primary))
    }

    @Test
    fun theReaderKeepsItsPageThroughAChangeAndHiddenScreensAreMadeAgain() {
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(40, 60)) }.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 2)
        val reader = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().windowFocusChanged(true)
        idleUntil("the book open") { reader.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && reader.get().openSettled() }
        val shown = reader.get()
        val page = shown.findViewById<TextView>(R.id.viewer_page_text).text.toString()
        assertTrue(page, "3" in page)
        val about = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val oldAbout = about.get()
        about.pause().stop()
        // Settings opened over the reader; the preset changes there.
        reader.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        choose(ThemePresets.INK)
        idle()
        settings.pause()
        reader.start().resume()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LiveTheme.hiddenDelayMs + 100))
        assertSame(shown, reader.get())
        assertEquals(page, reader.get().findViewById<TextView>(R.id.viewer_page_text).text.toString())
        assertTrue(!LiveTheme.stale(reader.get()))
        // Another screen behind was made again, with the new colors.
        assertTrue(oldAbout !== about.get())
        val ink = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.INK)!!)
        assertEquals(ink.light.getValue(ThemeRole.PRIMARY), color(about.get(), primary))
    }
}
