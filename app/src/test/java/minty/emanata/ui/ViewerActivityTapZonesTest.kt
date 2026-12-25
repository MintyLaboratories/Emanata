package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.time.Duration

/**
 * The reader's turn zones follow "Tap zone width" in every layout and direction, and
 * "Double-tap to zoom anywhere" makes a tap there wait for a possible second tap, which zooms.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityTapZonesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private var controller: ActivityController<ViewerActivity>? = null

    private val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** A book of four pages; [real] ones decode (with native graphics), others are a byte each. */
    private fun book(real: Boolean = false): File {
        val pages = (0 until 4).map { i ->
            val bytes = if (!real) byteArrayOf(0) else {
                val bitmap = Bitmap.createBitmap(IntArray(300 * 450) { (0xFF shl 24) or (i * 40 shl 8) or (it % 300) }, 300, 450, Bitmap.Config.ARGB_8888)
                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            }
            Fixtures.entry("p%02d.png".format(i), bytes)
        }
        return Fixtures.zip(File(tmp.newFolder("shelf"), "Book A.cbz"), *pages.toTypedArray())
    }

    private fun launch(book: File = book(), page: Int? = null): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        page?.let { intent.putExtra(ViewerActivity.EXTRA_PAGE, it) }
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        controller = c
        val viewer = c.get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and all its open started done") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        return viewer
    }

    private fun ViewerActivity.pager() = findViewById<ViewPager2>(R.id.viewer_pager)

    private fun descendants(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()

    /** The page image of the pager's current item. */
    private fun ViewerActivity.shownImage(): ZoomImageView {
        val pager = pager()
        val item = (pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager.currentItem)!!.itemView
        return descendants(item).filterIsInstance<ZoomImageView>().first()
    }

    /** A tap at ([fx], [fy]), fractions of the page, as the reader's tap handler gets it. */
    private fun ViewerActivity.tapAt(fx: Float, fy: Float) {
        shownImage().onTap!!(fx, fy)
        idle()
    }

    /** A real finger tap at ([fx], [fy]) on [image], lifted 60 ms later; the clock does not move. */
    private fun touch(image: ZoomImageView, fx: Float, fy: Float) {
        val x = fx * image.width
        val y = fy * image.height
        val t = SystemClock.uptimeMillis()
        image.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        image.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0))
    }

    /** Two quick taps at ([fx], [fy]), the second down 90 ms after the first lift, then past the wait for a third. */
    private fun doubleTap(image: ZoomImageView, fx: Float, fy: Float) {
        touch(image, fx, fy)
        pass(150)
        touch(image, fx, fy)
        pass(timeout + 100)
    }

    private fun ViewerActivity.decoded(): ZoomImageView {
        idleUntil("the page shown decoded") { shownImage().let { it.drawable != null && it.width > 0 } }
        return shownImage()
    }

    // ---------------------------------------------------------------- width

    @Test
    fun theDefaultZonesAre15PercentWide() {
        val viewer = launch()
        viewer.tapAt(0.8f, 0.5f)
        assertEquals("20 % from the edge is the middle", 0, viewer.pager().currentItem)
        viewer.tapAt(0.86f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.2f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.14f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
    }

    @Test
    fun aWidthChangedWhileReadingMovesTheZonesAtOnce() {
        val viewer = launch()
        viewer.tapAt(0.7f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
        prefs.tapZoneWidth = 33
        idle()
        viewer.tapAt(0.7f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        prefs.tapZoneWidth = 5
        idle()
        viewer.tapAt(0.94f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.96f, 0.5f)
        assertEquals(2, viewer.pager().currentItem)
    }

    @Test
    fun rightToLeftTurnsOnFromTheLeftZoneAtTheSetWidth() {
        prefs.readingDir = "rtl"
        prefs.tapZoneWidth = 5
        val viewer = launch()
        viewer.tapAt(0.06f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
        viewer.tapAt(0.04f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.96f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
    }

    @Test
    fun rightToLeftUnmirroredKeepsTheRightZoneForward() {
        prefs.readingDir = "rtl"
        prefs.mirrorTapZones = false
        prefs.tapZoneWidth = 33
        val viewer = launch()
        viewer.tapAt(0.68f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.32f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
    }

    @Test
    fun topToBottomZonesTakeTheWidthToo() {
        prefs.readingDir = "ttb"
        prefs.tapZoneWidth = 5
        val viewer = launch()
        viewer.tapAt(0.5f, 0.94f)
        assertEquals(0, viewer.pager().currentItem)
        viewer.tapAt(0.5f, 0.96f)
        assertEquals(1, viewer.pager().currentItem)
        // Left and right edges do nothing there.
        viewer.tapAt(0.98f, 0.5f)
        assertEquals(1, viewer.pager().currentItem)
    }

    @Test
    fun bottomTopZonesTakeTheWidth() {
        prefs.tapZones = "bottom_top"
        prefs.tapZoneWidth = 33
        val viewer = launch()
        viewer.tapAt(0.5f, 0.32f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.5f, 0.34f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapAt(0.5f, 0.68f)
        assertEquals(0, viewer.pager().currentItem)
    }

    /** The current spread's page images, left to right. */
    private fun ViewerActivity.spreadImages(): List<ZoomImageView> {
        val pager = pager()
        idleUntil("the spread shown decoded") {
            val item = (pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager.currentItem)?.itemView
            item != null && descendants(item).filterIsInstance<ZoomImageView>().count { it.drawable != null && it.width > 0 } == 2
        }
        val item = (pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager.currentItem)!!.itemView
        return descendants(item).filterIsInstance<ZoomImageView>().sortedBy { IntArray(2).also(it::getLocationOnScreen)[0] }
    }

    /** A tap on [image] where it lies at [fx] of the list's width, half way down. */
    private fun ViewerActivity.tapSpreadAt(image: ZoomImageView, fx: Float) {
        val list = pager().getChildAt(0)
        val at = IntArray(2).also(image::getLocationOnScreen)[0] - IntArray(2).also(list::getLocationOnScreen)[0]
        val x = (fx * list.width - at) / image.width
        assertTrue("$fx of the list lies on the image ($x)", x in 0f..1f)
        image.onTap!!(x, 0.5f)
        idle()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun inSpreadsTheZonesSpanTheScreenAtTheSetWidth() {
        prefs.twoPage = TwoPage.ON
        prefs.coverAlone = false
        prefs.tapZoneWidth = 5
        // Four pages: [0|1] [2|3].
        val viewer = launch(book(real = true))
        val right = viewer.spreadImages()[1]
        assertTrue("two pages side by side", right.width < viewer.pager().width * 0.6f)
        viewer.tapSpreadAt(right, 0.93f)
        assertEquals(0, viewer.pager().currentItem)
        // About 0.94 of the right page: inside 5 % of the screen, not of the page.
        viewer.tapSpreadAt(right, 0.97f)
        assertEquals(1, viewer.pager().currentItem)
        val left = viewer.spreadImages()[0]
        viewer.tapSpreadAt(left, 0.07f)
        assertEquals(1, viewer.pager().currentItem)
        viewer.tapSpreadAt(left, 0.03f)
        assertEquals(0, viewer.pager().currentItem)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aTapInThePageGapAtTheScreensEdgeTurnsThePage() {
        prefs.pageSpacing = 24
        val viewer = launch(book(real = true))
        viewer.decoded()
        val list = viewer.pager().getChildAt(0)
        for ((fx, page) in listOf(0.97f to 1, 0.03f to 0)) {
            val t = SystemClock.uptimeMillis()
            list.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, fx * list.width, list.height / 2f, 0))
            list.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, fx * list.width, list.height / 2f, 0))
            idle()
            assertEquals("a tap at $fx", page, viewer.pager().currentItem)
        }
    }

    @Test
    fun offTurnsNothingAtTheEdgesAndShowsOrHidesTheBarsThere() {

        prefs.tapZones = "disabled"
        val viewer = launch()
        val bar = viewer.findViewById<View>(R.id.viewer_toolbar)
        val shown = bar.visibility == View.VISIBLE
        viewer.tapAt(0.98f, 0.5f)
        pass(300)
        assertEquals(0, viewer.pager().currentItem)
        assertEquals("an edge tap shows or hides the bars", !shown, bar.visibility == View.VISIBLE)
        viewer.tapAt(0.02f, 0.5f)
        pass(300)
        assertEquals(0, viewer.pager().currentItem)
        assertEquals(shown, bar.visibility == View.VISIBLE)
    }

    // ---------------------------------------------------------------- double-tap to zoom anywhere

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun withAnywhereOffAnEdgeTapTurnsAsTheFingerLifts() {
        val viewer = launch(book(real = true))
        touch(viewer.decoded(), 0.95f, 0.5f)
        idle()
        assertEquals(1, viewer.pager().currentItem)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun withAnywhereOnAnEdgeTapTurnsOnlyOnceTheDoubleTapTimeoutPassed() {
        prefs.doubleTapAnywhere = true
        val viewer = launch(book(real = true))
        touch(viewer.decoded(), 0.95f, 0.5f)
        idle()
        assertEquals(0, viewer.pager().currentItem)
        pass(timeout - 10)
        assertEquals("turned before the double-tap timeout", 0, viewer.pager().currentItem)
        pass(20)
        idle()
        assertEquals(1, viewer.pager().currentItem)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun withAnywhereOnAnEdgeDoubleTapZoomsAndDoesNotTurn() {
        prefs.doubleTapAnywhere = true
        val viewer = launch(book(real = true))
        val image = viewer.decoded()
        doubleTap(image, 0.95f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
        assertTrue("an edge double tap zooms", image.isZoomed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anywhereTurnedOnWhileReadingAppliesAtOnce() {
        val viewer = launch(book(real = true))
        val image = viewer.decoded()
        prefs.doubleTapAnywhere = true
        idle()
        // At the next-page end: a tap there turns at once unless the setting applies.
        doubleTap(image, 0.95f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
        assertTrue(image.isZoomed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun withZonesOffAnEdgeDoubleTapZoomsWhateverAnywhereSays() {
        prefs.tapZones = "disabled"
        val viewer = launch(book(real = true))
        val image = viewer.decoded()
        doubleTap(image, 0.95f, 0.5f)
        assertEquals(0, viewer.pager().currentItem)
        assertTrue(image.isZoomed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun withDoubleTapZoomOffAnywhereChangesNothing() {
        prefs.doubleTapZoom = false
        prefs.doubleTapAnywhere = true
        val viewer = launch(book(real = true))
        touch(viewer.decoded(), 0.95f, 0.5f)
        idle()
        assertEquals(1, viewer.pager().currentItem)
    }
}
