package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.progressindicator.LinearProgressIndicator
import minty.emanata.R
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.ScreenBrightness
import minty.emanata.data.SpreadDisplay
import minty.emanata.reader.Adjustments
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.testing.withIoBusy
import org.junit.Assert.assertEquals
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
import java.io.File
import java.time.Duration

/** The brightness drag: the screen's brightness, and the pill showing it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityBrightnessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.brightnessGesture = true
    }

    private fun launch(): ViewerActivity = open().get()

    private fun open(): ActivityController<ViewerActivity> {
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        val book = Fixtures.zip(File(tmp.newFolder("shelf"), "Book A.cbz"), *pages.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val progress = controller.get().findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return controller
    }

    private fun descendants(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()

    /** The brightness drag of the page on screen. */
    private fun ViewerActivity.drag(): ZoomImageView.VerticalDrag {
        val pager = findViewById<ViewPager2>(R.id.viewer_pager)
        return descendants(pager).filterIsInstance<ZoomImageView>().firstNotNullOf { it.verticalDrag }
    }

    private fun ViewerActivity.pill() = findViewById<View>(R.id.brightness_pill)

    private fun ViewerActivity.pillText() = findViewById<TextView>(R.id.brightness_text).text.toString()

    private fun ViewerActivity.asked() = window.attributes.screenBrightness

    private fun ViewerActivity.screenHeight() = resources.displayMetrics.heightPixels.toFloat()

    /** Sets the system's own brightness setting to [value], of 1 to 255. */
    private fun system(value: Int) = Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)

    private fun system(): Int = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)

    @Test
    fun aDragMovesTheScreensBrightnessNotTheImages() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        system(200)
        val viewer = launch()
        val drag = viewer.drag()
        // Up is brighter: a screen height is the whole range, so a tenth of it is about 10 percent.
        drag.start()
        drag.move(-viewer.screenHeight() / 10)
        assertEquals(ScreenBrightness.levelOf(50), viewer.asked(), 0f)
        drag.move(viewer.screenHeight() / 5)
        assertEquals(ScreenBrightness.levelOf(30), viewer.asked(), 0f)
        // Stored once the finger lifts.
        assertEquals(40, prefs.screenBrightness.percent)
        drag.end()
        assertEquals(ScreenBrightness(auto = false, percent = 30), prefs.screenBrightness)
        assertEquals(Adjustments.NEUTRAL, viewer.pageAdapter!!.adjustments)
        assertEquals(Adjustments.NEUTRAL, prefs.defaultAdjustments)
        assertEquals("the system's setting is never written", 200, system())
    }

    @Test
    fun fromAutoADragGoesOnFromTheSystemsBrightnessAndTurnsAutoOff() {
        // The slider's own percentage is far from it.
        prefs.screenBrightness = ScreenBrightness(auto = true, percent = 90)
        system(26)
        val now = ScreenBrightness.percentOf(25 / 254f)
        assertEquals(0.1f, ScreenBrightness.levelOf(now), 0.005f)
        val viewer = launch()
        val drag = viewer.drag()
        drag.start()
        assertEquals("Screen brightness $now%", viewer.pillText())
        assertEquals("still the system's", BRIGHTNESS_OVERRIDE_NONE, viewer.asked(), 0f)
        drag.move(-1f)
        assertEquals(25 / 254f, viewer.asked(), 0.005f)
        drag.end()
        assertEquals(ScreenBrightness(auto = false, percent = now), prefs.screenBrightness)
    }

    @Test
    fun aDragDownFromTheDarkEndOfTheSystemsScaleNeverAsksForMoreLight() {
        val viewer = launch()
        val drag = viewer.drag()
        for (setting in 1..30) {
            prefs.screenBrightness = ScreenBrightness()
            idleUntil("Auto back on") { viewer.asked() == BRIGHTNESS_OVERRIDE_NONE }
            system(setting)
            val level = (setting - 1) / 254f
            drag.start()
            drag.move(1f)
            val asked = viewer.asked()
            assertTrue("$asked at $level", asked > 0 && asked <= maxOf(level, 0.001f))
            assertTrue("$asked at $level", asked >= level * 0.75f)
            drag.end()
        }
    }

    @Test
    fun aSettingPastTheKnownScaleIsNotTakenForFullBrightness() {
        prefs.screenBrightness = ScreenBrightness(auto = true, percent = 40)
        system(500)
        val viewer = launch()
        val drag = viewer.drag()
        drag.start()
        drag.move(-1f)
        assertEquals("Screen brightness 40%", viewer.pillText())
        assertEquals(ScreenBrightness.levelOf(40), viewer.asked(), 0f)
        drag.end()
        // On a longer scale the device tells, each value has its share of it.
        assertEquals(ReaderBrightness.ofSetting(128, 255), ReaderBrightness.ofSetting(1024, 2047))
        assertEquals(100, ReaderBrightness.ofSetting(2047, 2047))
        assertNull(ReaderBrightness.ofSetting(2048, 2047))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aDragGoesOnWhileAWidePageFoundAheadWaits() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.suggestRepack = false
        prefs.detectDirection = false
        // Its sizes are learned as pages load, and laid out a moment later.
        val pages = listOf(100, 300, 100).mapIndexed { i, w -> Fixtures.entry("p%02d.png".format(i), TestImages.png(w, 150)) }
        val book = File(tmp.newFolder("solid"), "Book A.cbr").apply { writeBytes(Fixtures.rar5Bytes(*pages.toTypedArray(), solid = true)) }
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)).setup().get()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        idleUntil("the first pages decoded") {
            viewer.pageAdapter?.decoding == false && descendants(pager).filterIsInstance<ZoomImageView>().any { it.drawable != null }
        }
        assertEquals("not laid out yet", 3, pager.adapter!!.itemCount)
        val x = viewer.window.decorView.width / 2f
        var y = viewer.window.decorView.height / 2f
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, dy: Float = 0f) {
            y += dy
            MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).also(viewer::dispatchTouchEvent).recycle()
        }
        val tenth = viewer.screenHeight() / 10
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_MOVE, -tenth)
        touch(MotionEvent.ACTION_MOVE, -tenth)
        val before = ScreenBrightness.percentOf(viewer.asked())
        assertTrue("$before", before > 40)
        // The sizes are learned, and what follows from them.
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            withIoBusy { }
        }
        shadowOf(Looper.getMainLooper()).idle()
        touch(MotionEvent.ACTION_MOVE, -tenth)
        assertEquals((before + 10).toFloat(), ScreenBrightness.percentOf(viewer.asked()).toFloat(), 1f)
        touch(MotionEvent.ACTION_UP)
        idleUntil("the wide page split") { pager.adapter!!.itemCount == 4 }
    }

    @Test
    fun aDragGoesOnWhileADirectionFoundWaits() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }
        val info = Fixtures.entry("ComicInfo.xml", "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray())
        val book = Fixtures.zip(File(tmp.newFolder("manga"), "Book A.cbz"), *(pages + info).toTypedArray())
        Library(context).setFolderLayout(book.parent!!, FolderLayout.Direction("ltr"))
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        val shown = pager.adapter
        val sheet = ReaderSheet(viewer)
        val drag = viewer.drag()
        drag.start()
        drag.move(-viewer.screenHeight() / 10)
        // The folder's direction given up, the book's own is looked for in the background.
        sheet.tap(R.id.btn_dir_auto)
        idleUntil("the direction found") { viewer.openSettled() }
        assertSame("the page dragged on stays", shown, pager.adapter)
        assertEquals(View.LAYOUT_DIRECTION_LTR, pager.layoutDirection)
        drag.move(-viewer.screenHeight() / 10)
        assertEquals(ScreenBrightness.levelOf(60), viewer.asked(), 0f)
        drag.end()
        idleUntil("the direction shown") { pager.layoutDirection == View.LAYOUT_DIRECTION_RTL }
        assertEquals("Right to left (from ComicInfo)", viewer.findViewById<TextView>(R.id.viewer_hint).text.toString())
    }

    @Test
    fun aDragStopsAtTheEndsAndTurnsBackAtOnce() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        val viewer = launch()
        val drag = viewer.drag()
        val h = viewer.screenHeight()
        drag.start()
        drag.move(3 * h)
        assertEquals("Screen brightness 1%", viewer.pillText())
        assertTrue("never off", viewer.asked() >= ScreenBrightness.DARKEST)
        drag.move(-h / 10)
        assertEquals("Screen brightness 11%", viewer.pillText())
        drag.move(-3 * h)
        assertEquals("Screen brightness 100%", viewer.pillText())
        assertEquals(1f, viewer.asked(), 0.0001f)
        drag.move(h / 10)
        assertEquals("Screen brightness 90%", viewer.pillText())
        drag.end()
    }

    @Test
    fun aDragCutShortByLeavingIsKept() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        val controller = open()
        val drag = controller.get().drag()
        drag.start()
        drag.move(-controller.get().screenHeight() / 10)
        controller.pause().stop()
        assertEquals(50, prefs.screenBrightness.percent)
        // The earlier value, put back meanwhile, shows on return.
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 40)
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ScreenBrightness.levelOf(40), controller.get().asked(), 0f)
    }

    @Test
    fun thePillShowsThePercentageWhileDraggingAndFadesAfter() {
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 50)
        val viewer = launch()
        val drag = viewer.drag()
        drag.start()
        assertEquals(View.VISIBLE, viewer.pill().visibility)
        assertEquals("Screen brightness 50%", viewer.pillText())
        drag.move(viewer.screenHeight() / 10)
        assertEquals("Screen brightness 40%", viewer.pillText())
        assertEquals(40, viewer.findViewById<LinearProgressIndicator>(R.id.brightness_bar).progress)

        drag.end()
        // Stays a moment after the finger lifts, then fades out.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(View.VISIBLE, viewer.pill().visibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
        assertEquals(View.GONE, viewer.pill().visibility)
    }
}
