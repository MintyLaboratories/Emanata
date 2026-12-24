package minty.emanata.ui

import minty.emanata.testing.bookId
import android.Manifest
import android.app.Application
import android.os.Environment
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.idleUntil
import minty.emanata.data.BookEntry
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.CoverStyle
import minty.emanata.data.EntryType
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.PageCounts
import minty.emanata.data.LibraryFilter
import minty.emanata.data.MoreAction
import minty.emanata.data.MoreActions
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.data.Thumbs
import minty.emanata.data.Xxh3
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w900dp-h1400dp")
class ListActivityPeekTest {

    private lateinit var book: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        val dir = File(Environment.getExternalStorageDirectory(), "attic/Series B").apply { mkdirs() }
        val page = TestImages.png(4, 6)
        book = Fixtures.zip(File(dir, "Vol 1.cbz"), "01.png" to page, "02.png" to page, "03.png" to page)
        File(dir, "Extras").mkdirs()
        Prefs(context).lastPath = dir.absolutePath
        // Off by default in the selection's menu.
        Prefs(context).moreActions = MoreActions.DEFAULT.with(MoreAction.PEEK, true)
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    /** The screen [launch] started. */
    private lateinit var shown: ListActivity

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also {
        shown = it
        idle()
    }

    /** True once the peek, if one is open, has what it shows: its spinner gone. */
    private fun ListActivity.peekLoaded(): Boolean {
        val peek = peek()
        fun spinner(v: View): View? = when (v) {
            is android.widget.ProgressBar -> v
            is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { spinner(v.getChildAt(it)) }
            else -> null
        }
        return !peek.isShowing || spinner(peek)?.visibility != View.VISIBLE
    }

    /** Moves the main looper's clock on by [ms] and a little more, as touches and animations take; then waits until the screen and its peek are quiet. */
    private fun idle(ms: Long = 0) {
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms / 10 + 20)) }
        idleUntil("the screen and its peek quiet") { shown.quiet() && shown.peekLoaded() }
    }

    private fun ListActivity.peek(): PeekOverlay {
        val root = findViewById<ViewGroup>(android.R.id.content)
        return (0 until root.childCount).map { root.getChildAt(it) }.filterIsInstance<PeekOverlay>().single()
    }

    private fun ListActivity.longPress(file: File) = longPress(file.absolutePath)

    private fun ListActivity.longPress(path: String) {
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val position = (recycler.adapter as BookAdapter).positionOf(path)
        recycler.findViewHolderForAdapterPosition(position)!!.itemView.performLongClick()
    }

    /** Clicks ⋮ menu item [action] of the selection. */
    private fun ListActivity.more(action: MoreAction) {
        findViewById<View>(R.id.selection_more).performClick()
        idle()
        val menu = moreMenu!!
        (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == action }.performClick()
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun peekFromTheMenuOpensAndBackClosesIt() {
        val activity = launch()
        activity.longPress(book)
        idle()
        activity.more(MoreAction.PEEK)
        idle(500)
        val peek = activity.peek()
        assertTrue(peek.isShowing)
        assertEquals(View.VISIBLE, peek.visibility)
        assertEquals(1f, peek.progress, 0f)

        @Suppress("DEPRECATION")
        activity.onBackPressed()
        idle(500)
        assertFalse(peek.isShowing)
        assertEquals(View.GONE, peek.visibility)
        // Back closed the peek, not the folder.
        assertEquals(book.parentFile!!.absolutePath, Prefs(activity).lastPath)
    }

    @Test
    fun aCopyReadOnlineSincePeeksAtItsOwnPages() {
        // Online, pages 0 and 2 are not in the file; page 0 is hidden there, and page 3 was read last.
        val id = bookId(book)
        val library = Library(ApplicationProvider.getApplicationContext<Application>())
        library.setPageCounts(id, PageCounts(5, 3, setOf(0, 2)))
        library.setHiddenPages(BookRef(id, book.path), setOf(0), 5)
        library.addHistory(HistoryItem(book.path, book.name, 2, 4, 1L, id))
        val activity = launch()
        activity.longPress(book)
        idle()
        activity.more(MoreAction.PEEK)
        idle(500)
        fun grid(v: View): RecyclerView? = v as? RecyclerView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { grid(g.getChildAt(it)) } }
        val pages = grid(activity.peek())!!.adapter as ThumbAdapter
        assertEquals(3 to 1, pages.itemCount to pages.currentPage)
    }

    /** A touch with a finger at each of [points]. */
    private fun touch(action: Int, vararg points: Pair<Float, Float>): MotionEvent {
        val properties = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[i].first
                y = points[i].second
                pressure = 1f
                size = 1f
            }
        }
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, points.size, properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    private val secondDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    private val secondUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    /** Puts two fingers 10 px apart on [file]'s tile, then spreads them to [spread] px apart and lifts one. */
    private fun ListActivity.spread(file: File, spread: Float?) {
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val position = (recycler.adapter as BookAdapter).positionOf(file.absolutePath)
        val tile = recycler.findViewHolderForAdapterPosition(position)!!.itemView
        val x = tile.left + tile.width / 2f
        val y = tile.top + tile.height / 2f
        recycler.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, x to y))
        idle(50)
        recycler.dispatchTouchEvent(touch(secondDown, x to y, x + 10 to y))
        // Past the long-press timeout: the tile no longer has the touch.
        idle(1000)
        var end = x + 10
        if (spread != null) {
            for (step in 1..4) {
                end = x + 10 + (spread - 10) * step / 4
                recycler.dispatchTouchEvent(touch(MotionEvent.ACTION_MOVE, x to y, end to y))
            }
        }
        recycler.dispatchTouchEvent(touch(secondUp, x to y, end to y))
        recycler.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, x to y))
        idle(500)
    }

    @Test
    fun spreadingPartWayKeepsAPeekOpenWithoutALongPress() {
        val activity = launch()
        activity.spread(book, spread = 130f)
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(activity.selection.active)
        assertTrue(activity.peek().isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun spreadingFullyOpensTheBook() {
        val activity = launch()
        activity.spread(book, spread = 2000f)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ViewerActivity::class.java.name, started?.component?.className)
        assertEquals(book.absolutePath, started?.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertFalse(activity.peek().isShowing)
    }

    @Test
    fun twoFingersThatDoNotSpreadDoNothing() {
        val activity = launch()
        activity.spread(book, spread = null)
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(activity.peek().isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun PeekOverlay.grid(): RecyclerView {
        fun find(v: View): RecyclerView? = when (v) {
            is RecyclerView -> v
            is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
            else -> null
        }
        return find(this)!!
    }

    @Test
    fun bookPeekLeavesOutScannerTagPagesWhileHidden() {
        val page = TestImages.png(4, 6)
        val tagged = Fixtures.zip(File(book.parentFile, "Vol 2.cbz"), "01.png" to page, "02.png" to page, "03.png" to page, "zzzz.png" to page)
        Prefs(ApplicationProvider.getApplicationContext()).hideScannerTags = true
        val activity = launch()
        activity.longPress(tagged)
        idle()
        activity.more(MoreAction.PEEK)
        idle(500)
        assertEquals(3, activity.peek().grid().adapter!!.itemCount)
    }

    private fun extrasWithBooks(): File {
        val extras = File(book.parentFile, "Extras")
        // Pages of one shape at three scales: three books, not copies of one.
        Fixtures.zip(File(extras, "Part 2.cbz"), "01.png" to TestImages.png(4, 6))
        Fixtures.zip(File(extras, "Part 10.cbz"), "01.png" to TestImages.png(6, 9))
        Fixtures.zip(File(extras, "Part 1.cbz"), "01.png" to TestImages.png(8, 12))
        return extras
    }

    @Test
    fun folderPeekShowsWhatItHoldsInBrowseOrder() {
        val extras = extrasWithBooks()
        val activity = launch()
        activity.longPress(extras)
        idle()
        activity.more(MoreAction.PEEK)
        idle(500)
        val peek = activity.peek()
        assertTrue(peek.isShowing)
        val grid = peek.grid()
        grid.measure(
            View.MeasureSpec.makeMeasureSpec(grid.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(grid.height, View.MeasureSpec.EXACTLY)
        )
        grid.layout(grid.left, grid.top, grid.right, grid.bottom)
        assertTrue(grid.adapter is CoverPeekAdapter)
        val titles = (0 until grid.childCount).map {
            grid.getChildAt(it).findViewById<android.widget.TextView>(R.id.peek_title).text.toString()
        }
        assertEquals(listOf("Part 1.cbz", "Part 2.cbz", "Part 10.cbz"), titles)

        grid.getChildAt(1).performClick()
        idle()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(File(extras, "Part 2.cbz").absolutePath, started?.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertFalse(peek.isShowing)
    }

    /** The entries [folder]'s peek shows, opened from the selection's menu; null when it shows no grid. */
    private fun ListActivity.peekedEntriesOrNull(folder: File): List<BookEntry>? {
        longPress(folder)
        idle()
        more(MoreAction.PEEK)
        idle(500)
        val adapter = peek().grid().adapter as? CoverPeekAdapter ?: return null
        return (0 until adapter.itemCount).map { adapter.entryAt(it) }
    }

    private fun ListActivity.peekedEntries(folder: File): List<BookEntry> = peekedEntriesOrNull(folder)!!

    @Test
    fun folderPeekCarriesDetectedDirections() {
        val extras = extrasWithBooks()
        val manga = File(extras, "Part 2.cbz")
        val context = ApplicationProvider.getApplicationContext<Application>()
        BookFactsCache(context).put(
            bookId(manga),
            BookFacts(1, 0, DirectionDetection.Detected(ReadingDirection.RTL, DirectionDetection.Source.COMIC_INFO))
        )
        val activity = launch()
        val entries = activity.peekedEntries(extras)
        assertEquals(ReadingDirection.RTL, entries.single { it.name == "Part 2.cbz" }.direction)
        assertEquals(ReadingDirection.LTR, entries.single { it.name == "Part 1.cbz" }.direction)
    }

    @Test
    fun folderPeekAppliesTheBrowseFilter() {
        val extras = extrasWithBooks()
        File(extras, "Sketch.png").writeBytes(TestImages.png(4, 6))
        val context = ApplicationProvider.getApplicationContext<Application>()
        Prefs(context).setFilter(Prefs.TAB_BROWSE, LibraryFilter(types = setOf(EntryType.FOLDER, EntryType.ARCHIVE)))
        val activity = launch()
        assertEquals(listOf("Part 1.cbz", "Part 2.cbz", "Part 10.cbz"), activity.peekedEntries(extras).map { it.name })
    }

    /** Visible texts under [view]. */
    private fun texts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is android.widget.TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test
    fun peekIntoAnEmptyFolderSaysSo() {
        val activity = launch()
        val entries = activity.peekedEntriesOrNull(File(book.parentFile, "Extras"))
        assertNull(entries)
        assertEquals(listOf(activity.getString(R.string.peek_folder_empty)), texts(activity.peek()))
    }

    /** Covers shown in the open peek's laid-out cells. */
    private fun ListActivity.peekCovers(): List<android.graphics.drawable.Drawable?> {
        val grid = peek().grid()
        grid.measure(
            View.MeasureSpec.makeMeasureSpec(grid.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(grid.height, View.MeasureSpec.EXACTLY)
        )
        grid.layout(grid.left, grid.top, grid.right, grid.bottom)
        idle(1000)
        return (0 until grid.childCount).map { grid.getChildAt(it).findViewById<android.widget.ImageView>(R.id.peek_cover).drawable }
    }

    /** The cells of [adapter] that showed their cover or settled without one, from now on. */
    private fun settled(adapter: CoverPeekAdapter): Set<Int> {
        val settled = HashSet<Int>()
        val before = adapter.onShown
        adapter.onShown = { position, exact ->
            before?.invoke(position, exact)
            settled += position
        }
        return settled
    }

    /** Covers shown in [extras]' peek with the library's covers setting [on]. */
    private fun folderPeekCovers(on: Boolean): List<android.graphics.drawable.Drawable?> {
        val extras = extrasWithBooks()
        Prefs(ApplicationProvider.getApplicationContext<Application>()).thumbnails = on
        val activity = launch()
        assertEquals(3, activity.peekedEntries(extras).size)
        activity.peekCovers()
        val grid = activity.peek().grid()
        // Covers on are made in the background; off, none is asked for, so none lands later either.
        if (on) idleUntil("every cover made") { (0 until grid.childCount).all { grid.getChildAt(it).findViewById<android.widget.ImageView>(R.id.peek_cover).drawable != null } }
        else idleUntil("peek covers settled") { !(grid.adapter as CoverPeekAdapter).busy }
        return (0 until grid.childCount).map { grid.getChildAt(it).findViewById<android.widget.ImageView>(R.id.peek_cover).drawable }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun folderPeekShowsCoversWhenTheLibraryDoes() {
        val covers = folderPeekCovers(on = true)
        assertEquals(3, covers.size)
        assertTrue(covers.all { it != null })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun folderPeekMakesNoCoversWhenTheLibraryShowsNone() {
        val covers = folderPeekCovers(on = false)
        assertEquals(3, covers.size)
        assertTrue(covers.all { it == null })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun folderPeekNotMakingCoversShowsOnlyThoseMade() {
        val extras = extrasWithBooks()
        val activity = launch()
        val entries = activity.peekedEntries(extras)
        val style = Prefs(activity).coverStyle
        assertTrue(minty.emanata.data.Thumbs.load(activity, entries[0], "UTF-8", 60, 90, style) != null)
        val adapter = CoverPeekAdapter(activity, entries, 60, 90, style, "UTF-8", showCovers = true, makeCovers = false) {}
        val settled = settled(adapter)
        val grid = RecyclerView(activity).apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(activity, 3)
            this.adapter = adapter
        }
        activity.findViewById<ViewGroup>(android.R.id.content).addView(grid, ViewGroup.LayoutParams(600, 600))
        grid.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        grid.layout(0, 0, 600, 600)
        idleUntil("every cell settled") { settled.containsAll((0 until grid.childCount).toList()) }
        val covers = (0 until grid.childCount).map { grid.getChildAt(it).findViewById<android.widget.ImageView>(R.id.peek_cover).drawable }
        assertEquals(listOf(true, false, false), covers.map { it != null })
        adapter.release()
    }

    /** Peeks into [path] from the selection's menu with [hold] stopping what it loads, and returns once it is [held]. */
    private fun ListActivity.peekHeld(path: String, hold: () -> Unit, held: () -> Boolean): PeekOverlay {
        longPress(path)
        idle()
        findViewById<View>(R.id.selection_more).performClick()
        idle()
        // Only the peek is stopped, not the list's own covers.
        awaitLeftoverWork()
        hold()
        val menu = moreMenu!!
        (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == MoreAction.PEEK }.performClick()
        idleUntil("the peek held", step = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)) }, done = held)
        return peek()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aClosedFolderPeekMakesNoMoreCovers() {
        val extras = extrasWithBooks()
        val activity = launch()
        val release = CountDownLatch(1)
        val held = AtomicInteger()
        // Covers start with their book's ID.
        val peek = activity.peekHeld(extras.absolutePath, {
            BookIds.hasher = Xxh3 { data, length ->
                held.incrementAndGet()
                release.await()
                Xxh3Port.hash(data, length)
            }
        }) { held.get() > 0 }
        val grid = peek.grid()
        val entries = (grid.adapter as CoverPeekAdapter).let { a -> (0 until a.itemCount).map { a.entryAt(it) } }.filter { BookIds.known(it.file) == null }
        val box = grid.getChildAt(0).findViewById<View>(R.id.peek_box).layoutParams
        peek.hide()
        assertTrue("a cover told to stop still runs", peek.busy)
        release.countDown()
        awaitLeftoverWork()
        assertFalse(peek.busy)
        assertEquals(emptyList<String>(), entries.filter { Thumbs.cached(activity, it, box.width, box.height, Prefs(activity).coverStyle) != null }.map { it.name })
    }

    @Test
    fun aPeekClosedWhileItsBookOpensLeavesNoFileOpen() {
        val shareDir = File(book.parentFile, "share").apply { mkdirs() }
        Fixtures.zip(File(shareDir, "far.cbz"), "01.png" to TestImages.png(9, 6), "02.png" to TestImages.png(9, 6))
        val fake = FakeRemoteFs(shareDir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        try {
            val prefs = Prefs(ApplicationProvider.getApplicationContext())
            prefs.lastPath = "/net/s1"
            prefs.thumbnails = false
            val activity = launch()
            val slow = CountDownLatch(1)
            val peek = activity.peekHeld("/net/s1/far.cbz", { fake.slow = slow }) { fake.held.get() > 0 }
            peek.hide()
            // Another peek, loaded at once, does not hide the first still opening its book.
            val entry = (activity.findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries().single()
            val box = Box(0f, 0f, 300f, 400f)
            peek.begin(entry, box, box, activity.lifecycleScope, "UTF-8", activity.cacheDir, false, PeekOverlay.Folder(null, CoverStyle(), { emptyList() }))
            val busy = peek.busy
            peek.hide()
            slow.countDown()
            awaitLeftoverWork()
            assertTrue("the first peek still opened its book", busy)
            assertEquals(0, fake.openFiles.get())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun spreadingFullyOnAFolderOpensIt() {
        val extras = extrasWithBooks()
        val activity = launch()
        activity.spread(extras, spread = 2000f)
        assertFalse(activity.peek().isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(extras.absolutePath, Prefs(activity).lastPath)
    }
}
