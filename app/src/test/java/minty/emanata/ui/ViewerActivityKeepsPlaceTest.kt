package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.SpreadDisplay
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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

/** The page on screen stays where the reader has it while pages load, the reader is rebuilt or resized, and the next book rolls in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityKeepsPlaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var dir: File
    private var controller: ActivityController<ViewerActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        // Pages of one width and varying heights could read as slices of one strip.
        prefs.detectDirection = false
        library = Library(context)
        dir = tmp.newFolder("shelf")
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
    }

    private fun strips() {
        prefs.pageMode = "continuous"
        prefs.readingDir = "ttb"
    }

    /** A book of [heights] pages 100 px wide: 3.2 times as large on the 320 px wide screen, 470 px high. */
    private fun book(name: String, heights: List<Int>): File =
        Fixtures.zip(File(dir, name), *heights.mapIndexed { i, h -> Fixtures.entry("p%02d.png".format(i), TestImages.png(100, h)) }.toTypedArray())

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun launch(book: File, page: Int = 0): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, page)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).also { controller = it }.setup().get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        viewer.settle()
        return viewer
    }

    /** Past the scans' two-second hold, until all the open started is done. */
    private fun ViewerActivity.settle() {
        pass(2_000)
        idleUntil("all the open started done", step = { pass(20) }) { openSettled() }
    }

    private fun ViewerActivity.strip(): RecyclerView = findViewById(R.id.viewer_vertical)

    private fun ViewerActivity.pager(): ViewPager2 = findViewById(R.id.viewer_pager)

    private fun ViewerActivity.indicator() = findViewById<TextView>(R.id.viewer_page_text).text.toString()

    private fun ViewerActivity.openPath(): String? = intent.getStringExtra(ViewerActivity.EXTRA_PATH)

    private fun ViewerActivity.next() {
        findViewById<View>(R.id.btn_next_page).performClick()
        idle()
    }

    private fun ViewerActivity.previous() {
        findViewById<View>(R.id.btn_prev_page).performClick()
        idle()
    }

    private fun ViewerActivity.hintShown() = findViewById<View>(R.id.viewer_hint).visibility == View.VISIBLE

    private fun ViewerActivity.opened(): String? = shadowOf(this).nextStartedActivity?.getStringExtra(ViewerActivity.EXTRA_PATH)

    /** The top and height of each page the strip shows, by its number in the strip since the reader opened. */
    private fun ViewerActivity.placed(): Map<Int, Pair<Int, Int>> = strip().let { list ->
        (0 until list.childCount).map { list.getChildAt(it) }.mapNotNull { child ->
            val code = (list.getChildViewHolder(child) as PageAdapter.PageHolder).shown[0]
            if (code < 0) null else code / 3 to (child.top to child.height)
        }.toMap()
    }

    private fun ViewerActivity.image(): ZoomImageView {
        val list = pager().getChildAt(0) as RecyclerView
        return (list.findViewHolderForAdapterPosition(pager().currentItem) as PageAdapter.PageHolder).images[0]
    }

    private fun ViewerActivity.awaitImage() = idleUntil("the page shown") {
        ((pager().getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager().currentItem) as? PageAdapter.PageHolder)?.images?.get(0)?.drawable != null
    }

    private fun batterySaver(viewer: ViewerActivity, on: Boolean) {
        val before = viewer.pageAdapter
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(on)
        context.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        idleUntil("the reader rebuilt") { viewer.pageAdapter !== before }
        viewer.settle()
        assertNotSame(before, viewer.pageAdapter)
    }

    /** Scrolls the strip down [by] px at a time until [done], named [what]; no page moves but by that. Returns the paths opened, each with the pages on screen then. */
    private fun ViewerActivity.scrollOn(what: String, by: Int = 20, done: () -> Boolean): List<Pair<String?, Set<Int>>> {
        val rolls = ArrayList<Pair<String?, Set<Int>>>()
        idleUntil(what, step = {
            val path = openPath()
            strip().scrollBy(0, by)
            val scrolled = placed()
            idle()
            val now = placed()
            for ((page, at) in scrolled) assertEquals("page $page", at.first, now[page]?.first)
            if (openPath() != path) rolls += openPath() to now.keys
        }, done = done)
        return rolls
    }

    // ---------------------------------------------------------------- rolling on

    @Test
    fun theLastPageOfABookStaysOnScreenAsTheNextBooksShortPagesRollIn() {
        strips()
        val second = book("b.cbz", List(4) { 90 })
        val viewer = launch(book("a.cbz", List(4) { 90 }))
        idleUntil("the second book laid in behind") { viewer.strip().adapter!!.itemCount == 8 }
        val rolls = viewer.scrollOn("the first book off the screen") { viewer.openPath() == second.absolutePath && viewer.strip().adapter!!.itemCount == 4 }
        assertEquals(listOf(second.absolutePath), rolls.map { it.first })
        assertTrue("both books on screen: $rolls", rolls.single().second.containsAll(listOf(3, 4)))
        assertEquals("1 / 4", viewer.indicator())
        viewer.scrollOn("the second book's second page") { viewer.indicator() == "2 / 4" }
        viewer.scrollOn("the second book's end") { !viewer.strip().canScrollVertically(1) }
        assertEquals("4 / 4", viewer.indicator())
        assertTrue(library.isRead(bookId(second)))
    }

    @Test
    fun scrolledBackUpToTheBookReadPastTheNextBooksFirstPageStaysCurrent() {
        strips()
        val second = book("b.cbz", List(4) { 90 })
        val viewer = launch(book("a.cbz", List(4) { 90 }))
        idleUntil("the second book laid in behind") { viewer.strip().adapter!!.itemCount == 8 }
        viewer.scrollOn("the second book open") { viewer.openPath() == second.absolutePath }
        // What is left of the first book scrolls back in full.
        val top = viewer.placed().getValue(3).first
        assertTrue("partly above the screen: $top", top < 0)
        viewer.strip().scrollBy(0, top)
        idle()
        assertEquals(0, viewer.placed().getValue(3).first)
        assertEquals("1 / 4", viewer.indicator())
        // Page turns count from the open book.
        viewer.next()
        assertEquals("2 / 4", viewer.indicator())
        viewer.settle()
        assertTrue("page 2 of the second book: ${viewer.placed()}", 5 in viewer.placed())
    }

    @Test
    fun backOnTheNextBooksFirstPageCountsWithTheBookReadPastStillAbove() {
        strips()
        val first = book("a.cbz", List(4) { 90 })
        val second = book("b.cbz", List(4) { 90 })
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { viewer.strip().adapter!!.itemCount == 8 }
        viewer.scrollOn("the second book open") { viewer.openPath() == second.absolutePath }
        viewer.strip().scrollBy(0, viewer.placed().getValue(3).first)
        idle()
        // Cut off at the bottom, the first page scrolls into view first.
        assertEquals(288 to 288, viewer.placed()[4])
        viewer.previous()
        assertEquals(182 to 288, viewer.placed()[4])
        assertFalse(viewer.hintShown())
        viewer.previous()
        assertTrue(viewer.hintShown())
        assertNull(viewer.opened())
        viewer.previous()
        assertEquals(first.absolutePath, viewer.opened())
    }

    @Test
    fun aVeryShortLastBookEndsOnItsLastPageAtTheBottom() {
        strips()
        val second = book("b.cbz", List(2) { 40 })
        val viewer = launch(book("a.cbz", List(5) { 40 }))
        idleUntil("the second book laid in behind") { viewer.strip().adapter!!.itemCount == 7 }
        viewer.scrollOn("the second book open") { viewer.openPath() == second.absolutePath }
        assertFalse(viewer.strip().canScrollVertically(1))
        assertTrue("the first book still on screen: ${viewer.placed()}", 4 in viewer.placed())
        viewer.settle()
        assertEquals("2 / 2", viewer.indicator())
        assertTrue(library.isRead(bookId(second)))
    }

    // File decodes run on API 27, where the host decodes them (through BitmapFactory).
    @Test
    @Config(sdk = [27])
    fun shortLooseImagesRollOnOneAfterTheOther() {
        strips()
        val images = (1..5).map { i -> File(dir, "img$i.png").apply { writeBytes(TestImages.png(100, 90)) } }
        val viewer = launch(images[0])
        val rolls = viewer.scrollOn("the last image") { viewer.openPath() == images.last().absolutePath }
        assertEquals(images.drop(1).map { it.absolutePath }, rolls.map { it.first })
        assertTrue("the image before still on screen: $rolls", rolls.all { it.second.size >= 2 })
        viewer.previous()
        assertEquals(images[3].absolutePath, viewer.opened())
    }

    @Test
    fun aPageTurnedToAmongOthersShownWholeStaysTheOneReadAsTheStripIsLaidOutAnew() {
        strips()
        // Three pages in one screen: turning on moves none.
        val viewer = launch(book("a.cbz", List(3) { 40 }))
        assertFalse(viewer.strip().canScrollVertically(1))
        viewer.next()
        assertEquals("2 / 3", viewer.indicator())
        val before = viewer.pageAdapter
        prefs.autoCrop = true
        idleUntil("the strip laid out anew") { viewer.pageAdapter !== before }
        viewer.settle()
        assertEquals("2 / 3", viewer.indicator())
    }

    // ---------------------------------------------------------------- pages loading, a new size

    /** Binds pages only as they come on screen, as when a scroll outruns the list's own prefetch. */
    private fun ViewerActivity.withoutPrefetch() = strip().run {
        setItemViewCacheSize(0)
        (layoutManager as LinearLayoutManager).isItemPrefetchEnabled = false
    }

    @Test
    fun pagesAboveLoadWithoutMovingTheOneRead() {
        strips()
        // The first page is short, so the others are laid out short until they load.
        val viewer = launch(book("a.cbz", listOf(100) + List(7) { 400 }), page = 6)
        viewer.withoutPrefetch()
        var grown = 0
        while (viewer.placed().keys.min() > 2) {
            // Up, and a little back down.
            viewer.strip().scrollBy(0, -170)
            viewer.strip().scrollBy(0, 20)
            val short = (0 until viewer.strip().childCount).count { viewer.strip().getChildAt(it).height < 1280 }
            val read = viewer.placed()
            viewer.settle()
            grown += short
            for ((page, at) in read) assertEquals("page $page", at, viewer.placed()[page])
            assertTrue(viewer.placed().values.all { it.second == 1280 })
        }
        assertTrue("no page came in short", grown > 0)
    }

    /** Loads the strip's first page, laid out short and partly above the screen: it grows from its top. Pages held are let load by [release]. */
    private fun ViewerActivity.assertFirstGrowsDownward(release: () -> Unit = {}) {
        val item = strip().getChildAt(0)
        val page = strip().getChildAdapterPosition(item)
        val top = item.top
        assertEquals("page $page laid out short", 320, item.height)
        assertTrue("page $page partly above: $top", top < 0)
        release()
        settle()
        assertEquals("page $page", top to 1280, placed()[page])
    }

    @Test
    fun aPageScrolledUpIntoUntilItFillsTheScreenShowsItsEndOnceItLoadsShorter() {
        strips()
        // The first page is tall, so the others are laid out tall until they load.
        val viewer = launch(book("a.cbz", listOf(400) + List(9) { 90 }), page = 8)
        viewer.withoutPrefetch()
        val slow = SlowPages(viewer.pageAdapter!!)
        val strip = viewer.strip()
        while (strip.childCount > 1 || strip.getChildAt(0).height < 1280) strip.scrollBy(0, -20)
        val item = strip.getChildAt(0)
        val page = strip.getChildAdapterPosition(item)
        assertTrue("page $page fills the screen: ${item.top} to ${item.bottom}", item.top < 0 && item.bottom >= strip.height)
        slow.release()
        viewer.settle()
        assertEquals("page $page", strip.height - 288 to 288, viewer.placed()[page])
    }

    @Test
    fun aPageScrolledScreensUpIntoStaysThereAsItLoads() {
        strips()
        // 4480 px tall, but laid out as tall as the first page, 5120 px, until they load.
        val viewer = launch(book("a.cbz", listOf(1600) + List(9) { 1400 }), page = 8)
        viewer.withoutPrefetch()
        val slow = SlowPages(viewer.pageAdapter!!)
        val strip = viewer.strip()
        while (strip.getChildAt(0).let { it.height != 5120 || it.top < -600 }) strip.scrollBy(0, -20)
        val item = strip.getChildAt(0)
        val page = strip.getChildAdapterPosition(item)
        val top = item.top
        assertTrue("page $page starts above the screen: $top", top < 0)
        slow.release()
        viewer.settle()
        assertEquals("page $page", top to 4480, viewer.placed()[page])
    }

    @Test
    fun aPageScrolledDownIntoLoadsWithoutSkippingAhead() {
        strips()
        prefs.preload = 2
        val viewer = launch(book("a.cbz", listOf(100) + List(9) { 400 }))
        viewer.withoutPrefetch()
        val slow = SlowPages(viewer.pageAdapter!!)
        val list = viewer.strip()
        // Outruns the pages read ahead, however many the open read, then goes a little back up.
        fun outrun() = list.getChildAt(0).let { list.getChildAdapterPosition(it) > 0 && it.height == 320 && it.top < -20 }
        while (!outrun() && list.canScrollVertically(1)) list.scrollBy(0, 100)
        list.scrollBy(0, -20)
        viewer.assertFirstGrowsDownward { slow.release() }
    }

    @Test
    fun aPageLeavingTheScreenAsItLoadsShorterIsNoLongerTheOneRead() {
        strips()
        prefs.preload = 2
        // Pages 240 px tall, laid out as tall as the first one, 480 px, until they load.
        val viewer = launch(book("a.cbz", listOf(150) + List(12) { 75 }))
        viewer.withoutPrefetch()
        val slow = SlowPages(viewer.pageAdapter!!)
        val list = viewer.strip()
        fun heights() = (0 until list.childCount).map { list.getChildAt(it).height }
        while (list.getChildAt(0).let { list.getChildAdapterPosition(it) == 0 || it.top > -260 } || heights() != listOf(480, 480)) list.scrollBy(0, 20)
        val page = list.getChildAdapterPosition(list.getChildAt(0))
        assertEquals("${page + 1} / 13", viewer.indicator())
        slow.release()
        viewer.settle()
        // The page after it lies partly above the screen, the next one whole on it.
        assertEquals(listOf(page + 1, page + 2), viewer.placed().filterValues { (top, height) -> top + height > 0 && top < list.height }.keys.take(2))
        // Which of them depends on which loaded first.
        val read = viewer.findViewById<SeekBar>(R.id.viewer_seek).progress
        assertTrue("page $read is read, page $page left the screen", read in page + 1..page + 2)
        assertEquals("${read + 1} / 13", viewer.indicator())
    }

    @Test
    fun aStripEndingOnTheScreenAsItsLastPagesLoadShorterIsReadToItsEnd() {
        strips()
        prefs.preload = 0
        val file = book("a.cbz", listOf(150, 150, 150, 70, 115))
        val viewer = launch(file)
        viewer.withoutPrefetch()
        val slow = SlowPages(viewer.pageAdapter!!)
        val list = viewer.strip()
        // The fourth page, laid out 480 px tall, starts above the screen, and is 224 px once loaded.
        while (list.getChildAt(0).let { list.getChildAdapterPosition(it) < 3 || it.top > -130 }) list.scrollBy(0, 20)
        assertEquals("4 / 5", viewer.indicator())
        assertFalse(library.isRead(bookId(file)))
        slow.release()
        viewer.settle()
        assertFalse(list.canScrollVertically(1))
        assertTrue("page 4 still shows", list.getChildAt(0).let { list.getChildAdapterPosition(it) == 3 && it.bottom > 0 })
        assertEquals("5 / 5", viewer.indicator())
        assertTrue(library.isRead(bookId(file)))
    }

    @Test
    fun aPageScrolledUpToItsTopThenDownLoadsWithoutSkippingAhead() {
        strips()
        prefs.preload = 2
        val viewer = launch(book("a.cbz", listOf(100) + List(9) { 400 }), page = 9)
        viewer.withoutPrefetch()
        val list = viewer.strip()
        fun short() = (0 until list.childCount).map { list.getChildAt(it) }.any { it.height == 320 && it.top >= 0 }
        while (!short() && list.canScrollVertically(-1)) list.scrollBy(0, -20)
        list.scrollBy(0, 60)
        viewer.assertFirstGrowsDownward()
    }

    /** Lays the strip out [w] x [h], as a turn of the screen does, until page 1 shows [tall] px tall. */
    private fun ViewerActivity.resize(w: Int, h: Int, tall: Int) {
        strip().layoutParams = strip().layoutParams.apply { width = w; height = h }
        idleUntil("page 1 $tall px tall") { placed()[1]?.second == tall }
        settle()
    }

    @Test
    fun aNarrowerScreenKeepsThePlaceInATallPage() {
        strips()
        val viewer = launch(book("a.cbz", List(4) { 400 }), page = 1)
        viewer.strip().scrollBy(0, 640)
        viewer.settle()
        assertEquals("half way down", -640 to 1280, viewer.placed()[1])
        viewer.resize(200, 300, 800)
        assertEquals("half way down", -400 to 800, viewer.placed()[1])
    }

    @Test
    fun aLargerScreenReachingTheNextPageKeepsThePlaceInATallOne() {
        strips()
        val viewer = launch(book("a.cbz", List(4) { 400 }), page = 1)
        viewer.withoutPrefetch()
        viewer.resize(200, 300, 800)
        viewer.strip().scrollBy(0, 400 + viewer.placed().getValue(1).first)
        viewer.settle()
        assertEquals("half way down", -400 to 800, viewer.placed()[1])
        // The next page binds in the very layout that grows the screen.
        viewer.resize(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1280)
        assertEquals("half way down", -640 to 1280, viewer.placed()[1])
    }

    // ---------------------------------------------------------------- the reader rebuilt

    @Test
    fun autoCropKeepsTheEndOfATallLastPageAboveTheNextBook() {
        strips()
        val first = book("a.cbz", listOf(150, 400))
        book("b.cbz", listOf(150, 150, 150))
        // Laid out as tall as the page before it, 480 px, the last page would lie above the screen.
        val viewer = launch(first, page = 1)
        idleUntil("the next book laid in", step = { pass(20) }) { viewer.strip().adapter!!.itemCount == 5 }
        viewer.strip().scrollBy(0, 1_000)
        viewer.settle()
        assertEquals(-1000 to 1280, viewer.placed()[1])
        val before = viewer.pageAdapter
        prefs.autoCrop = true
        idleUntil("the strip laid out anew") { viewer.pageAdapter !== before }
        viewer.settle()
        assertEquals(first.absolutePath, viewer.openPath())
        assertEquals("2 / 2", viewer.indicator())
        assertEquals(-1000 to 1280, viewer.placed()[1])
    }

    @Test
    fun batterySaverKeepsThePlaceInAStrip() {
        strips()
        val viewer = launch(book("a.cbz", listOf(100) + List(4) { 400 }), page = 2)
        viewer.strip().scrollBy(0, 1000)
        viewer.settle()
        val before = viewer.placed()
        assertEquals(-1000, before.getValue(2).first)
        batterySaver(viewer, true)
        assertEquals(before, viewer.placed())
        batterySaver(viewer, false)
        assertEquals(before, viewer.placed())
        assertEquals("3 / 5", viewer.indicator())
    }

    @Test
    fun batterySaverKeepsTheZoom() {
        val viewer = launch(book("a.cbz", List(4) { 140 }), page = 1)
        viewer.awaitImage()
        val image = viewer.image()
        image.zoomTo(3f, 60f, 100f)
        assertTrue(image.isZoomed)
        fun matrix() = FloatArray(9).also { viewer.image().imageMatrix.getValues(it) }
        val before = matrix()
        batterySaver(viewer, true)
        viewer.awaitImage()
        assertNotSame(image, viewer.image())
        assertTrue(viewer.image().isZoomed)
        for (i in listOf(Matrix.MSCALE_X, Matrix.MTRANS_X, Matrix.MTRANS_Y)) assertEquals(before[i], matrix()[i], 1f)
        // Only that page, and only until it is fitted again.
        viewer.image().fit()
        assertFalse(viewer.image().isZoomed)
        viewer.next()
        viewer.awaitImage()
        assertFalse(viewer.image().isZoomed)
    }

    @Test
    fun theSecondHalfOfAPageStaysAsAPageAheadIsFoundWide() {
        prefs.spreads = SpreadDisplay.SPLIT
        prefs.preload = 2
        prefs.suggestRepack = false
        // A solid archive: page sizes are learned as pages load. Pages 3 and 5 are wide.
        val pages = (1..6).map { Fixtures.entry("Tale 001-%03d.png".format(it), TestImages.png(if (it == 3 || it == 5) 200 else 100, 140 + it)) }
        val solid = File(dir, "Tale 001.cbr").apply { writeBytes(Fixtures.rar5Bytes(*pages.toTypedArray(), solid = true)) }
        val viewer = launch(solid)
        fun awaitItems(count: Int) = idleUntil("$count screens", step = { pass(50) }) { viewer.pager().adapter!!.itemCount == count }
        viewer.next()
        awaitItems(7)
        repeat(2) { viewer.next() }
        assertEquals(3, viewer.pager().currentItem)
        awaitItems(8)
        viewer.settle()
        assertEquals(3, viewer.pager().currentItem)
        assertEquals("4 / 8", viewer.indicator())
    }

    // ---------------------------------------------------------------- the end

    @Test
    fun theLastOfShortPagesIsCurrentAtTheBottomOfAStrip() {
        strips()
        val short = book("a.cbz", listOf(200, 200, 60, 60))
        val viewer = launch(short)
        viewer.scrollOn("the bottom") { !viewer.strip().canScrollVertically(1) }
        assertEquals("4 / 4", viewer.indicator())
        assertTrue(library.isRead(bookId(short)))
        // It stays so through a layout, and scrolling up counts from the top again.
        viewer.strip().requestLayout()
        idle()
        assertEquals("4 / 4", viewer.indicator())
        viewer.strip().scrollBy(0, -20)
        idle()
        assertEquals("3 / 4", viewer.indicator())
    }

    /** A slow one-finger drag across the pages, held still before it lifts. */
    private fun ViewerActivity.drag(from: Float, to: Float) {
        val list = pager().getChildAt(0)
        val y = list.height / 2f
        val t = SystemClock.uptimeMillis()
        fun send(at: Long, action: Int, x: Float) = list.dispatchTouchEvent(MotionEvent.obtain(t, t + at, action, x, y, 0))
        send(0, MotionEvent.ACTION_DOWN, from)
        for (i in 1..20) send(16L * i, MotionEvent.ACTION_MOVE, from + (to - from) * i / 20f)
        send(1_000, MotionEvent.ACTION_MOVE, to)
        send(1_016, MotionEvent.ACTION_UP, to)
        pass(500)
    }

    @Test
    fun aSwipeOnATallLastPageThatDriftsAtFirstOpensTheNextBook() {
        prefs.fit = "width"
        val next = book("b.cbz", List(3) { 140 })
        val viewer = launch(book("a.cbz", listOf(140, 1000)), page = 1)
        viewer.awaitImage()
        val list = viewer.pager().getChildAt(0)
        val t = SystemClock.uptimeMillis()
        fun send(at: Long, action: Int, x: Float, y: Float) = list.dispatchTouchEvent(MotionEvent.obtain(t, t + at, action, x, y, 0))
        send(0, MotionEvent.ACTION_DOWN, 260f, 235f)
        send(16, MotionEvent.ACTION_MOVE, 259f, 230f)
        for (i in 1..20) send(16L + 16L * i, MotionEvent.ACTION_MOVE, 259f - 10 * i, 230f)
        assertTrue("panned by the drift", viewer.image().panned)
        send(352, MotionEvent.ACTION_UP, 59f, 230f)
        pass(500)
        assertEquals(next.absolutePath, viewer.opened())
    }

    @Test
    fun panningAZoomedLastPageToItsEdgeDoesNotOpenTheNextBook() {
        val next = book("b.cbz", List(3) { 140 })
        val viewer = launch(book("a.cbz", List(3) { 140 }), page = 2)
        viewer.awaitImage()
        // 48 px left to pan each way.
        viewer.image().zoomTo(1.3f, 160f, 235f)
        viewer.drag(200f, 120f)
        assertNull(shadowOf(viewer).nextStartedActivity)
        assertTrue(viewer.image().isZoomed)
        // From the edge on, the swipe is one past the end.
        viewer.drag(200f, 120f)
        assertEquals(next.absolutePath, shadowOf(viewer).nextStartedActivity?.getStringExtra(ViewerActivity.EXTRA_PATH))
    }

    /** A touch event [at] ms into a gesture begun at [t], with [fingers] as (pointer id, x), in pointer index order. */
    private fun touch(t: Long, at: Long, action: Int, vararg fingers: Pair<Int, Float>): MotionEvent {
        val props = Array(fingers.size) { MotionEvent.PointerProperties().apply { id = fingers[it].first; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(fingers.size) { MotionEvent.PointerCoords().apply { x = fingers[it].second; y = 235f; pressure = 1f; size = 1f } }
        return MotionEvent.obtain(t, t + at, action, fingers.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
    }

    private fun second(action: Int, index: Int) = action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    /** Two fingers down on the page shown, the first at [a], the second at [b]; the first lifts, the second moves [by] and lifts. */
    private fun ViewerActivity.twoFingers(a: Float, b: Float, by: Float = 0f) {
        val list = pager().getChildAt(0)
        val t = SystemClock.uptimeMillis()
        list.dispatchTouchEvent(touch(t, 0, MotionEvent.ACTION_DOWN, 0 to a))
        list.dispatchTouchEvent(touch(t, 16, second(MotionEvent.ACTION_POINTER_DOWN, 1), 0 to a, 1 to b))
        list.dispatchTouchEvent(touch(t, 48, second(MotionEvent.ACTION_POINTER_UP, 0), 0 to a, 1 to b))
        if (by != 0f) list.dispatchTouchEvent(touch(t, 64, MotionEvent.ACTION_MOVE, 1 to b + by))
        list.dispatchTouchEvent(touch(t, 80, MotionEvent.ACTION_UP, 1 to b + by))
        pass(500)
    }

    @Test
    fun twoFingersOnTheLastPageAreNoSwipeToTheNextBook() {
        val next = book("b.cbz", List(3) { 140 })
        val viewer = launch(book("a.cbz", List(3) { 140 }), page = 2)
        viewer.awaitImage()
        viewer.twoFingers(260f, 60f)
        assertNull(shadowOf(viewer).nextStartedActivity)
        // Nor on the page zoomed in, at the edge past which there is nothing to pan to.
        viewer.image().zoomTo(1.3f, 320f, 235f)
        viewer.drag(200f, 60f)
        shadowOf(viewer).nextStartedActivity
        viewer.twoFingers(260f, 60f, by = -3f)
        assertNull(shadowOf(viewer).nextStartedActivity)
        // One finger still swipes on.
        viewer.drag(260f, 60f)
        assertEquals(next.absolutePath, viewer.opened())
    }

    @Test
    fun aStripOpenedAtItsLastPageShowsThatPageFromItsTop() {
        strips()
        for ((i, shape) in listOf(3 to 800, 8 to 800, 12 to 250).withIndex()) {
            val (count, height) = shape
            for (page in listOf(count - 1, Int.MAX_VALUE)) {
                val viewer = launch(book("last $i $page.cbz", List(count) { height }), page)
                assertEquals("$count pages: ${viewer.placed()}", 0 to height * 320 / 100, viewer.placed()[count - 1])
                assertEquals("$count / $count", viewer.indicator())
                assertNull(viewer.placed()[count - 2])
            }
        }
    }

    @Test
    fun aStripOpenedAtAShortLastPageShowsItWholeAtTheBottom() {
        strips()
        val viewer = launch(book("a.cbz", List(4) { 90 }), page = 3)
        assertEquals(470 - 288 to 288, viewer.placed()[3])
        assertEquals("4 / 4", viewer.indicator())
    }

    @Test
    fun theEndCardLeavesAsTheLastPageShowsFromItsTopAgain() {
        strips()
        prefs.autoNext = false
        book("b.cbz", listOf(140, 140))
        // The last page is 1280 px tall.
        val viewer = launch(book("a.cbz", listOf(140, 140, 400)), page = 2)
        val card = viewer.findViewById<View>(R.id.viewer_end)
        assertEquals(View.GONE, card.visibility)
        viewer.strip().scrollBy(0, 2_000)
        idle()
        assertFalse(viewer.strip().canScrollVertically(1))
        assertEquals(View.VISIBLE, card.visibility)
        val seek = viewer.findViewById<SeekBar>(R.id.viewer_seek)
        shadowOf(seek).onSeekBarChangeListener.onProgressChanged(seek, 2, true)
        viewer.settle()
        assertEquals(mapOf(2 to (0 to 1280)), viewer.placed())
        assertEquals(View.GONE, card.visibility)
        // Turned past there, the page asks for it.
        viewer.next()
        viewer.settle()
        assertEquals(View.VISIBLE, card.visibility)
    }

    @Test
    fun theEndCardLeavesAsALargerScreenReachesTheEndNoMore() {
        strips()
        prefs.autoNext = false
        val viewer = launch(book("a.cbz", List(2) { 400 }), page = 1)
        viewer.resize(200, 300, 800)
        viewer.strip().scrollBy(0, 2_000)
        viewer.settle()
        val card = viewer.findViewById<View>(R.id.viewer_end)
        assertEquals(View.VISIBLE, card.visibility)
        viewer.resize(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 1280)
        assertTrue(viewer.strip().canScrollVertically(1))
        assertEquals(View.GONE, card.visibility)
    }

    @Test
    fun aStripScrolledSinceItOpenedStaysThere() {
        strips()
        val viewer = launch(book("a.cbz", List(4) { 800 }), page = 3)
        viewer.strip().scrollBy(0, -100)
        idle()
        assertEquals(100, viewer.placed()[3]?.first)
        // Its heights learned anew, as with a wider gap.
        viewer.pageAdapter!!.notifyItemRangeChanged(0, 4)
        viewer.settle()
        assertEquals(100, viewer.placed()[3]?.first)
    }
}
