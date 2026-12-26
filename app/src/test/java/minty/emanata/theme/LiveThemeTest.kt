package minty.emanata.theme

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import androidx.appcompat.widget.SearchView
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.ui.AboutActivity
import minty.emanata.ui.CropActivity
import minty.emanata.ui.CropView
import minty.emanata.ui.SettingsActivity
import minty.emanata.ui.SettingsFragment
import minty.emanata.ui.ThemedActivity
import minty.emanata.ui.ViewerActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
import org.robolectric.annotation.GraphicsMode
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
    fun theReaderTakesAChangeOnItsPageAndHiddenScreensAreMadeAgain() {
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
        val dressed = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.INK)!!)
        assertEquals(dressed.light.getValue(ThemeRole.PRIMARY), color(shown, primary))
        assertEquals(dressed.dark.getValue(ThemeRole.PRIMARY), color(shown, R.attr.colorReaderAccent))
        // Another screen behind was made again, with the new colors.
        assertTrue(oldAbout !== about.get())
        val ink = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.INK)!!)
        assertEquals(ink.light.getValue(ThemeRole.PRIMARY), color(about.get(), primary))
    }

    /** As with a change of language: neither the wait for hidden screens, nor going back, nor showing one again makes any. */
    @Test
    fun noScreenIsMadeAgainWhereAllAreAnyway() {
        val about = Robolectric.buildActivity(AboutActivity::class.java).setup()
        val hidden = about.get()
        about.pause().stop()
        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val shown = settings.get()
        idle()
        Prefs(context).themePreset = ThemePresets.INK
        assertTrue(LiveTheme.reload(context, allRemade = true))
        idle()
        assertSame(shown, settings.get())
        settings.pause()
        about.start().resume()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LiveTheme.hiddenDelayMs + 100))
        assertSame(hidden, about.get())
        // One made from now on has the new colors.
        val ink = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.INK)!!)
        assertEquals(ink.light.getValue(ThemeRole.PRIMARY), color(Robolectric.buildActivity(AboutActivity::class.java).setup().get(), primary))
    }

    private fun reader(): ViewerActivity {
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(40, 60)) }.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 2)
        val reader = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        idleUntil("the book open") { reader.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && reader.openSettled() }
        return reader
    }

    /** The end card's filled button and the colors the reader's theme gives it. */
    private fun assertDressed(reader: ViewerActivity, colors: Map<ThemeRole, Int>) {
        val next = reader.findViewById<MaterialButton>(R.id.end_next)
        assertEquals(colors.getValue(ThemeRole.PRIMARY), color(reader, primary))
        assertEquals(colors.getValue(ThemeRole.PRIMARY), next.backgroundTintList!!.getColorForState(intArrayOf(android.R.attr.state_enabled), 0))
        assertEquals(colors.getValue(ThemeRole.ON_PRIMARY), next.textColors.getColorForState(intArrayOf(android.R.attr.state_enabled), 0))
        // What the reader opens next, as its sheet, is made from its theme.
        assertEquals(colors.getValue(ThemeRole.SURFACE_LOW), color(reader, com.google.android.material.R.attr.colorSurfaceContainerLow))
    }

    @Test
    fun theReaderOnScreenChangesInPlaceFromOnePresetToAnotherAndBack() {
        val shipped = ThemeResources.shipped(context)
        val reader = reader()
        val page = reader.findViewById<TextView>(R.id.viewer_page_text).text.toString()
        val pages = reader.findViewById<ViewPager2>(R.id.viewer_pager).adapter
        assertDressed(reader, shipped.light)
        for (id in listOf(ThemePresets.PUMPKIN, ThemePresets.ANAGLYPH)) {
            choose(id)
            idle()
            assertDressed(reader, ThemeDerivation.derive(ThemeStore(context).find(id)!!).light)
        }
        choose(ThemePresets.INFINITY)
        idle()
        assertDressed(reader, shipped.light)
        assertFalse(reader.isDestroyed)
        assertEquals(page, reader.findViewById<TextView>(R.id.viewer_page_text).text.toString())
        assertSame("the pages stay", pages, reader.findViewById<ViewPager2>(R.id.viewer_pager).adapter)
    }

    /** The color in the middle of [drawable] as drawn. */
    private fun middle(drawable: Drawable): Int {
        val w = drawable.intrinsicWidth
        val h = drawable.intrinsicHeight
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bounds = drawable.copyBounds()
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        drawable.bounds = bounds
        return bitmap.getPixel(w / 2, h / 2)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theReadersSeekBarSpinnerAndNoteButtonsChangeInPlace() {
        val reader = reader()
        val seek = reader.findViewById<SeekBar>(R.id.viewer_seek)
        val spinner = reader.findViewById<ProgressBar>(R.id.viewer_progress)
        val buttons = reader.findViewById<ViewGroup>(R.id.viewer_note_buttons)
        val button = reader.layoutInflater.inflate(R.layout.item_note_button, buttons, false) as Button
        buttons.addView(button)
        val at = seek.progress
        val seen = HashSet<Int>()
        for (id in listOf(ThemePresets.PUMPKIN, ThemePresets.ANAGLYPH, ThemePresets.INFINITY)) {
            choose(id)
            idle()
            val control = color(reader, androidx.appcompat.R.attr.colorControlActivated)
            assertEquals("$id seek bar", color(reader, R.attr.colorReaderAccent), middle(seek.thumb))
            assertEquals("$id spinner", control, spinner.indeterminateTintList!!.defaultColor)
            assertEquals("$id note", color(reader, R.attr.colorReaderAccent), button.currentTextColor)
            seen += control
        }
        assertEquals("each theme has its own", 3, seen.size)
        assertEquals("the place stays", at, seek.progress)
    }

    @Test
    fun theReadersPreviewStripIsMadeAnew() {
        val reader = reader()
        reader.openSeekPanel()
        val strip = reader.findViewById<RecyclerView>(R.id.seek_panel)
        val old = strip.adapter
        choose(ThemePresets.PUMPKIN)
        idle()
        assertFalse(reader.seekPanelShown)
        reader.openSeekPanel()
        assertNotSame(old, strip.adapter)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theCropScreenChangesInPlace() {
        val page = tmp.newFile("page.png").apply { writeBytes(TestImages.png(26, 40)) }
        val intent = Intent(context, CropActivity::class.java).putExtra(CropActivity.EXTRA_PATH, page.absolutePath)
        val controller = Robolectric.buildActivity(CropActivity::class.java, intent).setup()
        val crop = controller.get()
        val spinner = crop.findViewById<ProgressBar>(R.id.crop_progress)
        idleUntil("the page loaded") { spinner.visibility != View.VISIBLE }
        val rect = crop.findViewById<CropView>(R.id.crop_view).bitmapCropRect()
        for (id in listOf(ThemePresets.PUMPKIN, ThemePresets.ANAGLYPH)) {
            choose(id)
            idle()
            val colors = ThemeDerivation.derive(ThemeStore(context).find(id)!!).light
            assertEquals(id, colors.getValue(ThemeRole.PRIMARY), crop.findViewById<MaterialButton>(R.id.crop_save).backgroundTintList!!.getColorForState(intArrayOf(android.R.attr.state_enabled), 0))
            assertEquals(id, color(crop, androidx.appcompat.R.attr.colorControlActivated), spinner.indeterminateTintList!!.defaultColor)
        }
        assertSame(crop, controller.get())
        assertEquals("the crop stays", rect, crop.findViewById<CropView>(R.id.crop_view).bitmapCropRect())
    }

    @Test
    fun theReaderOnScreenFollowsDarkMode() {
        choose(ThemePresets.PUMPKIN)
        val pumpkin = ThemeDerivation.derive(ThemeStore(context).find(ThemePresets.PUMPKIN)!!)
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), Fixtures.entry("p1.png", TestImages.png(40, 60)))
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)).setup()
        val reader = controller.get()
        idleUntil("the book open") { reader.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && reader.openSettled() }
        assertDressed(reader, pumpkin.light)
        RuntimeEnvironment.setQualifiers("+night")
        controller.configurationChange()
        idle()
        assertSame(reader, controller.get())
        assertDressed(reader, pumpkin.dark)
    }
}
