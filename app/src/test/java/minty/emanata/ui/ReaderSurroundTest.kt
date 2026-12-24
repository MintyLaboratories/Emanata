package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.Surround
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundImages
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemeDerivation
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeRole
import minty.emanata.theme.ThemeStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** The theme's image around the reader's pages, with "Around the page" on Theme. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w600dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderSurroundTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val store = ThemeStore(context)
    private lateinit var prefs: Prefs
    private var controller: ActivityController<ViewerActivity>? = null

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        LiveTheme.resetForTest()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.surround = Surround.THEME
        store.select(ThemePresets.INK)
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        LiveTheme.resetForTest()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(): ViewerActivity {
        val book = Fixtures.zip(File(tmp.newFolder(), "Book A.cbz"), Fixtures.entry("p1.png", byteArrayOf(0)), Fixtures.entry("p2.png", byteArrayOf(0)))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).also { controller = it }.setup().get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }
        return viewer
    }

    /** Leaves the reader for [change], as Settings over it does, and comes back. */
    private fun away(change: () -> Unit) {
        controller!!.pause().stop()
        change()
        controller!!.start().resume()
        idle()
    }

    /** What lies under see-through parts of the pages laid out. */
    private fun ViewerActivity.backings(): Set<Int> {
        fun pages(v: View): List<ZoomImageView> = when (v) {
            is ZoomImageView -> listOf(v)
            is ViewGroup -> (0 until v.childCount).flatMap { pages(v.getChildAt(it)) }
            else -> emptyList()
        }
        return pages(root).mapTo(HashSet()) { it.backing }
    }

    private val ViewerActivity.root: View get() = findViewById(R.id.viewer_root)
    private val ViewerActivity.spinner: ProgressBar get() = findViewById(R.id.viewer_progress)

    /** The image behind the window, drawn once so it has its bounds; null for a plain color. */
    private val ViewerActivity.image: BackgroundDrawable?
        get() = window.decorView.let { v ->
            v.draw(Canvas(Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)))
            v.background as? BackgroundDrawable
        }

    private fun BackgroundDrawable.drawn(): Set<Int> {
        idleUntil("the image") { job?.isCompleted != false }
        val b = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
        return IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun ViewerActivity.assertPlain(color: Int, statusBar: Int) {
        assertEquals(color, (root.background as ColorDrawable).color)
        assertEquals(color, (window.decorView.background as ColorDrawable).color)
        assertEquals(statusBar, window.statusBarColor)
        assertNull(spinner.background)
    }

    @Test
    @Suppress("DEPRECATION")
    fun theThemesImageFillsTheWindowBehindThePages() {
        val viewer = launch()
        val image = viewer.image!!
        val surface = MaterialColors.getColor(viewer.root, com.google.android.material.R.attr.colorSurface)
        assertEquals(ThemePresets.background(ThemePresets.INK), image.background)
        assertEquals(surface, image.base)
        assertNull("nothing hides it", viewer.root.background)
        assertEquals("but a page is never seen through to it", setOf(surface), viewer.backings())
        assertEquals(viewer.window.decorView.width to viewer.window.decorView.height, image.bounds.width() to image.bounds.height())
        assertTrue(image.drawn().size > 10)
        // What shows over it keeps its contrast.
        assertEquals(surface, viewer.window.statusBarColor)
        assertTrue(viewer.window.isNavigationBarContrastEnforced)
        assertEquals(MaterialColors.isColorLight(surface), WindowCompat.getInsetsController(viewer.window, viewer.window.decorView).isAppearanceLightStatusBars)
        assertNotNull(viewer.spinner.background)
    }

    @Test
    fun theNightFilterDimsTheImageInTheStripsAsAroundThePages() {
        val viewer = launch()
        viewer.image!!.drawn()
        val root = viewer.root
        val strip = 40
        // Below a bar, as with fullscreen off.
        fun window(): Bitmap {
            idle()
            root.layout(root.left, strip, root.right, strip + root.height)
            return Bitmap.createBitmap(root.width, strip + root.height, Bitmap.Config.ARGB_8888).also { viewer.window.decorView.draw(Canvas(it)) }
        }
        val plain = window()
        prefs.nightFilter = true
        val night = window()
        for ((where, y) in listOf("the strip" to strip / 2, "beside the page" to strip + root.height * 3 / 4)) {
            // 40 % black, once.
            val (was, now) = listOf(plain, night).map { Color.red(it.getPixel(3, y)) + Color.green(it.getPixel(3, y)) + Color.blue(it.getPixel(3, y)) }
            assertTrue("$where shows something: $was", was > 30)
            assertEquals(where, was * 0.6, now.toDouble(), 4.0)
        }
        assertTrue("the image stays", viewer.image != null)
        prefs.nightFilter = false
        assertEquals("undimmed again", plain.getPixel(3, strip / 2), window().getPixel(3, strip / 2))
    }

    /** A picture of [color] alone, as strong as can be. */
    private fun picture(color: Int): ThemeBackground {
        val b = Bitmap.createBitmap(60, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val png = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return ThemeBackground(BackgroundImage.File(BackgroundImages(context).keep(png)!!), 100)
    }

    @Test
    fun theNavigationBarsIconsFitTheImageAndTheStatusBarsThePlainColor() {
        store.setBackground(ThemePresets.INK, picture(Color.BLACK))
        val viewer = launch()
        val bars = WindowCompat.getInsetsController(viewer.window, viewer.window.decorView)
        val status = PageStrips.darkIconsOn(listOf(viewer.image!!.base))
        fun dark(what: String, wanted: Boolean) {
            viewer.image!!.drawn()
            idleUntil("$what: dark icons $wanted") { bars.isAppearanceLightNavigationBars == wanted }
            assertEquals("the status bar's, $what", status, bars.isAppearanceLightStatusBars)
        }
        dark("black", false)
        away { store.setBackground(ThemePresets.INK, picture(Color.WHITE)) }
        dark("white", true)
        away { store.setBackground(ThemePresets.INK, picture(Color.BLACK).copy(opacity = 1)) }
        dark("hardly there", status)
        away { store.setBackground(ThemePresets.INK, picture(Color.rgb(140, 140, 140))) }
        dark("gray", true)
        prefs.nightFilter = true
        dark("gray under the night filter", false)
    }

    @Test
    fun theNavigationStripIsWhereTheBarIs() {
        val window = Rect(0, 0, 600, 900)
        assertEquals(Rect(0, 852, 600, 900), ReaderSurround.navigationStrip(Insets.of(0, 0, 0, 48), window))
        assertEquals(Rect(552, 0, 600, 900), ReaderSurround.navigationStrip(Insets.of(0, 0, 48, 0), window))
        assertEquals(Rect(0, 0, 48, 900), ReaderSurround.navigationStrip(Insets.of(48, 0, 0, 0), window))
        assertEquals(Rect(0, 899, 600, 900), ReaderSurround.navigationStrip(Insets.NONE, window))
    }

    @Test
    @Suppress("DEPRECATION")
    fun anotherChoiceLetsTheImageGo() {
        prefs.surround = Surround.BLACK
        val viewer = launch()
        val bar = viewer.window.statusBarColor
        val contrast = viewer.window.isNavigationBarContrastEnforced
        viewer.assertPlain(Color.BLACK, bar)
        prefs.surround = Surround.THEME
        idle()
        val image = viewer.image!!
        assertTrue(image.drawn().size > 10)
        assertEquals(setOf(image.base), viewer.backings())
        prefs.surround = Surround.WHITE
        idle()
        assertEquals(setOf(0), viewer.backings())
        viewer.assertPlain(Color.WHITE, bar)
        assertEquals(contrast, viewer.window.isNavigationBarContrastEnforced)
        assertEquals("its bitmap is gone", setOf(image.base), image.drawn())
    }

    @Test
    @Suppress("DEPRECATION")
    fun aThemeWithoutAnImageFillsWithItsColor() {
        store.setBackground(ThemePresets.INK, null)
        val viewer = launch()
        val surface = MaterialColors.getColor(viewer.root, com.google.android.material.R.attr.colorSurface)
        val bar = viewer.window.statusBarColor
        viewer.assertPlain(surface, bar)
        away { store.setBackground(ThemePresets.INK, ThemePresets.background(ThemePresets.INK)!!.copy(opacity = 0)) }
        viewer.assertPlain(surface, bar)
    }

    @Test
    fun aChangeOfTheImageOrOfTheThemeShowsOnReturn() {
        val viewer = launch()
        val image = viewer.image!!
        val strong = store.background()!!.copy(opacity = 80)
        away { store.setBackground(ThemePresets.INK, strong) }
        assertSame(image, viewer.image)
        assertEquals(strong, image.background)
        away {
            store.select(ThemePresets.PUMPKIN)
            LiveTheme.reload(context)
        }
        val pumpkin = ThemeDerivation.derive(store.find(ThemePresets.PUMPKIN)!!).light
        assertEquals(ThemePresets.background(ThemePresets.PUMPKIN), viewer.image!!.background)
        assertEquals(pumpkin.getValue(ThemeRole.SURFACE), viewer.image!!.base)
        assertEquals("under see-through pages too", setOf(pumpkin.getValue(ThemeRole.SURFACE)), viewer.backings())
        away { store.setBackground(ThemePresets.PUMPKIN, null) }
        assertNull(viewer.image)
    }

    @Test
    @Config(sdk = [29])
    fun theLibrarysScreenfulIsUsedAgain() {
        val dir = File(tmp.newFolder(), "shelf").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        val library = Robolectric.buildActivity(ListActivity::class.java).setup()
        val behind = library.get().backdrop.drawable
        assertTrue(behind.drawn().size > 10)
        val viewer = launch()
        val image = viewer.image!!
        assertEquals(behind.bounds, image.bounds)
        assertNull("nothing was made", image.job)
        assertEquals(behind.drawn(), image.drawn())
        library.pause().stop().destroy()
    }
}
