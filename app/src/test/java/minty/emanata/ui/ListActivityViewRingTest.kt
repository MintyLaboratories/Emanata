package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.os.Environment
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.RingOption
import minty.emanata.data.RingOptions
import minty.emanata.data.SortKey
import minty.emanata.data.TitleDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import kotlin.math.hypot

/**
 * A long press on the grid/list button opens the view ring: quick view options for the tab,
 * icons only, the one under the finger hinting its value and what letting go makes it; the
 * hub, a tap outside or Back close it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w800dp-h1280dp")
class ListActivityViewRingTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File
    private lateinit var controller: ActivityController<ListActivity>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        (1..12).forEach { File(dir, "Book %02d.cbz".format(it)).createNewFile() }
        File(dir, "Folder").mkdirs()
        prefs.lastPath = dir.absolutePath
        // Layout first, then the default ring: Browse shows six.
        prefs.ringOptions = RingOptions.DEFAULT.with(RingOption.SECTIONS, false).with(RingOption.LAYOUT, true).moved(6, 0)
    }

    private fun settle(ms: Long = 20) = repeat(3) {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }


    private fun launch(tab: Int = 0, touch: Boolean = true): ListActivity {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(touch)
        controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = controller.get()
        activity.awaitListing()
        if (tab != 0) {
            activity.findViewById<TabLayout>(R.id.tabs).getTabAt(tab)!!.select()
            activity.awaitListing()
        }
        return activity
    }

    /** Runs the main thread, frames included, until the tab is listed. */
    private fun ListActivity.awaitListing() = idleUntil("the listing", step = { settle() }) { listJob?.isCompleted == true }

    private fun ListActivity.fab(): FloatingActionButton = findViewById(R.id.fab)

    private fun ListActivity.recycler(): RecyclerView = findViewById(R.id.recycler)

    /** A status bar and side cutouts the ring keeps clear of, in px. */
    private val ListActivity.bars: Insets
        get() = resources.displayMetrics.density.let { d -> Insets.of((24 * d).toInt(), (32 * d).toInt(), (24 * d).toInt(), 0) }

    private fun ListActivity.openRing() {
        viewRing.barInsets = { bars }
        assertTrue(fab().performLongClick())
        settle(300)
        assertTrue(viewRing.isOpen)
    }

    /** Puts a finger down on [option]'s section. */
    private fun ListActivity.press(option: RingOption): Finger = viewRing.centerOf(option).let { (x, y) -> Finger(this, x, y) }

    private fun ListActivity.tap(option: RingOption) {
        press(option).lift()
        settle()
    }

    /** Whether [option]'s section is the lit one. */
    private fun ListActivity.lit(option: RingOption) = viewRing.ring()!!.lit == viewRing.section(option)

    /** What pressing [option] hints, sliding off after: "Name", then "now→next". */
    private fun ListActivity.hintOf(option: RingOption): String {
        val finger = press(option)
        val said = viewRing.hint()!!.text
        val (hx, hy) = center(viewRing.hub()!!)
        finger.moveTo(hx, hy)
        finger.lift()
        assertTrue(viewRing.isOpen)
        return said
    }

    /** [option]'s section as services find it. */
    private fun ListActivity.nodeOf(option: RingOption): AccessibilityNodeInfo =
        viewRing.ring()!!.accessibilityNodeProvider.createAccessibilityNodeInfo(viewRing.section(option))!!

    private fun center(v: View): Pair<Float, Float> {
        val at = IntArray(2).also { v.getLocationInWindow(it) }
        return (at[0] + v.width / 2f) to (at[1] + v.height / 2f)
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun aLongPressOpensTheTabsOptionsTowardTheInside() {
        val list = launch()
        list.openRing()
        val options = ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)
        val (fx, fy) = center(list.fab())
        for (o in options) {
            val (x, y) = list.viewRing.centerOf(o)
            // Right-handed: up and to the left of the button, no more than an edge past it.
            assertTrue("$o x", x < fx + 34)
            assertTrue("$o y", y < fy + 34)
        }
        // The hub stands where the button is.
        val (hx, hy) = center(list.viewRing.hub()!!)
        assertEquals(fx, hx, 1f)
        assertEquals(fy, hy, 1f)
        // Icons only, till a section is touched.
        assertEquals("", list.viewRing.hint()!!.text)
        assertEquals(View.INVISIBLE, list.viewRing.hint()!!.visibility)
        assertEquals("Layout\nGrid→List", list.hintOf(RingOption.LAYOUT))
        assertEquals("Folders first\nOn→Off", list.hintOf(RingOption.FOLDERS_FIRST))
        assertEquals(-1, list.viewRing.section(RingOption.SECTIONS))
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp")
    fun leftHandedOpensToTheRightWithTheHintAtTheLeft() {
        prefs.leftHanded = true
        val list = launch()
        settle()
        list.openRing()
        val (fx, _) = center(list.fab())
        for (o in ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)) assertTrue("$o", list.viewRing.centerOf(o).first > fx - 34)
        list.press(RingOption.DETAIL)
        val hint = list.viewRing.hint()!!
        val at = IntArray(2).also { hint.getLocationInWindow(it) }
        assertEquals(8f + list.bars.left, at[0].toFloat(), 1f)
        assertTrue(at[1] + hint.height < list.viewRing.centerOf(RingOption.LAYOUT).second)
    }

    @Test
    fun tapsApplyAtOnceAndTheValuesFollow() {
        val list = launch()
        list.openRing()
        list.tap(RingOption.LAYOUT)
        assertFalse(prefs.view(Prefs.TAB_BROWSE).grid)
        assertFalse(list.recycler().layoutManager is GridLayoutManager)
        assertEquals("Layout\nList→Grid", list.hintOf(RingOption.LAYOUT))
        assertEquals("Larger\nNormal→Large", list.hintOf(RingOption.LARGER))

        list.tap(RingOption.LARGER)
        assertEquals(ListDensity.LARGE, prefs.view(Prefs.TAB_BROWSE).density)
        assertEquals("Smaller\nLarge→Normal", list.hintOf(RingOption.SMALLER))

        list.tap(RingOption.DETAIL)
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        assertEquals("Details\nDense→Hidden", list.hintOf(RingOption.DETAIL))

        list.tap(RingOption.SORT)
        assertTrue(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
        assertEquals(SortKey.NAME, prefs.sort(Prefs.TAB_BROWSE).by.key)
        assertEquals("Sort\nName ↓→Name ↑", list.hintOf(RingOption.SORT))

        list.tap(RingOption.FOLDERS_FIRST)
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).foldersFirst)
        assertTrue(list.viewRing.isOpen)
    }

    @Test
    fun theIconsTellSortsDirectionAndWhatIsOn() {
        prefs.ringOptions = RingOptions.DEFAULT
        val labels = RingLabels(context)
        fun icon(option: RingOption) = labels.item(option, prefs, Prefs.TAB_BROWSE, prefs.view(Prefs.TAB_BROWSE), 3).icon
        assertEquals(R.drawable.ic_sort_up, icon(RingOption.SORT))
        assertEquals(R.drawable.ic_folder, icon(RingOption.FOLDERS_FIRST))
        assertEquals(R.drawable.ic_view_agenda, icon(RingOption.SECTIONS))
        prefs.sort(Prefs.TAB_BROWSE).let { prefs.setSort(Prefs.TAB_BROWSE, it.copy(by = it.by.flip(), foldersFirst = false)) }
        prefs.groupFavorites = false
        assertEquals(R.drawable.ic_sort_down, icon(RingOption.SORT))
        assertEquals(R.drawable.ic_folder_open, icon(RingOption.FOLDERS_FIRST))
        assertEquals(R.drawable.ic_view_agenda_outline, icon(RingOption.SECTIONS))
    }

    @Test
    fun gridSizeStepsAndGraysAtItsEnd() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 5)
        val list = launch()
        list.openRing()
        assertEquals("Smaller\n5→6 columns", list.hintOf(RingOption.SMALLER))
        list.tap(RingOption.SMALLER)
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        assertEquals(6, (list.recycler().layoutManager as GridLayoutManager).spanCount)
        // At its end: pressing hints the size alone and lights nothing, letting go does nothing.
        val finger = list.press(RingOption.SMALLER)
        assertEquals("Smaller\n6 columns", list.viewRing.hint()!!.text)
        assertEquals(-1, list.viewRing.ring()!!.lit)
        finger.lift()
        settle()
        assertEquals("", list.viewRing.hint()!!.text)
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        assertTrue(list.viewRing.isOpen)
        assertEquals("Larger\n6→5 columns", list.hintOf(RingOption.LARGER))
        list.tap(RingOption.LARGER)
        assertEquals(5, prefs.view(Prefs.TAB_BROWSE).columns)
        assertEquals("Smaller\n5→6 columns", list.hintOf(RingOption.SMALLER))
    }

    @Test
    fun favoritesToggleSections() {
        prefs.ringOptions = RingOptions.DEFAULT
        val list = launch(tab = 1)
        list.openRing()
        assertEquals("Sections\nOn→Off", list.hintOf(RingOption.SECTIONS))
        list.tap(RingOption.SECTIONS)
        assertFalse(prefs.groupFavorites)
        assertEquals("Sections\nOff→On", list.hintOf(RingOption.SECTIONS))
        assertEquals(-1, list.viewRing.section(RingOption.FOLDERS_FIRST))
    }

    // ------------------------------------------------------------------ pressing, sliding, letting go

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun pressingHintsAndLettingGoRunsItThenTheNewValueShowsForAMoment() {
        val list = launch()
        list.openRing()
        val finger = list.press(RingOption.DETAIL)
        // Pressing alone changes nothing.
        assertEquals("Details\nComfortable→Dense", list.viewRing.hint()!!.text)
        assertTrue(list.lit(RingOption.DETAIL))
        idleFor(3000)
        assertEquals(DetailDisplay.COMFORTABLE, prefs.view(Prefs.TAB_BROWSE).detail)
        assertEquals("Details\nComfortable→Dense", list.viewRing.hint()!!.text)
        finger.lift()
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        assertEquals("Details\nDense", list.viewRing.hint()!!.text)
        assertEquals(-1, list.viewRing.ring()!!.lit)
        idleFor(ViewRingOverlay.DONE_MS - 100)
        assertEquals("Details\nDense", list.viewRing.hint()!!.text)
        idleFor(200)
        assertEquals("", list.viewRing.hint()!!.text)
        assertTrue(list.viewRing.isOpen)
    }

    @Test
    fun anotherPressTakesOverTheNewValuesMoment() {
        val list = launch()
        list.openRing()
        list.press(RingOption.DETAIL).lift()
        idleFor(1000)
        val finger = list.press(RingOption.DETAIL)
        assertEquals("Details\nDense→Hidden", list.viewRing.hint()!!.text)
        // The first tap's moment ends without hiding what the finger is on.
        idleFor(1000)
        assertEquals("Details\nDense→Hidden", list.viewRing.hint()!!.text)
        finger.lift()
        idleFor(1000)
        assertEquals("Details\nHidden", list.viewRing.hint()!!.text)
        idleFor(600)
        assertEquals("", list.viewRing.hint()!!.text)
    }

    @Test
    fun slidingOffCancelsAndSlidingOnTakesTheOtherSection() {
        for (left in listOf(false, true)) {
            prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.COMFORTABLE)
            val list = launchHanded(left)
            list.openRing()
            val finger = list.press(RingOption.LAYOUT)
            assertTrue(list.lit(RingOption.LAYOUT))
            // Off the ring, past its outer edge.
            val (hx, hy) = center(list.fab())
            val (x, y) = list.viewRing.centerOf(RingOption.LAYOUT)
            finger.moveTo(hx + (x - hx) * 2, hy + (y - hy) * 2)
            assertEquals("", list.viewRing.hint()!!.text)
            assertEquals(-1, list.viewRing.ring()!!.lit)
            finger.lift()
            settle()
            assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
            assertTrue(list.viewRing.isOpen)

            val other = list.press(RingOption.LAYOUT)
            list.viewRing.centerOf(RingOption.DETAIL).let { (dx, dy) -> other.moveTo(dx, dy) }
            assertTrue(list.lit(RingOption.DETAIL))
            assertEquals("Details\nComfortable→Dense", list.viewRing.hint()!!.text)
            other.lift()
            settle()
            assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
            assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
            list.viewRing.close(animate = false)
        }
    }

    @Test
    fun aPressTheSystemTakesAwayRunsNothing() {
        val list = launch()
        list.openRing()
        list.press(RingOption.LAYOUT).cancel()
        settle()
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        assertEquals("", list.viewRing.hint()!!.text)
        assertTrue(list.viewRing.isOpen)
    }

    /** Sends the window an event of several fingers, each an id and its place; [index] is the one it is about. */
    private fun ListActivity.fingers(action: Int, index: Int, vararg at: Pair<Int, Pair<Float, Float>>) {
        val t = SystemClock.uptimeMillis()
        val ids = Array(at.size) { i -> MotionEvent.PointerProperties().apply { id = at[i].first } }
        val places = Array(at.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = at[i].second.first
                y = at[i].second.second
            }
        }
        val e = MotionEvent.obtain(t, t, action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), at.size, ids, places, 0, 0, 1f, 1f, 0, 0, 0, 0)
        window.decorView.dispatchTouchEvent(e)
        e.recycle()
    }

    @Test
    fun ofTwoFingersTheFirstRunsItsSectionAndTheOtherNothing() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 5)
        val list = launch()
        list.openRing()
        val first = 0 to list.viewRing.centerOf(RingOption.DETAIL)
        val second = 1 to list.viewRing.centerOf(RingOption.SMALLER)
        list.fingers(MotionEvent.ACTION_DOWN, 0, first)
        list.fingers(MotionEvent.ACTION_POINTER_DOWN, 1, first, second)
        list.fingers(MotionEvent.ACTION_MOVE, 0, first, second)
        assertTrue(list.lit(RingOption.DETAIL))
        // The first lifts first.
        list.fingers(MotionEvent.ACTION_POINTER_UP, 0, first, second)
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        list.fingers(MotionEvent.ACTION_MOVE, 0, second)
        assertEquals("Details\nDense", list.viewRing.hint()!!.text)
        list.fingers(MotionEvent.ACTION_UP, 0, second)
        assertEquals(5, prefs.view(Prefs.TAB_BROWSE).columns)
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)

        // The other lifts first.
        list.fingers(MotionEvent.ACTION_DOWN, 0, first)
        list.fingers(MotionEvent.ACTION_POINTER_DOWN, 1, first, second)
        list.fingers(MotionEvent.ACTION_POINTER_UP, 1, first, second)
        assertTrue(list.lit(RingOption.DETAIL))
        list.fingers(MotionEvent.ACTION_UP, 0, first)
        assertEquals(DetailDisplay.HIDDEN, prefs.view(Prefs.TAB_BROWSE).detail)
        assertEquals(5, prefs.view(Prefs.TAB_BROWSE).columns)

        // The first off the ring as it lifts: nothing runs.
        list.fingers(MotionEvent.ACTION_DOWN, 0, first)
        list.fingers(MotionEvent.ACTION_POINTER_DOWN, 1, first, second)
        val off = 0 to center(list.viewRing.hub()!!)
        list.fingers(MotionEvent.ACTION_MOVE, 0, off, second)
        list.fingers(MotionEvent.ACTION_POINTER_UP, 0, off, second)
        list.fingers(MotionEvent.ACTION_UP, 0, second)
        assertEquals(DetailDisplay.HIDDEN, prefs.view(Prefs.TAB_BROWSE).detail)
        assertEquals(5, prefs.view(Prefs.TAB_BROWSE).columns)
        assertTrue(list.viewRing.isOpen)
    }

    @Test
    fun aTouchOnTheHintDoesNothing() {
        val list = launch()
        list.openRing()
        list.press(RingOption.DETAIL).lift()
        val (x, y) = center(list.viewRing.hint()!!)
        list.tapAt(x, y)
        assertTrue(list.viewRing.isOpen)
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        // Once it is gone, that place is outside the ring.
        idleFor(ViewRingOverlay.DONE_MS)
        list.tapAt(x, y)
        settle()
        assertFalse(list.viewRing.isOpen)
    }

    @Test
    fun backTheHubAndTheScrimClose() {
        val list = launch()
        list.openRing()
        @Suppress("DEPRECATION")
        list.onBackPressed()
        assertFalse(list.viewRing.isOpen)
        // Back closed only the ring: still in the same folder.
        assertFalse(list.isFinishing)

        list.openRing()
        list.viewRing.hub()!!.performClick()
        assertFalse(list.viewRing.isOpen)

        list.openRing()
        val scrim = list.viewRing.scrim()!!
        // Outside the ring, and between it and the hub.
        val (hx, hy) = center(list.fab())
        list.tapAt(hx - 300, hy - 300)
        settle()
        assertFalse(list.viewRing.isOpen)
        settle(300)
        assertNull(scrim.parent)
        list.openRing()
        list.tapAt(hx - 40, hy - 40)
        settle()
        assertFalse(list.viewRing.isOpen)
    }

    /** Taps the window at [x], [y] as a finger would. */
    private fun ListActivity.tapAt(x: Float, y: Float) {
        val t = android.os.SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(t, t + 50, action, x, y, 0)
            window.decorView.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    @Test
    fun aQuickTapAfterClosingDoesNotOpenTheBookUnderneath() {
        val list = launch()
        val rows = list.recycler()
        val (x, y) = center(rows.getChildAt(rows.childCount - 1))
        list.openRing()
        val scrim = list.viewRing.scrim()!!
        scrim.performClick()
        assertFalse(list.viewRing.isOpen)
        // Still fading out: the second tap lands on it.
        assertNotNull(scrim.parent)
        list.tapAt(x, y)
        settle(300)
        assertNull(scrim.parent)
        assertNull(shadowOf(list).nextStartedActivity)
        // Once gone, the same tap opens the book.
        list.tapAt(x, y)
        settle()
        assertNotNull(shadowOf(list).nextStartedActivity)
    }

    @Test
    fun aTapWhileTheRingStillGrowsRunsAtOnce() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 5)
        val list = launch()
        assertTrue(list.fab().performLongClick())
        settle()
        list.tap(RingOption.SMALLER)
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        settle(300)
        assertEquals(1f, list.viewRing.ring()!!.scaleX, 0.01f)
        assertEquals("Smaller\n6 columns", list.hintOf(RingOption.SMALLER))
    }

    @Test
    fun aRotatedOrRestyledScreenStartsWithoutTheRing() {
        val list = launch()
        val children = list.findViewById<ViewGroup>(android.R.id.content).childCount
        list.openRing()
        val finger = list.press(RingOption.DETAIL)
        controller.recreate()
        val again = controller.get()
        again.awaitListing()
        finger.lift()
        assertFalse(list.viewRing.isOpen)
        assertFalse(again.viewRing.isOpen)
        assertEquals(DetailDisplay.COMFORTABLE, prefs.view(Prefs.TAB_BROWSE).detail)
        // Nothing of the list stays hidden from services, and the ring opens as before.
        val host = again.findViewById<ViewGroup>(android.R.id.content)
        assertEquals(children, host.childCount)
        assertTrue(again.recycler().isImportantForAccessibility)
        again.openRing()
        again.tap(RingOption.DETAIL)
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
    }

    // ------------------------------------------------------------------ chosen in Settings

    private fun ListActivity.ringShows(): List<RingOption> = RingOption.entries.filter { viewRing.section(it) >= 0 }

    @Test
    fun byDefaultTheRingLeavesLayoutToTheButton() {
        prefs.ringOptions = RingOptions.DEFAULT
        val list = launch()
        list.openRing()
        assertEquals(listOf(RingOption.SMALLER, RingOption.LARGER, RingOption.DETAIL, RingOption.SORT, RingOption.FOLDERS_FIRST), list.ringShows())
        list.viewRing.close(animate = false)
        val history = launch(tab = 2)
        history.openRing()
        assertEquals(listOf(RingOption.SMALLER, RingOption.LARGER, RingOption.DETAIL, RingOption.SORT), history.ringShows())
    }

    @Test
    fun theRingShowsTheThreeToSixChosenInTheirOrder() {
        prefs.ringOptions = RingOptions.DEFAULT.moved(3, 0).with(RingOption.LARGER, false).with(RingOption.FOLDERS_FIRST, false)
        val list = launch()
        list.openRing()
        assertEquals(setOf(RingOption.SORT, RingOption.SMALLER, RingOption.DETAIL), list.ringShows().toSet())
        // In order from the top inward: the first highest.
        val tops = listOf(RingOption.SORT, RingOption.SMALLER, RingOption.DETAIL).map { list.viewRing.centerOf(it).second }
        assertEquals(tops.sorted(), tops)
        list.viewRing.close(animate = false)

        prefs.ringOptions = RingOptions.DEFAULT.with(RingOption.DETAIL, false).with(RingOption.FOLDERS_FIRST, false)
            .with(RingOption.LAYOUT, true).with(RingOption.TITLE_LINES, true)
        val favorites = launch(tab = 1)
        favorites.openRing()
        assertEquals(6, favorites.ringShows().size)
        assertEquals("Title display\n2 lines→Bounce", favorites.hintOf(RingOption.TITLE_LINES))
        favorites.tap(RingOption.TITLE_LINES)
        assertEquals(TitleDisplay.BOUNCE, prefs.titleDisplay)
        assertEquals("Title display\nBounce→Marquee", favorites.hintOf(RingOption.TITLE_LINES))
    }

    @Test
    fun theButtonsTapRunsTheChosenActionAndItsIconSaysSo() {
        prefs.fabTap = RingOption.SMALLER
        prefs.setGridColumns(Prefs.TAB_BROWSE, 5)
        val list = launch()
        val fab = list.fab()
        assertTrue(fab.contentDescription.toString().startsWith("Smaller: 5 columns, tap for 6 columns"))
        assertEquals(R.drawable.ic_zoom_out, shadowOf(fab.drawable).createdFromResId)
        assertEquals(255, fab.imageAlpha)
        assertNull(ViewCompat.getStateDescription(fab))
        fab.performClick()
        settle()
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        // At its end: grayed, TalkBack told so, and a tap changes nothing.
        assertEquals(R.drawable.ic_zoom_out, shadowOf(fab.drawable).createdFromResId)
        assertTrue(fab.imageAlpha < 128)
        assertEquals("At its end", ViewCompat.getStateDescription(fab).toString())
        fab.performClick()
        settle()
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        // Back to the layout toggle: its own icon, no state.
        prefs.fabTap = RingOption.LAYOUT
        val again = launch()
        assertEquals(R.drawable.ic_view_list, shadowOf(again.fab().drawable).createdFromResId)
        assertNull(ViewCompat.getStateDescription(again.fab()))
        // The long press still opens the ring.
        list.openRing()
    }

    @Test
    fun aTabOnlyTapActionTogglesTheLayoutElsewhere() {
        prefs.fabTap = RingOption.FOLDERS_FIRST
        val list = launch()
        list.fab().performClick()
        settle()
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).foldersFirst)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        val history = launch(tab = 2)
        assertEquals(history.getString(R.string.menu_grid), history.fab().contentDescription.toString())
        history.fab().performClick()
        settle()
        assertTrue(prefs.view(Prefs.TAB_HISTORY).grid)
    }

    @Test
    fun keysReachOnlyTheRingWhileItShows() {
        val list = launch(touch = false)
        val rows = list.recycler()
        val item = rows.getChildAt(rows.childCount - 1)
        list.openRing()
        assertSame(list.viewRing.ring(), list.window.decorView.findFocus())
        // The focused section hints as under a finger.
        assertTrue(list.lit(RingOption.LAYOUT))
        assertEquals("Layout\nGrid→List", list.viewRing.hint()!!.text)
        assertFalse(item.requestFocus())
        assertFalse(rows.hasFocus())
        list.viewRing.close(animate = false)
        assertTrue(list.fab().isFocused)
        assertTrue(item.requestFocus())
    }

    private fun ListActivity.key(code: Int, meta: Int = 0, action: Int? = null) {
        val t = SystemClock.uptimeMillis()
        for (a in action?.let(::listOf) ?: listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) window.decorView.dispatchKeyEvent(KeyEvent(t, t, a, code, 0, meta))
    }

    @Test
    fun keysMoveAlongTheRingAndRunItsOptions() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 6)
        for (left in listOf(false, true)) {
            prefs.leftHanded = left
            prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.COMFORTABLE)
            val list = launch(touch = false)
            settle()
            list.openRing()
            val inward = if (left) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            val outward = if (left) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            // Past Smaller, which is at its end.
            list.key(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(list.lit(RingOption.LARGER))
            list.key(inward)
            assertTrue(list.lit(RingOption.DETAIL))
            list.key(outward)
            assertTrue(list.lit(RingOption.LARGER))
            list.key(KeyEvent.KEYCODE_TAB)
            assertTrue(list.lit(RingOption.DETAIL))
            list.key(KeyEvent.KEYCODE_ENTER)
            assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
            assertEquals("Details\nDense", list.viewRing.hint()!!.text)
            idleFor(ViewRingOverlay.DONE_MS + 100)
            assertEquals("Details\nDense→Hidden", list.viewRing.hint()!!.text)
            // On past the end to the hub, and back.
            repeat(3) { list.key(KeyEvent.KEYCODE_TAB) }
            assertTrue(list.viewRing.hub()!!.isFocused)
            assertEquals("", list.viewRing.hint()!!.text)
            list.key(inward)
            assertTrue(list.lit(RingOption.FOLDERS_FIRST))
            list.key(KeyEvent.KEYCODE_TAB)
            list.key(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue(list.lit(RingOption.LAYOUT))
            list.key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
            assertTrue(list.viewRing.hub()!!.isFocused)
            list.key(KeyEvent.KEYCODE_ENTER)
            assertFalse(list.viewRing.isOpen)
            settle(300)
        }
    }

    @Test
    fun holdingEnterOnSortOpensTheSortPopup() {
        val list = launch(touch = false)
        list.openRing()
        repeat(5) { if (!list.lit(RingOption.SORT)) list.key(KeyEvent.KEYCODE_TAB) }
        assertTrue(list.lit(RingOption.SORT))
        list.key(KeyEvent.KEYCODE_ENTER, action = KeyEvent.ACTION_DOWN)
        idleFor(hold)
        assertFalse(list.viewRing.isOpen)
        list.key(KeyEvent.KEYCODE_ENTER, action = KeyEvent.ACTION_UP)
        settle()
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
    }

    /** How long Sort is held for its popup. */
    private val hold get() = ViewRingOverlay.holdMs()

    @Test
    fun holdingSortOpensTheSortPopupOnceItsHintCouldBeRead() {
        assertEquals(600L, hold)
        // No shorter than the system's own long press, where that is set longer.
        assertEquals(listOf(600L, 600L, 1500L), listOf(400, 600, 1500).map(ViewRingOverlay::holdMs))
        val list = launch()
        list.openRing()
        val finger = list.press(RingOption.SORT)
        idleFor(hold - 100)
        assertTrue(list.viewRing.isOpen)
        assertEquals("Sort\nName ↑→Name ↓", list.viewRing.hint()!!.text)
        idleFor(200)
        assertFalse(list.viewRing.isOpen)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
        finger.lift()
        settle()
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
    }

    @Test
    fun lettingGoOfSortBeforeThatFlipsIt() {
        val list = launch()
        list.openRing()
        val finger = list.press(RingOption.SORT)
        idleFor(hold - 100)
        finger.lift()
        idleFor(hold)
        assertTrue(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
        assertTrue(list.viewRing.isOpen)
        assertNull(ShadowDialog.getLatestDialog())
        // Slid onto from another section, it is held from then on.
        val other = list.press(RingOption.DETAIL)
        idleFor(hold)
        list.viewRing.centerOf(RingOption.SORT).let { (x, y) -> other.moveTo(x, y) }
        idleFor(hold - 100)
        assertTrue(list.viewRing.isOpen)
        idleFor(200)
        assertFalse(list.viewRing.isOpen)
    }

    @Test
    fun servicesFindEachSectionAsAButtonInOrder() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 6)
        val list = launch()
        list.openRing()
        val ring = list.viewRing.ring()!!
        val options = ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)
        val host = ring.accessibilityNodeProvider.createAccessibilityNodeInfo(View.NO_ID)!!
        assertEquals(options.size, host.childCount)
        assertEquals(options.indices.toList(), options.map(list.viewRing::section))
        for (o in options) assertEquals("android.widget.Button", list.nodeOf(o).className)
        assertEquals("Layout: Grid, tap for List", list.nodeOf(RingOption.LAYOUT).contentDescription)
        assertEquals("Larger: 6 columns, tap for 5 columns", list.nodeOf(RingOption.LARGER).contentDescription)
        assertEquals("Smaller: 6 columns", list.nodeOf(RingOption.SMALLER).contentDescription)
        assertFalse(list.nodeOf(RingOption.SMALLER).isEnabled)
        assertFalse(list.nodeOf(RingOption.SMALLER).isClickable)
        // Sort says what its long press does; the hint says nothing of its own.
        val long = list.nodeOf(RingOption.SORT).actionList.first { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        assertEquals(context.getString(R.string.view_ring_sort_more), long.label.toString())
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, list.viewRing.hint()!!.importantForAccessibility)

        val provider = ring.accessibilityNodeProvider
        assertTrue(provider.performAction(list.viewRing.section(RingOption.LARGER), AccessibilityNodeInfo.ACTION_CLICK, null))
        settle()
        assertEquals(5, prefs.view(Prefs.TAB_BROWSE).columns)
        assertEquals("Smaller: 5 columns, tap for 6 columns", list.nodeOf(RingOption.SMALLER).contentDescription)
        assertTrue(list.viewRing.isOpen)
        assertTrue(provider.performAction(list.viewRing.section(RingOption.SORT), AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        settle()
        assertFalse(list.viewRing.isOpen)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
    }

    @Test
    fun servicesHearTheNewValueAndTheClick() {
        shadowOf(context.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        val list = launch()
        list.openRing()
        val heard = ArrayList<Triple<Int, Int, String>>()
        list.viewRing.scrim()!!.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent): Boolean {
                heard += Triple(event.eventType, event.contentChangeTypes, event.contentDescription?.toString().orEmpty())
                return true
            }
        }
        val section = list.viewRing.section(RingOption.DETAIL)
        assertTrue(list.viewRing.ring()!!.accessibilityNodeProvider.performAction(section, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(
            listOf(
                Triple(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION, "Details: Dense, tap for Hidden"),
                Triple(AccessibilityEvent.TYPE_VIEW_CLICKED, 0, "Details: Dense, tap for Hidden")
            ),
            heard.filter { it.third.startsWith("Details") }
        )
    }

    @Test
    fun onlyTheGridListButtonOpensIt() {
        val list = launch()
        val rows = list.recycler()
        settle()
        rows.getChildAt(rows.childCount - 1).performLongClick()
        settle()
        assertTrue(list.selection.active)
        assertFalse(list.fab().performLongClick())
        assertFalse(list.viewRing.isOpen)
    }

    @Test
    fun talkBackNamesTheLongPress() {
        val list = launch()
        val info = AccessibilityNodeInfo.obtain()
        list.fab().onInitializeAccessibilityNodeInfo(info)
        val long = info.actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        assertEquals(context.getString(R.string.view_ring_open), long?.label?.toString())
    }

    // ------------------------------------------------------------------ dragging from the long press

    /** One finger on the window, down at [x], [y] until [lift]ed. */
    private class Finger(val list: ListActivity, var x: Float, var y: Float) {
        private val down = SystemClock.uptimeMillis()

        init {
            send(MotionEvent.ACTION_DOWN)
        }

        private fun send(action: Int) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            list.window.decorView.dispatchTouchEvent(e)
            e.recycle()
        }

        /** Slides to [tx], [ty] in a few moves. */
        fun moveTo(tx: Float, ty: Float, steps: Int = 6) {
            val fx = x
            val fy = y
            for (i in 1..steps) {
                x = fx + (tx - fx) * i / steps
                y = fy + (ty - fy) * i / steps
                send(MotionEvent.ACTION_MOVE)
            }
        }

        fun lift() = send(MotionEvent.ACTION_UP)

        /** The system takes the finger away. */
        fun cancel() = send(MotionEvent.ACTION_CANCEL)
    }

    private fun Finger.moveTo(option: RingOption) = list.viewRing.centerOf(option).let { (cx, cy) -> moveTo(cx, cy) }

    private val longPress get() = ViewConfiguration.getLongPressTimeout().toLong()

    /** Holds a finger on the grid/list button until the ring opens and has fanned out. */
    private fun ListActivity.pressAndHold(): Finger {
        val (x, y) = center(fab())
        val finger = Finger(this, x, y)
        settle(longPress)
        settle(300)
        assertTrue(viewRing.isOpen)
        assertTrue(viewRing.following)
        return finger
    }

    private fun launchHanded(left: Boolean): ListActivity {
        prefs.leftHanded = left
        return launch().also { settle() }
    }

    private fun ListActivity.columnsShown() = (recycler().layoutManager as GridLayoutManager).spanCount

    private fun liftingWhereTheLongPressFiredLeavesTheRingOpenForTaps(left: Boolean) {
        val list = launchHanded(left)
        val finger = list.pressAndHold()
        finger.lift()
        settle()
        assertTrue(list.viewRing.isOpen)
        assertFalse(list.viewRing.following)
        assertFalse(list.fab().isPressed)
        list.tap(RingOption.LAYOUT)
        assertFalse(prefs.view(Prefs.TAB_BROWSE).grid)
        assertTrue(list.viewRing.isOpen)
        // A long press on Sort still opens the Sort popup.
        list.press(RingOption.SORT)
        idleFor(hold)
        assertFalse(list.viewRing.isOpen)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
    }

    @Test
    fun liftingWhereTheLongPressFiredLeavesTheRingOpenForTaps() = liftingWhereTheLongPressFiredLeavesTheRingOpenForTaps(left = false)

    @Test
    fun liftingWhereTheLongPressFiredLeavesTheRingOpenForTapsLeftHanded() = liftingWhereTheLongPressFiredLeavesTheRingOpenForTaps(left = true)

    @Test
    fun aWiggleOnTheButtonStaysATap() {
        val list = launch()
        val finger = list.pressAndHold()
        val r = list.fab().width / 4f
        finger.moveTo(finger.x - r, finger.y - r)
        finger.lift()
        settle()
        assertTrue(list.viewRing.isOpen)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
    }

    private fun draggingToAButtonAndLiftingRunsItAndCloses(left: Boolean) {
        val list = launchHanded(left)
        val columns = prefs.view(Prefs.TAB_BROWSE).columns
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.LARGER)
        assertTrue(list.lit(RingOption.LARGER))
        finger.moveTo(RingOption.DETAIL)
        assertTrue(list.lit(RingOption.DETAIL))
        assertFalse(list.lit(RingOption.LARGER))
        finger.lift()
        settle()
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        // Only the button lifted on ran.
        assertEquals(columns, prefs.view(Prefs.TAB_BROWSE).columns)
        assertFalse(list.viewRing.isOpen)
        assertFalse(list.fab().isPressed)
    }

    @Test
    fun draggingToAButtonAndLiftingRunsItAndCloses() = draggingToAButtonAndLiftingRunsItAndCloses(left = false)

    @Test
    fun draggingToAButtonAndLiftingRunsItAndClosesLeftHanded() = draggingToAButtonAndLiftingRunsItAndCloses(left = true)

    private fun draggingBackToTheHubAndLiftingCancels(left: Boolean) {
        val list = launchHanded(left)
        val finger = list.pressAndHold()
        val (hx, hy) = center(list.fab())
        finger.moveTo(RingOption.LAYOUT)
        assertTrue(list.lit(RingOption.LAYOUT))
        finger.moveTo(hx + 2, hy - 2)
        assertFalse(list.lit(RingOption.LAYOUT))
        finger.lift()
        settle()
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        assertFalse(list.viewRing.isOpen)
    }

    @Test
    fun draggingBackToTheHubAndLiftingCancels() = draggingBackToTheHubAndLiftingCancels(left = false)

    @Test
    fun draggingBackToTheHubAndLiftingCancelsLeftHanded() = draggingBackToTheHubAndLiftingCancels(left = true)

    private fun farOutsideTheRingPicksByAngle(left: Boolean) {
        val list = launchHanded(left)
        val shown = list.columnsShown()
        val finger = list.pressAndHold()
        val (hx, hy) = center(list.fab())
        val (bx, by) = list.viewRing.centerOf(RingOption.LARGER)
        // Three times as far out as the button, along its direction: off the screen.
        finger.moveTo(hx + (bx - hx) * 3, hy + (by - hy) * 3)
        assertTrue(list.lit(RingOption.LARGER))
        finger.lift()
        settle()
        assertFalse(list.viewRing.isOpen)
        assertEquals(shown - 1, prefs.view(Prefs.TAB_BROWSE).columns)
    }

    @Test
    fun farOutsideTheRingPicksByAngle() = farOutsideTheRingPicksByAngle(left = false)

    @Test
    fun farOutsideTheRingPicksByAngleLeftHanded() = farOutsideTheRingPicksByAngle(left = true)

    @Test
    fun aGraySectionOnlySaysItsValue() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 6)
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.SMALLER)
        assertEquals(-1, list.viewRing.ring()!!.lit)
        assertEquals("Smaller\n6 columns", list.viewRing.hint()!!.text)
        finger.lift()
        settle()
        assertEquals(6, prefs.view(Prefs.TAB_BROWSE).columns)
        assertFalse(list.viewRing.isOpen)
    }

    @Test
    fun liftingOnSortFlipsItsDirection() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.SORT)
        finger.lift()
        settle()
        assertTrue(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
        assertFalse(list.viewRing.isOpen)
        assertNull(ShadowDialog.getLatestDialog())
    }

    @Test
    fun lingeringOnSortOpensTheSortPopup() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.SORT)
        settle(hold)
        assertFalse(list.viewRing.isOpen)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
        // Moving on and lifting afterward change nothing.
        finger.moveTo(finger.x - 50, finger.y)
        finger.lift()
        settle()
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
    }

    @Test
    fun passingOverSortWithoutLingeringOpensNothing() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.SORT)
        // Less than the linger, with no idling that runs animations to their end.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(hold / 2))
        assertTrue(list.viewRing.isOpen)
        finger.moveTo(RingOption.DETAIL)
        settle(hold)
        assertTrue(list.viewRing.isOpen)
        assertNull(ShadowDialog.getLatestDialog())
        finger.lift()
        settle()
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
    }

    @Test
    fun movingOnWithinSortKeepsItFromLingering() {
        val list = launch()
        val finger = list.pressAndHold()
        val (hx, hy) = center(list.fab())
        val (sx, sy) = list.viewRing.centerOf(RingOption.SORT)
        finger.moveTo(sx, sy)
        val slop = ViewConfiguration.get(list).scaledTouchSlop
        val step = 2f * slop / hypot(sx - hx, sy - hy)
        // Outward along Sort's direction, past the slop every tenth of a second, for twice the linger.
        for (i in 1..(2 * hold / 100).toInt()) {
            finger.moveTo(hx + (sx - hx) * (1 + i * step), hy + (sy - hy) * (1 + i * step), steps = 1)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
        assertTrue(list.viewRing.isOpen)
        assertNull(ShadowDialog.getLatestDialog())
        // Within the slop, it lingers.
        finger.moveTo(finger.x + slop / 2f, finger.y, steps = 1)
        settle(hold)
        assertFalse(list.viewRing.isOpen)
        assertTrue((ShadowDialog.getLatestDialog() as AlertDialog).isShowing)
    }

    @Test
    fun aCancelWhileDraggingClosesWithoutRunning() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.LAYOUT)
        finger.cancel()
        settle()
        assertFalse(list.viewRing.isOpen)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        // Before any drag, a cancel leaves the ring open for taps.
        settle(300)
        val again = list.pressAndHold()
        again.cancel()
        settle()
        assertTrue(list.viewRing.isOpen)
        assertFalse(list.viewRing.following)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
    }

    @Test
    fun stoppingMidDragOnSortOpensNoPopupLater() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.SORT)
        controller.pause().stop()
        assertFalse(list.viewRing.isOpen)
        settle(hold)
        assertNull(ShadowDialog.getLatestDialog())
        finger.lift()
        settle()
        assertFalse(prefs.sort(Prefs.TAB_BROWSE).by.flipped)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
    }

    @Test
    fun layingTheRingOutAgainLetsGoOfTheFinger() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.LAYOUT)
        val others = ViewRing.options(Prefs.TAB_FAVORITES).map { ViewRingOverlay.Item(it, R.drawable.ic_sort, "Name", listOf("Value"), listOf("Other")) }
        list.viewRing.refresh(others)
        assertFalse(list.viewRing.following)
        assertEquals(-1, list.viewRing.ring()!!.lit)
        finger.moveTo(RingOption.SECTIONS)
        finger.lift()
        settle()
        // Neither the ring nor the grid/list button took the lift.
        assertTrue(list.viewRing.isOpen)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        assertTrue(prefs.groupFavorites)
    }

    @Test
    fun liftingOnTheHubAfterADragIsNoTapOnTheButton() {
        val list = launch()
        val finger = list.pressAndHold()
        val (hx, hy) = center(list.fab())
        finger.moveTo(RingOption.DETAIL)
        finger.moveTo(hx, hy)
        finger.lift()
        settle()
        assertFalse(list.viewRing.isOpen)
        // The grid/list button's own tap would have switched to a list.
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        assertTrue(list.recycler().layoutManager is GridLayoutManager)
        assertFalse(list.fab().isPressed)
    }

    @Test
    fun everyChangeOfSectionTicksWithinTheSystemSetting() {
        val list = launch()
        val finger = list.pressAndHold()
        val hub = shadowOf(list.viewRing.hub()!!)
        assertEquals(-1, hub.lastHapticFeedbackPerformed())
        finger.moveTo(RingOption.LARGER)
        // Robolectric records only the call without flags, the one the system setting governs.
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, hub.lastHapticFeedbackPerformed())
        finger.moveTo(RingOption.SORT)
        settle(hold)
        assertEquals(HapticFeedbackConstants.LONG_PRESS, hub.lastHapticFeedbackPerformed())
    }

    @Test
    fun aDragFarTowardTheHintPushesItAheadToTheTop() {
        val list = launch()
        val finger = list.pressAndHold()
        val hint = list.viewRing.hint()!!
        val plan = list.viewRing.plan()!!
        val (hx, hy) = center(list.fab())
        finger.moveTo(RingOption.LAYOUT)
        assertEquals(0f, hint.translationY, 0.01f)
        val (lx, _) = list.viewRing.centerOf(RingOption.LAYOUT)
        val bottom = hy + plan.hint.box.bottom
        finger.moveTo(lx, bottom)
        assertEquals(-RingPlan.CLEAR_DP, hint.translationY, 1f)
        finger.moveTo(lx, list.bars.top.toFloat())
        assertEquals("Layout\nGrid→List", hint.text)
        val top = IntArray(2).also { hint.getLocationInWindow(it) }[1] + plan.hint.box.height - 56
        assertTrue("$top", top >= 0)
        finger.moveTo(hx, hy)
        assertEquals("", hint.text)
        assertEquals(0f, hint.translationY, 0.01f)
        finger.lift()
    }

    @Test
    fun aSecondFingerOnTheRingDoesNothingWhileTheFirstDrags() {
        val list = launch()
        val finger = list.pressAndHold()
        finger.moveTo(RingOption.DETAIL)
        val (x, y) = plainCenter(list, RingOption.LAYOUT)
        val t = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(t, t, action, x, y, 0).let {
            assertTrue(list.viewRing.ring()!!.dispatchTouchEvent(it))
            it.recycle()
        }
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        assertTrue(list.lit(RingOption.DETAIL))
        finger.lift()
        settle()
        assertEquals(DetailDisplay.DENSE, prefs.view(Prefs.TAB_BROWSE).detail)
    }

    /** The middle of [option]'s section in the ring's own view. */
    private fun plainCenter(list: ListActivity, option: RingOption): Pair<Float, Float> {
        val ring = list.viewRing.ring()!!
        val (x, y) = list.viewRing.plan()!!.shape.center(list.viewRing.section(option))
        return (ring.width / 2f + x) to (ring.height / 2f + y)
    }

    @Test
    fun aSectionLitWhileTheRingGrowsStaysLit() {
        val list = launch()
        // Frames only as the clock moves, so animations show their middle.
        ShadowChoreographer.setPaused(true)
        val looper = shadowOf(Looper.getMainLooper())
        val (x, y) = center(list.fab())
        val finger = Finger(list, x, y)
        var waited = 0L
        while (!list.viewRing.isOpen && waited < 2 * longPress) {
            looper.idleFor(Duration.ofMillis(10))
            waited += 10
        }
        assertTrue(list.viewRing.isOpen)
        val ring = list.viewRing.ring()!!
        assertTrue("${ring.scaleX}", ring.scaleX < 1f)
        finger.moveTo(RingOption.LARGER)
        assertTrue(list.lit(RingOption.LARGER))
        repeat(20) { looper.idleFor(Duration.ofMillis(16)) }
        assertEquals(1f, ring.scaleX, 0.01f)
        assertTrue(list.lit(RingOption.LARGER))
        finger.lift()
    }
}
