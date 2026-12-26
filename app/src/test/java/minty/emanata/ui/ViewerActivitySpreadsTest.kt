package minty.emanata.ui

import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.drawable.BitmapDrawable
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.data.Bookmark
import minty.emanata.data.InsertedPages
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.SpreadDisplay
import minty.emanata.data.SpreadOverrides
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.meta.EmbedChoices
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorBuilder
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensorManager
import java.io.File
import java.time.Duration

/** Paged reading laid out by the spread engine: pairs by page number, and spreads split or whole. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivitySpreadsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File

    private val portrait = TestImages.png(26, 40)
    private val wide = TestImages.png(52, 40)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        // The screen turns for wide pages here ("Change orientation"); ViewerActivityWideImageTest covers "Rotate image".
        prefs.widePages = WidePages.ORIENTATION
        dir = tmp.newFolder("shelf")
    }

    /** A book of [names] (`.png` added), wide where [wideNames] says. */
    private fun book(names: List<String>, wideNames: Set<String> = emptySet()): File =
        Fixtures.zip(File(dir, "Tale 001.cbz"), *names.map { Fixtures.entry("$it.png", if (it in wideNames) wide else portrait) }.toTypedArray())

    /** Like [book], as a 7z archive: solid, so its page sizes are not read ahead. */
    private fun solidBook(names: List<String>, wideNames: Set<String> = emptySet()): File =
        Fixtures.sevenZip(File(dir, "Tale 001.cb7"), *names.map { Fixtures.entry("$it.png", if (it in wideNames) wide else portrait) }.toTypedArray())

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(book: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    /** Waits for the reader to have read and stored the open book's page sizes, and laid the book out with them. */
    private fun ViewerActivity.sizesRead() = idleUntil("the page sizes read and laid out") {
        File(context.cacheDir, "page-sizes-by-id").listFiles()?.any { it.name.endsWith(".bin") } == true && openSettled()
    }

    private fun ViewerActivity.items() = findViewById<ViewPager2>(R.id.viewer_pager).adapter!!.itemCount

    private fun ViewerActivity.indicator() = findViewById<TextView>(R.id.viewer_page_text).text.toString()

    private fun ViewerActivity.next() {
        findViewById<View>(R.id.btn_next_page).performClick()
        idle()
    }

    private fun numbered(from: Int, to: Int) = (from..to).map { "Tale 001-%03d".format(it) }

    @Test
    fun twoPagesPairWhereALetterJoinsChapterAndPage() {
        prefs.twoPage = TwoPage.ON
        val viewer = launch(book((1..8).map { "E06P%02d".format(it) }))
        assertEquals("[1] [2|3] [4|5] [6|7] [8]", 5, viewer.items())
    }

    @Test
    fun twoPagesPairByPageNumberAroundAFilenameSpread() {
        prefs.twoPage = TwoPage.ON
        val names = numbered(0, 5) + "Tale 001-006-007" + numbered(8, 11)
        val viewer = launch(book(names))
        // [000] [001] [002|003] [004|005] [006-007] [008|009] [010|011]: the spread votes even.
        assertEquals(7, viewer.items())
        repeat(4) { viewer.next() }
        assertEquals("7 / 11", viewer.indicator())
        viewer.next()
        assertEquals("8 / 11", viewer.indicator())
    }

    @Test
    fun twoPagesAtTheEndAreKeptAsTheLastPage() {
        prefs.twoPage = TwoPage.ON
        val book = book(numbered(0, 8))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 4)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        viewer.sizesRead()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        while (pager.currentItem < viewer.items() - 1) viewer.next()
        // The page named is the first of the two.
        assertEquals("8 / 9", viewer.indicator())
        controller.pause().stop()
        val item = Library(context).historyFor(bookId(book))!!
        assertEquals(listOf(8, 9, 0), listOf(item.page, item.total, item.place))
    }

    @Test
    fun aBookLeftAtTheFirstHalfOfItsLastPageOpensThereAgain() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.widePages = WidePages.NOTHING
        prefs.resumeMode = ResumeMode.YES
        val book = book(numbered(1, 6), setOf("Tale 001-006"))
        fun open(turns: Int): String {
            val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
            val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
            val viewer = controller.get()
            idleUntil("the wide page split") { viewer.findViewById<ViewPager2>(R.id.viewer_pager).adapter?.itemCount == 7 }
            viewer.sizesRead()
            val opened = viewer.indicator()
            repeat(turns) { viewer.next() }
            controller.pause().stop().destroy()
            return opened
        }
        assertEquals("1 / 7", open(5))
        assertFalse(Library(context).isRead(bookId(book)))
        assertEquals("6 / 7", open(1))
        // Left at its second half, it starts over.
        assertTrue(Library(context).isRead(bookId(book)))
        assertEquals("1 / 7", open(0))
    }

    @Test
    fun theFirstPageStandsAloneEvenWhenWide() {
        prefs.twoPage = TwoPage.ON
        val names = (1..8).map { "Tale %02d".format(it) }
        val viewer = launch(book(names, setOf("Tale 01")))
        assertEquals(5, viewer.items())
        viewer.next()
        assertEquals("2 / 8", viewer.indicator())
    }

    @Test
    fun openingOnAWidePageSplitsItFromTheFirstLayout() {
        prefs.spreads = SpreadDisplay.SPLIT
        // Battery saver holds the size scans back: only the sizes read at opening are known.
        prefs.saverScans = true
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        val book = book(numbered(1, 10), setOf("Tale 001-005"))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 4)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        idleUntil("the first layout") { pager.adapter != null && viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        assertEquals(11, viewer.items())
        assertEquals("5 / 11", viewer.indicator())
    }

    @Test
    fun openingOnTwoWidePagesSplitsBoth() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.saverScans = true
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        val viewer = openAt(book(numbered(1, 10), setOf("Tale 001-005", "Tale 001-006")), 4)
        assertEquals(12, viewer.items())
        assertEquals("5 / 12", viewer.indicator())
    }

    @Test
    fun openingALandscapeBookShowsWholePages() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.saverScans = true
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        val names = numbered(1, 10)
        val viewer = openAt(book(names, names.toSet()), 4)
        assertEquals(10, viewer.items())
        assertEquals("5 / 10", viewer.indicator())
    }

    /** The reader opened on [book] at page [page] once its first layout settles. */
    private fun openAt(book: File, page: Int): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, page)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        idleUntil("the first layout") { pager.adapter != null && viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        return viewer
    }

    @Test
    fun splitShowsAWidePageAsTwoNumberedPages() {
        prefs.spreads = SpreadDisplay.SPLIT
        val viewer = launch(book(numbered(1, 10), setOf("Tale 001-005")))
        // The sizes are read after the book shows, then the wide page takes two screens.
        idleUntil("the wide page split") { viewer.items() == 11 }
        assertEquals(11, viewer.items())
        repeat(4) { viewer.next() }
        assertEquals("5 / 11", viewer.indicator())
        viewer.next()
        assertEquals("6 / 11", viewer.indicator())
        viewer.next()
        assertEquals("7 / 11", viewer.indicator())
    }

    @Test
    fun mergeShowsAWidePageWhole() {
        prefs.spreads = SpreadDisplay.MERGE
        val viewer = launch(book(numbered(1, 10), setOf("Tale 001-005")))
        viewer.sizesRead()
        assertEquals(10, viewer.items())
    }

    @Test
    fun theSheetSwitchesSpreadsBetweenSplitAndMerge() {
        val viewer = launch(book(numbered(1, 10), setOf("Tale 001-005")))
        ReaderSheet(viewer).tap(R.id.btn_spreads_split)
        idleUntil("the wide page split") { viewer.items() == 11 }
        assertEquals(SpreadDisplay.SPLIT, prefs.spreads)
        assertEquals(11, viewer.items())
        ReaderSheet(viewer).tap(R.id.btn_spreads_merge)
        assertEquals(10, viewer.items())
    }

    private fun pages(count: Int) = (1..count).map { "Tale %02d".format(it) }

    /** The open book's screens, as the page numbers each shows: `[1][2 3][4 5]`. Leaves the reader on its first screen. */
    private fun ViewerActivity.screens(): String {
        fun first() = indicator().substringBefore(" / ").trim().toInt()
        repeat(items()) {
            if (first() > 1) {
                findViewById<View>(R.id.btn_prev_page).performClick()
                idle()
            }
        }
        val starts = ArrayList<Int>()
        repeat(items()) {
            if (it > 0) next()
            starts += first()
        }
        val count = indicator().substringAfter(" / ").trim().toInt()
        repeat(items()) {
            findViewById<View>(R.id.btn_prev_page).performClick()
            idle()
        }
        return starts.indices.joinToString("") { i -> (starts[i] until (starts.getOrNull(i + 1) ?: (count + 1))).joinToString(" ", "[", "]") }
    }

    @Test
    fun firstPageAloneForThisBookPairsTheFirstPageOrNot() {
        prefs.twoPage = TwoPage.ON
        val book = book(pages(8))
        val viewer = launch(book)
        assertEquals("[1][2 3][4 5][6 7][8]", viewer.screens())
        val sheet = ReaderSheet(viewer)
        val switch = sheet.view<MaterialSwitch>(R.id.sheet_first_alone)
        assertTrue(switch.isEnabled)
        assertTrue(switch.isChecked)
        sheet.tap(R.id.sheet_first_alone)
        assertEquals("[1 2][3 4][5 6][7 8]", viewer.screens())
        assertFalse(switch.isChecked)
        val library = Library(context)
        assertEquals(false, library.firstPageAlone(bookId(book)))
        // Kept as the book's own value, not as a choice on its pages; embedded with its spread choices.
        assertEquals(SpreadOverrides(), library.spreadOverrides(bookId(book)))
        assertEquals(false, EmbedChoices.of(library, bookId(book), null, pages(8).map { "$it.png" }).firstAlone)
        sheet.tap(R.id.sheet_first_alone)
        assertEquals("[1][2 3][4 5][6 7][8]", viewer.screens())
        // Changed once, it stays the book's own even when it matches the setting, which stays as it was.
        assertEquals(true, Library(context).firstPageAlone(bookId(book)))
        assertTrue(prefs.coverAlone)
    }

    @Test
    fun theSwitchOffPairsAnUnnumberedFirstPage() {
        prefs.twoPage = TwoPage.ON
        val viewer = launch(book(listOf("Tale - cover") + (1..7).map { "Tale - p%02d".format(it) }))
        assertEquals("[1][2 3][4 5][6 7][8]", viewer.screens())
        ReaderSheet(viewer).tap(R.id.sheet_first_alone)
        assertEquals("[1 2][3 4][5 6][7 8]", viewer.screens())
    }

    @Test
    fun theSwitchOffPairsTheFirstPageWhateverASpreadSays() {
        prefs.twoPage = TwoPage.ON
        // The spread 005-006 votes odd left pages: 001 pairs with 002.
        val viewer = launch(book(numbered(0, 4) + "Tale 001-005-006" + numbered(7, 10)))
        assertEquals("[1][2 3][4 5][6][7 8][9 10]", viewer.screens())
        ReaderSheet(viewer).tap(R.id.sheet_first_alone)
        assertEquals("[1 2][3][4 5][6][7 8][9 10]", viewer.screens())
        ReaderSheet(viewer).tap(R.id.sheet_first_alone)
        assertEquals("[1][2 3][4 5][6][7 8][9 10]", viewer.screens())
    }

    @Test
    fun aBookStartsAtTheSettingAndKeepsItsOwnValueOnceChanged() {
        prefs.twoPage = TwoPage.ON
        prefs.coverAlone = false
        val own = book(pages(8))
        Library(context).setFirstPageAlone(ref(own), true)
        val viewer = launch(own)
        assertEquals("[1][2 3][4 5][6 7][8]", viewer.screens())
        assertTrue(ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_first_alone).isChecked)
        // Other pages: another book ID.
        val other = Fixtures.zip(File(dir, "Tale 002.cbz"), *(1..8).map { Fixtures.entry("Tale 2-%02d.png".format(it), portrait) }.toTypedArray())
        val following = launch(other)
        assertEquals("[1 2][3 4][5 6][7 8]", following.screens())
        assertFalse(ReaderSheet(following).view<MaterialSwitch>(R.id.sheet_first_alone).isChecked)
        assertEquals(null, Library(context).firstPageAlone(bookId(other)))
    }

    @Test
    fun theSettingChangedWhileReadingMovesOnlyBooksFollowingIt() {
        prefs.twoPage = TwoPage.ON
        val viewer = launch(book(pages(8)))
        prefs.coverAlone = false
        idleUntil("the pairs redone") { viewer.items() == 4 }
        assertFalse(ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_first_alone).isChecked)
        ReaderSheet(viewer).tap(R.id.sheet_first_alone)
        assertEquals(5, viewer.items())
        // A book with its own value is not laid out again: its adapter stays.
        val adapter = viewer.findViewById<ViewPager2>(R.id.viewer_pager).adapter
        prefs.coverAlone = true
        idle()
        assertTrue(adapter === viewer.findViewById<ViewPager2>(R.id.viewer_pager).adapter)
        prefs.coverAlone = false
        idle()
        assertEquals(5, viewer.items())
        assertTrue(adapter === viewer.findViewById<ViewPager2>(R.id.viewer_pager).adapter)
    }

    @Test
    fun showAloneAndPairWithNextStillWorkAfterTheFirstPage() {
        prefs.twoPage = TwoPage.ON
        val book = book(pages(8))
        Library(context).setFirstPageAlone(ref(book), false)
        Library(context).setSpreadOverrides(ref(book), SpreadOverrides(alone = setOf(2)))
        assertEquals("[1 2][3][4 5][6 7][8]", launch(book).screens())
        Library(context).setSpreadOverrides(ref(book), SpreadOverrides(paired = setOf(1)))
        Library(context).setFirstPageAlone(ref(book), true)
        assertEquals("[1][2 3][4 5][6 7][8]", launch(book).screens())
        Library(context).setSpreadOverrides(ref(book), SpreadOverrides(paired = setOf(2)))
        assertEquals("[1][2][3 4][5 6][7 8]", launch(book).screens())
    }

    @Test
    fun theBooksOwnValueOutlivesARotation() {
        prefs.twoPage = TwoPage.ON
        val book = book(pages(8))
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        idleUntil("the book open") { controller.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        ReaderSheet(controller.get()).tap(R.id.sheet_first_alone).dialog.dismiss()
        RuntimeEnvironment.setQualifiers("land")
        try {
            controller.recreate()
            val viewer = controller.get()
            idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
            assertEquals("[1 2][3 4][5 6][7 8]", viewer.screens())
            assertFalse(ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_first_alone).isChecked)
        } finally {
            RuntimeEnvironment.setQualifiers("port")
        }
    }

    @Test
    fun firstPageAloneIsOffWhereNoPagesPair() {
        prefs.twoPage = TwoPage.ON
        val landscape = launch(book(pages(6), pages(6).toSet()))
        landscape.sizesRead()
        assertFalse(ReaderSheet(landscape).view<MaterialSwitch>(R.id.sheet_first_alone).isEnabled)
        prefs.twoPage = TwoPage.OFF
        val onePage = launch(Fixtures.zip(File(dir, "Tale 002.cbz"), *pages(6).map { Fixtures.entry("$it.png", portrait) }.toTypedArray()))
        assertFalse(ReaderSheet(onePage).view<MaterialSwitch>(R.id.sheet_first_alone).isEnabled)
    }

    @Test
    fun aWidePageTurnsTheScreenToLandscapeUntilTheNextPage() {
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        // The wide page is known once the sizes are read.
        viewer.sizesRead()
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
    }

    @Test
    fun aSwipeToAWidePageTurnsTheScreenOnceItSettles() {
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        viewer.next()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        var selected: Pair<Int, Int>? = null
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                selected = pager.scrollState to viewer.requestedOrientation
            }
        })
        // Negative drags go forward, the other way in right-to-left layouts.
        val forward = if (pager.layoutDirection == View.LAYOUT_DIRECTION_RTL) 1f else -1f
        pager.beginFakeDrag()
        repeat(6) { pager.fakeDragBy(forward * pager.width / 10f) }
        pager.endFakeDrag()
        repeat(100) { if (pager.scrollState != ViewPager2.SCROLL_STATE_IDLE) idleFor(20) }
        assertEquals(ViewPager2.SCROLL_STATE_SETTLING to ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, selected)
        assertEquals("3 / 6", viewer.indicator())
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
    }

    @Test
    fun widePagesDoingNothingLeaveTheScreenAlone() {
        prefs.widePages = WidePages.NOTHING
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
    }

    @Test
    fun splitHalvesNeedNoTurn() {
        prefs.spreads = SpreadDisplay.SPLIT
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        idleUntil("the wide page split") { viewer.items() == 7 }
        repeat(3) {
            viewer.next()
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        }
    }

    @Test
    fun aWideFirstPageTurnsTheScreenOnceItsSizeIsRead() {
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-001")))
        viewer.sizesRead()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
    }

    /** Turns the screen to [qualifier] (`land` or `port`), as the system does after a request. */
    private fun ViewerActivity.turn(qualifier: String) {
        RuntimeEnvironment.setQualifiers(qualifier)
        onConfigurationChanged(resources.configuration)
        idle()
    }

    /** Gives the device an accelerometer, as the reader's sensor watch finds it. */
    private fun accelerometer(): ShadowSensorManager =
        shadowOf(context.getSystemService(Context.SENSOR_SERVICE) as SensorManager).apply {
            addSensor(accelerometerSensor())
        }

    private fun accelerometerSensor() = SensorBuilder.newBuilder().setType(Sensor.TYPE_ACCELEROMETER).build()

    /** Gravity along the device's [x], [y] and [z] axes: (0, 9.8, 0) upright, (0, 0, 9.8) lying flat. */
    private fun ShadowSensorManager.gravity(x: Float, y: Float, z: Float) {
        sendSensorEventToListeners(SensorEventBuilder.newBuilder(accelerometerSensor(), floatArrayOf(x, y, z)).build())
        idle()
    }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun lyingFlatThePortraitTurnedFromComesBackAndStaysUntilPickedUp() {
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        assertEquals(1, sensors.listeners.size)
        sensors.gravity(0f, 0f, 9.8f)
        viewer.turn("land")
        viewer.next()
        // Flat, the sensor would leave the screen in landscape: portrait comes back explicitly.
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, viewer.requestedOrientation)
        viewer.turn("port")
        sensors.gravity(0.2f, 0.1f, 9.8f)
        idleFor(2_000)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, viewer.requestedOrientation)
        // Picked up: once the sensor settles, it decides again, and is let go.
        sensors.gravity(0f, 9.8f, 0f)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, viewer.requestedOrientation)
        idleFor(500)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
    }

    @Test
    fun aPortraitKeptLyingFlatDoesNotUndoALaterRotateImageLock() {
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        sensors.gravity(0f, 0f, 9.8f)
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, viewer.requestedOrientation)
        viewer.turn("port")
        // Switched to "Rotate image" and back on the wide page: drawn turned, the screen locked.
        prefs.widePages = WidePages.IMAGE
        idleFor(100)
        viewer.findViewById<View>(R.id.btn_prev_page).performClick()
        idle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, viewer.requestedOrientation)
        // Picked up: the kept portrait is let go, but the lock stays.
        sensors.gravity(0f, 9.8f, 0f)
        idleFor(500)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, viewer.requestedOrientation)
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
    }

    @Test
    fun heldUpTheSensorTakesOverAtOnce() {
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        // Held in landscape for the spread.
        sensors.gravity(9.8f, 0f, 0f)
        idleFor(500)
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
    }

    @Test
    fun theSensorIsReadOnlyWhileTurnedAndShown() {
        val sensors = accelerometer()
        val controller = Robolectric.buildActivity(
            ViewerActivity::class.java,
            Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book(numbered(1, 6), setOf("Tale 001-002")).absolutePath)
        ).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        viewer.sizesRead()
        assertTrue(sensors.listeners.isEmpty())
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        assertEquals(1, sensors.listeners.size)
        controller.pause().stop()
        assertTrue(sensors.listeners.isEmpty())
        controller.start().resume()
        assertEquals(1, sensors.listeners.size)
    }

    @Test
    fun aStillDeviceShownAgainHandsBackOnceItsReadingRepeats() {
        val sensors = accelerometer()
        val controller = Robolectric.buildActivity(
            ViewerActivity::class.java,
            Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book(numbered(1, 6), setOf("Tale 001-002")).absolutePath)
        ).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        viewer.sizesRead()
        viewer.next()
        // Standing still in landscape for the spread.
        sensors.gravity(9.8f, 0f, 0f)
        idleFor(500)
        viewer.turn("land")
        controller.pause().stop()
        controller.start().resume()
        // The same reading as before it stopped: still enough to tell the way up.
        sensors.gravity(9.8f, 0f, 0f)
        idleFor(500)
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
    }

    @Test
    fun keptOverAStopTheSensorStillLetsGo() {
        val sensors = accelerometer()
        val controller = Robolectric.buildActivity(
            ViewerActivity::class.java,
            Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book(numbered(1, 6), setOf("Tale 001-002")).absolutePath)
        ).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        viewer.sizesRead()
        viewer.next()
        sensors.gravity(0f, 0f, 9.8f)
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, viewer.requestedOrientation)
        controller.pause().stop()
        assertTrue(sensors.listeners.isEmpty())
        controller.start().resume()
        assertEquals(1, sensors.listeners.size)
        sensors.gravity(0f, 9.8f, 0f)
        idleFor(500)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
    }

    @Test
    fun reclinedAsFarAsTheSystemStillTurnsTheSensorTakesOver() {
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        // Lying back 64 degrees from upright, in landscape: past where orientation events give up.
        sensors.gravity(9.8f * 0.438f, 0f, 9.8f * 0.899f)
        idleFor(500)
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
    }

    @Test
    fun withAutoRotateOffTheLockComesBackWithoutTheSensor() {
        android.provider.Settings.System.putInt(context.contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0)
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        assertTrue(sensors.listeners.isEmpty())
    }

    @Test
    fun lyingFlatUpsideDownTheReversePortraitComesBack() {
        @Suppress("DEPRECATION")
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        shadowOf(display).setRotation(android.view.Surface.ROTATION_180)
        val sensors = accelerometer()
        val viewer = launch(book(numbered(1, 6), setOf("Tale 001-003")))
        viewer.sizesRead()
        repeat(2) { viewer.next() }
        sensors.gravity(0f, 0f, 9.8f)
        shadowOf(display).setRotation(android.view.Surface.ROTATION_90)
        viewer.turn("land")
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT, viewer.requestedOrientation)
    }

    @Test
    fun landscapeOnlyKeepsOnePageAScreenWhileTurnedForAWidePage() {
        prefs.twoPage = TwoPage.LANDSCAPE
        val viewer = launch(book(numbered(1, 8), setOf("Tale 001-003")))
        viewer.sizesRead()
        assertEquals(8, viewer.items())
        repeat(2) { viewer.next() }
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        viewer.turn("land")
        // Turned for the wide page alone: still one page a screen, not pairs.
        assertEquals(8, viewer.items())
        assertEquals("3 / 8", viewer.indicator())
        viewer.next()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
        viewer.turn("port")
        assertEquals(8, viewer.items())
        assertEquals("4 / 8", viewer.indicator())
        viewer.next()
        assertEquals("5 / 8", viewer.indicator())
    }

    @Test
    fun landscapeOnlyPairsAfterATurnTheReaderMakes() {
        prefs.twoPage = TwoPage.LANDSCAPE
        val viewer = launch(book(numbered(1, 8)))
        viewer.sizesRead()
        viewer.turn("land")
        assertTrue(viewer.items() < 8)
        viewer.turn("port")
    }

    @Test
    fun aRecreatedReaderKeepsTheOrientationTheReaderPicked() {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book(numbered(1, 6)).absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        idleUntil("the book open") { controller.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        ReaderSheet(controller.get()).tap(R.id.btn_orient_portrait).dialog.dismiss()
        controller.recreate()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        val group = ReaderSheet(viewer).view<MaterialButtonToggleGroup>(R.id.sheet_orientation)
        assertEquals(R.id.btn_orient_portrait, group.checkedButtonId)
    }

    @Test
    fun spreadsSplitOrMergeIsOffInTwoPageReading() {
        prefs.twoPage = TwoPage.ON
        val sheet = ReaderSheet(launch(book(numbered(1, 6))))
        assertFalse(sheet.view<View>(R.id.btn_spreads_split).isEnabled)
        assertFalse(sheet.view<View>(R.id.btn_spreads_merge).isEnabled)
        assertTrue(sheet.view<View>(R.id.btn_two_off).isEnabled)
        sheet.tap(R.id.btn_two_off)
        assertTrue(sheet.view<View>(R.id.btn_spreads_split).isEnabled)
    }

    @Test
    fun aSolidBookLearnsAWidePageAsItLoads() {
        prefs.spreads = SpreadDisplay.SPLIT
        val viewer = launch(solidBook(numbered(1, 10), setOf("Tale 001-003")))
        // Nothing read ahead: the wide page is known once it loads, with the pages after the first.
        idleUntil("the wide page learned", step = { idleFor(100) }) { viewer.items() == 11 }
        assertEquals(11, viewer.items())
    }

    /** Pages 1-9 and 11-16, the wide 9 marked a double page in a ComicInfo.xml of [listed] pages; only the sizes of the pages it opens on are read. */
    private fun openMarked(listed: Int): ViewerActivity {
        prefs.twoPage = TwoPage.ON
        prefs.saverScans = true
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        val pages = (0 until listed).joinToString("") { "<Page Image=\"$it\"${if (it == 8) " DoublePage=\"true\"" else ""}/>" }
        val entries = (numbered(1, 9) + numbered(11, 16)).map { Fixtures.entry("$it.png", if (it.endsWith("009")) wide else portrait) }
        val info = Fixtures.entry("ComicInfo.xml", "<ComicInfo><Pages>$pages</Pages></ComicInfo>".toByteArray())
        return openAt(Fixtures.zip(File(dir, "Tale 001.cbz"), *(entries + info).toTypedArray()), 0)
    }

    @Test
    fun aDoublePageOfTheComicInfoIsASpreadBeforeItsSizeIsRead() {
        assertEquals("[1][2][3 4][5 6][7 8][9][10 11][12 13][14 15]", openMarked(listed = 15).screens())
    }

    @Test
    fun aComicInfoOfAnotherPageCountIsNotHeard() {
        assertEquals("[1][2 3][4 5][6 7][8 9][10][11 12][13 14][15]", openMarked(listed = 14).screens())
    }

    private fun withInserted() = book((numbered(0, 6) + "Tale 001-003b").sorted())

    @Test
    fun insertedPagesFollowTheirSettingWhileReading() {
        prefs.twoPage = TwoPage.ON
        val viewer = launch(withInserted())
        assertEquals("[1][2 3][4][5][6][7 8]", viewer.screens())
        prefs.insertedPages = InsertedPages.HIDE
        // The pages around it share the screen in its place.
        idleUntil("the page left out") { viewer.items() == 4 }
        repeat(2) { viewer.next() }
        assertEquals("4 / 8", viewer.indicator())
        viewer.next()
        assertEquals("7 / 8", viewer.indicator())
        prefs.insertedPages = InsertedPages.NORMAL
        idleUntil("the page paired") { viewer.items() == 5 }
        assertEquals("[1][2 3][4 5][6 7][8]", viewer.screens())
    }

    @Test
    fun aHiddenInsertedPageTakesNoScreenOfItsOwn() {
        prefs.insertedPages = InsertedPages.HIDE
        val book = withInserted()
        val viewer = launch(book)
        idleUntil("the page left out") { viewer.items() == 7 }
        repeat(6) { viewer.next() }
        assertEquals("7 / 7", viewer.indicator())
        assertTrue("read to its end", Library(context).isRead(bookId(book)))
    }

    @Test
    fun variantCoversPairOnceAsked() {
        prefs.twoPage = TwoPage.ON
        val viewer = launch(book(listOf("a", "b", "c").map { "Tale 001-000$it" } + numbered(1, 4)))
        assertEquals("[1][2][3][4 5][6 7]", viewer.screens())
        prefs.pairVariants = true
        idleUntil("the covers paired") { viewer.items() == 4 }
        assertEquals("[1][2 3][4 5][6 7]", viewer.screens())
    }

    @Test
    fun aWraparoundCoverShownByItsFrontIsNoWidePage() {
        val names = numbered(0, 6)
        val viewer = launch(book(names, setOf(names[0])))
        viewer.sizesRead()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
        prefs.coverFronts = true
        idleUntil("the cover's front alone") { viewer.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        assertEquals(7, viewer.items())
        assertEquals("1 / 7", viewer.indicator())
    }

    @Test
    fun aSpreadLearnedLaterLeavesTheScreensReadAsTheyWere() {
        prefs.twoPage = TwoPage.ON
        prefs.joinSpreads = false
        // The wide 020 votes even once its size is learned; until then 001 opens the pairs.
        val viewer = launch(solidBook(numbered(0, 20) + numbered(22, 30), setOf("Tale 001-020")))
        assertEquals(16, viewer.items())
        viewer.next()
        idleUntil("the wide page learned", step = { idleFor(100) }) { viewer.items() == 17 }
        // [001|002] on screen stays, so 003 shows alone before [004|005].
        assertEquals("2 / 30", viewer.indicator())
        viewer.next()
        assertEquals("4 / 30", viewer.indicator())
        viewer.next()
        assertEquals("5 / 30", viewer.indicator())
        repeat(2) { viewer.previous() }
        assertEquals("2 / 30", viewer.indicator())
    }

    private fun ViewerActivity.previous() {
        findViewById<View>(R.id.btn_prev_page).performClick()
        idle()
    }

    @Test
    fun turningTheScreenThereAndBackKeepsThePageRead() {
        prefs.twoPage = TwoPage.LANDSCAPE
        val viewer = openAt(book(pages(8)), 4)
        viewer.sizesRead()
        assertEquals("5 / 8", viewer.indicator())
        viewer.turn("land")
        // [1] [2 3] [4 5] …
        assertEquals("4 / 8", viewer.indicator())
        viewer.turn("port")
        assertEquals("5 / 8", viewer.indicator())
        // Turned to another pair and back meanwhile, the pair is read from its first page.
        viewer.turn("land")
        viewer.next()
        viewer.previous()
        viewer.turn("port")
        assertEquals("4 / 8", viewer.indicator())
    }

    @Test
    fun twoPagesOnAndOffAgainKeepsThePageRead() {
        val viewer = openAt(book(pages(8)), 4)
        viewer.sizesRead()
        val sheet = ReaderSheet(viewer)
        sheet.tap(R.id.btn_two_on)
        // [1] [2 3] [4 5] …, then [1 2] [3 4] [5 6] … and back.
        assertEquals("4 / 8", viewer.indicator())
        repeat(2) { sheet.tap(R.id.sheet_first_alone) }
        assertEquals("4 / 8", viewer.indicator())
        sheet.tap(R.id.btn_two_off)
        assertEquals("5 / 8", viewer.indicator())
        sheet.dialog.dismiss()
    }

    @Test
    fun aPageGoneToBesideAnotherIsTheOneReadOncePagesPartAgain() {
        prefs.twoPage = TwoPage.ON
        val viewer = openAt(book(pages(8)), 0)
        viewer.sizesRead()
        val sheet = ReaderSheet(viewer)
        val book = File(dir, "Tale 001.cbz")
        Library(context).addBookmark(Bookmark(book.absolutePath, book.name, 4, "", 1, bookId(book)))
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark_list)
        idle()
        shadowOf((latestDialogOf(viewer) as AlertDialog).listView).performItemClick(0)
        idle()
        assertEquals("4 / 8", viewer.indicator())
        sheet.tap(R.id.btn_two_off)
        assertEquals("5 / 8", viewer.indicator())
        // Turned to another pair and back, a pair is read from its first page.
        sheet.tap(R.id.btn_two_on)
        viewer.next()
        viewer.previous()
        sheet.tap(R.id.btn_two_off)
        assertEquals("4 / 8", viewer.indicator())
        sheet.dialog.dismiss()
    }

    @Test
    fun aPageTurnedToAsItsPairMovesToTheFirstScreenIsOnThatScreen() {
        prefs.coverAlone = false
        val viewer = openAt(book(pages(6)), 0)
        viewer.sizesRead()
        // No frame is drawn between the turn and the new layout, [1 2] [3 4] [5 6].
        viewer.findViewById<View>(R.id.btn_next_page).performClick()
        prefs.twoPage = TwoPage.ON
        idleUntil("two pages a screen") { viewer.items() == 3 }
        idleFor(100)
        assertEquals(0, viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem)
        val list = viewer.findViewById<ViewPager2>(R.id.viewer_pager).getChildAt(0) as RecyclerView
        assertEquals(0, (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition())
    }

    @Test
    fun mergedAndSplitAgainAWidePageShowsTheHalfRead() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.widePages = WidePages.NOTHING
        val viewer = openAt(book(numbered(1, 6), setOf("Tale 001-003")), 2)
        viewer.sizesRead()
        viewer.next()
        assertEquals("4 / 7", viewer.indicator())
        val sheet = ReaderSheet(viewer)
        sheet.tap(R.id.btn_spreads_merge)
        assertEquals("3 / 6", viewer.indicator())
        sheet.tap(R.id.btn_spreads_split)
        assertEquals("4 / 7", viewer.indicator())
        sheet.dialog.dismiss()
    }

    @Test
    fun pagesPairOnceTheScreenStaysInLandscapeAfterAWidePage() {
        prefs.twoPage = TwoPage.LANDSCAPE
        val viewer = openAt(book(numbered(1, 8), setOf("Tale 001-003")), 2)
        viewer.sizesRead()
        try {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
            viewer.turn("land")
            viewer.next()
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, viewer.requestedOrientation)
            // It may turn back to portrait yet.
            assertEquals(8, viewer.items())
            idleFor(1_000)
            // The device held in landscape too, it stays: [1] [2] [3] [4 5] [6 7] [8].
            assertEquals(6, viewer.items())
            assertEquals("4 / 8", viewer.indicator())
        } finally {
            RuntimeEnvironment.setQualifiers("port")
        }
    }

    /**
     * The reader turned on to page 4 from a wide page the screen turned to landscape for, the device held so too: 8 screens until it is sure to stay.
     * With [reached], the wide page was turned to in portrait, and the pages are laid out as wide as the turned screen.
     */
    private fun pastAWidePage(reached: Boolean = false): ViewerActivity {
        prefs.twoPage = TwoPage.LANDSCAPE
        val viewer = openAt(book(numbered(1, 8), setOf("Tale 001-003")), if (reached) 1 else 2)
        viewer.sizesRead()
        if (reached) {
            viewer.image()
            viewer.next()
        }
        viewer.turn("land")
        if (reached) {
            val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
            pager.layoutParams = pager.layoutParams.apply { width = 470; height = 320 }
            idleUntil("the pages laid out in landscape") { pager.getChildAt(0).width == 470 }
        }
        viewer.next()
        assertEquals(8, viewer.items())
        return viewer
    }

    /** The image of the page on screen, once its bitmap shows. */
    private fun ViewerActivity.image(): ZoomImageView {
        val pager = findViewById<ViewPager2>(R.id.viewer_pager)
        fun shown() = ((pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager.currentItem) as? PageAdapter.PageHolder)?.images?.get(0)
        idleUntil("the page shown") { shown()?.drawable is BitmapDrawable }
        return shown()!!
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aZoomedPageKeepsItsZoomAsTheScreenStaysInLandscape() = zoomedAsTheScreenStays(reached = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aZoomedPageKeepsItsZoomAsItIsDecodedForTheScreenStayingInLandscape() = zoomedAsTheScreenStays(reached = true)

    private fun zoomedAsTheScreenStays(reached: Boolean) {
        try {
            val viewer = pastAWidePage(reached)
            viewer.image().zoomTo(Float.MAX_VALUE, 200f, 100f)
            assertTrue(viewer.pageAdapter!!.zoomed())
            idleFor(3_000)
            assertEquals(8, viewer.items())
            assertTrue(viewer.pageAdapter!!.zoomed())
            viewer.image().zoomTo(0f, 200f, 100f)
            assertFalse(viewer.pageAdapter!!.zoomed())
            idleFor(1_000)
            assertEquals(6, viewer.items())
            assertEquals("4 / 8", viewer.indicator())
        } finally {
            RuntimeEnvironment.setQualifiers("port")
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aZoomedPageStaysAsAWidePageAheadIsFound() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.widePages = WidePages.NOTHING
        val viewer = launch(solidBook(numbered(1, 6), setOf("Tale 001-003")))
        val image = viewer.image()
        image.zoomTo(Float.MAX_VALUE, 200f, 100f)
        val before = viewer.items()
        idleFor(500)
        idleUntil("the wide page read ahead", step = { idleFor(100) }) { viewer.openSettled() }
        assertEquals(before, viewer.items())
        assertTrue(viewer.image() === image && image.isZoomed)
        viewer.next()
        idleUntil("the wide page split") { viewer.items() == 7 }
        assertEquals("2 / 7", viewer.indicator())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagesPairOnlyOncePinchingFingersLift() {
        try {
            val viewer = pastAWidePage()
            val image = viewer.image()
            val t = SystemClock.uptimeMillis()
            fun send(at: Long, action: Int, vararg x: Float) {
                val props = Array(x.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                val coords = Array(x.size) { MotionEvent.PointerCoords().apply { this.x = x[it]; y = image.height / 2f; pressure = 1f; size = 1f } }
                MotionEvent.obtain(t, t + at, action, x.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0).let {
                    image.dispatchTouchEvent(it)
                    it.recycle()
                }
            }
            val w = image.width.toFloat()
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            // Closer together on a page not zoomed, which stays as it is.
            send(0, MotionEvent.ACTION_DOWN, 0.05f * w)
            send(16, MotionEvent.ACTION_POINTER_DOWN or second, 0.05f * w, 0.95f * w)
            for (i in 1..5) send(16L + 16 * i, MotionEvent.ACTION_MOVE, (0.05f + 0.02f * i) * w, (0.95f - 0.02f * i) * w)
            assertTrue(image.isPinched)
            assertFalse(image.isZoomed)
            idleFor(3_000)
            assertEquals(8, viewer.items())
            send(3_200, MotionEvent.ACTION_POINTER_UP or second, 0.15f * w, 0.85f * w)
            send(3_216, MotionEvent.ACTION_UP, 0.15f * w)
            idleFor(1_000)
            assertEquals(6, viewer.items())
        } finally {
            RuntimeEnvironment.setQualifiers("port")
        }
    }

    @Test
    fun turningTheScreenThereAndBackKeepsTheHalfRead() {
        prefs.twoPage = TwoPage.LANDSCAPE
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.widePages = WidePages.NOTHING
        val viewer = openAt(book(numbered(1, 8), setOf("Tale 001-004")), 3)
        viewer.sizesRead()
        assertEquals("4 / 9", viewer.indicator())
        for (shown in listOf("4 / 9", "5 / 9")) {
            assertEquals(shown, viewer.indicator())
            viewer.turn("land")
            viewer.turn("port")
            assertEquals("turned there and back", shown, viewer.indicator())
            viewer.next()
        }
        assertEquals("6 / 9", viewer.indicator())
    }

    @Test
    fun comingBackToASplitLastPageShowsItsSecondHalf() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.autoNext = false
        val book = book(numbered(1, 10), setOf("Tale 001-010"))
        // As from the next book's start.
        val viewer = openAt(book, Int.MAX_VALUE)
        assertEquals(11, viewer.items())
        assertEquals("11 / 11", viewer.indicator())
        assertEquals(10, viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem)
        // Not read to the end by that alone.
        assertEquals(View.GONE, viewer.findViewById<View>(R.id.viewer_end).visibility)
        assertFalse(Library(context).isRead(bookId(book)))
        viewer.previous()
        assertEquals("10 / 11", viewer.indicator())
    }

    @Test
    fun comingBackToASolidBookShowsItsLastPagesSecondHalfOnceItsSizeIsKnown() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.autoNext = false
        prefs.suggestRepack = false
        val pages = numbered(1, 6).map { Fixtures.entry("$it.png", if (it.endsWith("6")) wide else portrait) }
        val book = File(dir, "Tale 001.cbr").apply { writeBytes(Fixtures.rar5Bytes(*pages.toTypedArray(), solid = true)) }
        val viewer = openAt(book, Int.MAX_VALUE)
        assertEquals("6 / 6", viewer.indicator())
        idleUntil("the wide page learned", step = { idleFor(100) }) { viewer.items() == 7 }
        assertEquals("7 / 7", viewer.indicator())
        assertEquals(6, viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem)
        // Not read to the end by that alone.
        assertEquals(View.GONE, viewer.findViewById<View>(R.id.viewer_end).visibility)
        assertFalse(Library(context).isRead(bookId(book)))
        viewer.previous()
        assertEquals("6 / 7", viewer.indicator())
    }

    @Test
    fun aReaderMadeAnewOrOpenedAgainKeepsTheHalfShown() {
        prefs.spreads = SpreadDisplay.SPLIT
        val intent = Intent(context, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_PATH, book(numbered(1, 6), setOf("Tale 001-003")).absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 2)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        fun open() = idleUntil("the book open") {
            controller.get().let { it.findViewById<ViewPager2>(R.id.viewer_pager).adapter != null && it.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        }
        open()
        for (shown in listOf("3 / 7", "4 / 7")) {
            assertEquals(shown, controller.get().indicator())
            controller.recreate()
            open()
            assertEquals("made anew", shown, controller.get().indicator())
            val before = controller.get().pageAdapter
            prefs.hideScannerTags = !prefs.hideScannerTags
            idleUntil("the book open again") { controller.get().pageAdapter.let { it != null && it !== before } }
            open()
            assertEquals("opened again", shown, controller.get().indicator())
            controller.get().next()
        }
        assertEquals("5 / 7", controller.get().indicator())
    }

    @Test
    fun theBookmarkListNumbersSplitPagesAsTheReaderDoes() {
        prefs.spreads = SpreadDisplay.SPLIT
        val book = book(numbered(1, 8), setOf("Tale 001-003"))
        for (page in listOf(1, 4)) Library(context).addBookmark(Bookmark(book.absolutePath, book.name, page, "", 1, bookId(book)))
        val viewer = openAt(book, 0)
        assertEquals("1 / 9", viewer.indicator())
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark_list)
        idle()
        val list = (latestDialogOf(viewer) as AlertDialog).listView
        assertEquals(listOf("2 / 9", "6 / 9"), (0 until 2).map { list.adapter.getItem(it).toString() })
        list.performItemClick(null, 1, 1)
        idle()
        assertEquals("6 / 9", viewer.indicator())
    }
}
