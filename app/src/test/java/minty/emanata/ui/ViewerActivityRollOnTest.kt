package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import androidx.core.view.children
import androidx.appcompat.widget.Toolbar
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiPicks
import minty.emanata.ai.ChainKind
import minty.emanata.compact.Handovers
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.data.ResumeMode
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.EmanataData
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.ShareSpeed
import minty.emanata.reader.Fixtures
import minty.emanata.reader.NameCharset
import minty.emanata.reader.PageSources
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Rolling a strip on into the next chapter keeps each chapter's data with its own Book ID. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityRollOnTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var first: File
    private lateinit var second: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).apply {
            pageMode = "continuous"
            readingDir = "ttb"
            resumeMode = ResumeMode.NO
        }
        library = Library(context)
        val dir = tmp.newFolder("books")
        first = book(dir, "a.cbz", pages = 3, seed = 1)
        second = book(dir, "b.cbz", pages = 3, seed = 2)
    }

    /** A chapter of [pages] far taller than the screen in a strip; [seed] makes its bytes its own. */
    private fun book(dir: File, name: String, pages: Int, seed: Int): File {
        val f = File(dir, name)
        ZipOutputStream(f.outputStream()).use { zip ->
            repeat(pages) {
                zip.putNextEntry(ZipEntry("p%02d.png".format(it)))
                zip.write(TestImages.png(10 + seed, 80))
                zip.closeEntry()
            }
        }
        return f
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private lateinit var controller: ActivityController<ViewerActivity>

    private fun launch(file: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, file.absolutePath)
        controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.strip(): RecyclerView = findViewById(R.id.viewer_vertical)

    private fun ViewerActivity.openPath(): String? = intent.getStringExtra(ViewerActivity.EXTRA_PATH)

    /** Scrolls the strip down half a screen at a time until [done], named [what]. */
    private fun ViewerActivity.scrollUntil(what: String, done: () -> Boolean) {
        val strip = strip()
        idleUntil(what, step = { strip.scrollBy(0, strip.height / 2); idle() }, done = done)
    }

    /** Opens [first], waits for [second] to be laid in behind it and scrolls on into it. */
    private fun rollOn(): ViewerActivity {
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        assertEquals(6, viewer.strip().adapter?.itemCount)
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertEquals(second.absolutePath, viewer.openPath())
        return viewer
    }

    @Test
    fun theNextChaptersProgressIsItsOwn() {
        val a = bookId(first)
        val b = bookId(second)
        assertNotEquals(a, b)
        rollOn()
        controller.pause().stop()
        assertEquals(2, library.historyFor(a)?.page)
        assertEquals(first.absolutePath, library.historyFor(a)?.path)
        assertEquals(second.absolutePath, library.historyFor(b)?.path)
        assertEquals(first.absolutePath, library.pathOf(a))
        assertEquals(second.absolutePath, library.pathOf(b))
    }

    @Test
    fun theToolbarNamesTheBookScrolledInto() {
        val viewer = rollOn()
        assertEquals("b", viewer.findViewById<Toolbar>(R.id.viewer_toolbar).title.toString())
    }

    @Test
    fun aDamagedNextChapterSaysPagesMayBeMissingOnceReached() {
        val pages = Array(4) { Fixtures.entry("p%02d.png".format(it), TestImages.png(12, 80)) }
        // The last page's header, after the RAR's signature, main header and the pages before it.
        val header = 7 + 13 + pages.take(3).sumOf { (name, bytes) -> 32 + name.length + bytes.size }
        val damaged = Fixtures.rar4Bytes(*pages).also { it[header] = (it[header] + 1).toByte() }
        assertTrue(second.delete())
        second = File(second.parentFile, "b.cbr").apply { writeBytes(damaged) }
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        assertNull("not before it is reached", ShadowToast.getTextOfLatestToast())
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertEquals(context.getString(R.string.book_incomplete), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun reachingTheNextChaptersEndMarksItRead() {
        val b = bookId(second)
        val viewer = rollOn()
        assertFalse(library.isRead(b))
        viewer.scrollUntil("the book read") { library.isRead(b) }
        assertTrue(library.isRead(b))
    }

    @Test
    fun aBookmarkInTheNextChapterIsItsOwn() {
        val a = bookId(first)
        val b = bookId(second)
        val viewer = rollOn()
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark)
        assertTrue(library.bookmarksFor(a).isEmpty())
        assertEquals(listOf(second.absolutePath), library.bookmarksFor(b).map { it.path })
    }

    @Test
    fun theNextChapterRunsItsFoldersModels() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.aiEnabled = true
        library.setFolderAiPicks(second.parent!!, AiPicks.NONE)
        library.setAiPicks(ref(first), AiPicks.of(prefs))
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        assertEquals("its own", AiPicks.of(prefs).models, viewer.aiChainRun())
        assertEquals("the folder's: none", emptyList<AiModel>(), viewer.aiChainRun(ahead = true))
    }

    @Test
    fun theNextChapterRunsItsOwnDefaultChain() {
        library.setChainKind(ref(second), ChainKind.MANGA)
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        assertEquals(ChainKind.OTHER, viewer.aiKindRun())
        assertEquals(ChainKind.MANGA, viewer.aiKindRun(ahead = true))
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertEquals(ChainKind.MANGA, viewer.aiKindRun())
    }

    /** Opens the first book from a share set to [speed], waits until it is [ready] (named [what]), and returns the strip's page count. */
    private fun fromShare(speed: ShareSpeed, what: String, ready: ViewerActivity.() -> Boolean): Int {
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = speed))) { FakeRemoteFs(first.parentFile!!) }
        try {
            val viewer = launch(Remotes.file("/net/s1/a.cbz"))
            idleUntil(what) { viewer.ready() }
            return viewer.strip().adapter?.itemCount ?: 0
        } finally {
            controller.pause().stop().destroy()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Rebuilt in place on their share, their data not over yet: each has it before it opens, the one read on into too. */
    @Test
    fun booksOnAShareHaveTheDataOfThoseTheyReplacedAsTheyOpen() {
        val jobs = FileJobs(context, library, Prefs(context))
        for ((i, file) in listOf(first, second).withIndex()) {
            val old = BookId(i + 1L)
            val path = "/net/s1/${file.name}"
            library.setFavorite(BookRef(old, path), true)
            jobs.handovers.release(jobs.handovers.add(Handovers.Entry(old, bookId(file), path, path, false, intArrayOf(0, 1, 2), 3)))
        }
        assertEquals(6, fromShare(ShareSpeed.FAST, "the second book laid in behind") { (strip().adapter?.itemCount ?: 0) >= 6 })
        assertEquals(setOf(bookId(first), bookId(second)), library.favoriteBooks())
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    /** Not as the old one, without the page hidden there. */
    @Test
    fun aBookReplacedOnItsShareSinceItWasListedOpensAsTheNewOne() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(first.parentFile!!) }
        try {
            for (listed in Remotes.list("/net/s1")) library.setHiddenPages(BookRef(BookIds.of(listed), listed.path), setOf(1), 3)
            for ((i, file) in listOf(first, second).withIndex()) book(file.parentFile!!, file.name, pages = 4, seed = 5 + i)
            val viewer = launch(Remotes.file("/net/s1/a.cbz"))
            idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) > 4 }
            assertEquals(8, viewer.strip().adapter?.itemCount)
        } finally {
            controller.pause().stop().destroy()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Listed as the first book opened, replaced while that is read, and opened as the second is scrolled into. */
    @Test
    fun aNextChapterReplacedOnItsShareWhileReadingIsLaidInAsTheNewOne() {
        val third = book(first.parentFile!!, "c.cbz", pages = 3, seed = 3)
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(first.parentFile!!) }
        try {
            val viewer = launch(Remotes.file("/net/s1/a.cbz"))
            idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
            val listed = Remotes.list("/net/s1").single { it.name == "c.cbz" }
            val old = BookIds.of(listed)
            library.setHiddenPages(BookRef(old, listed.path), setOf(1), 3)
            book(third.parentFile!!, third.name, pages = 5, seed = 9)
            viewer.scrollUntil("the third book open") { viewer.openPath() == "/net/s1/c.cbz" }
            controller.pause().stop()
            assertNull(library.historyFor(old))
            assertEquals(5, library.historyFor(bookId(third))?.total)
        } finally {
            controller.destroy()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** As above, where its folder cannot be listed. */
    @Test
    fun aBookReplacedOnAShareThatDoesNotListItOpensAsTheNewOne() {
        val fake = FakeRemoteFs(first.parentFile!!)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        try {
            val listed = Remotes.list("/net/s1").first { it.name == first.name }
            library.setHiddenPages(BookRef(BookIds.of(listed), listed.path), setOf(1), 3)
            book(first.parentFile!!, first.name, pages = 4, seed = 5)
            fake.step = { what, _ -> if (what.startsWith("list")) throw RemoteException(RemoteException.Reason.MISSING) }
            val viewer = launch(Remotes.file(listed.path))
            assertEquals(4, viewer.strip().adapter?.itemCount)
        } finally {
            controller.pause().stop().destroy()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** A book being uploaded is no next chapter. */
    @Test
    fun aBookUploadedToAShareIsPassedOver() {
        assertTrue(second.renameTo(File(second.parentFile, "~b.cbz")))
        assertEquals(3, fromShare(ShareSpeed.FAST, "all the open started done") { openSettled() })
    }

    @Test
    fun onAShareWhereReadAheadIsSkippedTheNextChapterOpensOnlyWhenReached() {
        // Read-ahead is decided as the open lays the book out: once all the open started is done, none comes.
        assertEquals(3, fromShare(ShareSpeed.SLOW, "all the open started done") { openSettled() })
        assertEquals(6, fromShare(ShareSpeed.FAST, "the second book laid in behind") { (strip().adapter?.itemCount ?: 0) >= 6 })
    }

    @Test
    fun aBegunNextChapterIsNotLaidInAndKeepsItsPlace() {
        Prefs(context).resumeMode = ResumeMode.ASK
        library.addHistory(HistoryItem(second.absolutePath, second.name, 1, 3, 1L, bookId(second)))
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        assertEquals(3, viewer.strip().adapter?.itemCount)
        // Reached, it opens there instead.
        repeat(3) {
            viewer.findViewById<View>(R.id.btn_next_page).performClick()
            idle()
        }
        val opened = shadowOf(viewer).nextStartedActivity
        assertEquals(second.absolutePath, opened.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(ViewerActivity.KEPT_PAGE, opened.getIntExtra(ViewerActivity.EXTRA_PAGE, 0))
        assertEquals(1, library.pageFor(bookId(second)))
    }

    @Test
    fun anUnreadNextChapterLeftAtItsEndIsLaidIn() {
        Prefs(context).resumeMode = ResumeMode.YES
        library.addHistory(HistoryItem(second.absolutePath, second.name, 2, 3, 1L, bookId(second)))
        rollOn()
    }

    @Test
    fun aJumpAheadShowsATallPageFromItsTop() {
        val viewer = launch(book(tmp.newFolder("alone"), "c.cbz", pages = 9, seed = 3))
        val strip = viewer.strip()
        val lm = strip.layoutManager as LinearLayoutManager
        val seek = viewer.findViewById<SeekBar>(R.id.viewer_seek)
        for (page in listOf(6, 2, 7)) {
            shadowOf(seek).onSeekBarChangeListener.onProgressChanged(seek, page, true)
            idle()
            assertEquals("page $page", page to 0, lm.findFirstVisibleItemPosition() to lm.findViewByPosition(page)!!.top)
            assertTrue(lm.findViewByPosition(page)!!.height > strip.height)
            assertEquals(page, seek.progress)
        }
    }

    @Test
    fun aNextChapterWithADirectionOfItsOwnIsNotLaidInAsAStrip() {
        library.setBookLayout(ref(second), FolderLayout.Direction("ltr"))
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        assertEquals(3, viewer.strip().adapter?.itemCount)
        // Reached, it opens by itself, in its own direction.
        repeat(3) {
            viewer.findViewById<View>(R.id.btn_next_page).performClick()
            idle()
        }
        assertEquals(second.absolutePath, shadowOf(viewer).nextStartedActivity.getStringExtra(ViewerActivity.EXTRA_PATH))
    }

    @Test
    fun aNextChapterWithTheSameDirectionOfItsOwnIsLaidIn() {
        library.setBookLayout(ref(first), FolderLayout.Direction("ttb"))
        library.setBookLayout(ref(second), FolderLayout.Direction("ttb"))
        rollOn()
    }

    @Test
    fun aChapterRolledIntoWithItsOwnNameCharsetOpensAgainAtItsPage() {
        val names = listOf("表紙.png", "目次.png", "第一話.png", "第二話.png", "あとがき.png", "奥付.png", "裏表紙.png", "001.png")
        ZipOutputStream(second.outputStream(), Charset.forName("Shift_JIS")).use { zip ->
            names.forEachIndexed { i, n ->
                zip.putNextEntry(ZipEntry(n))
                zip.write(TestImages.png(20 + i, 200))
                zip.closeEntry()
            }
        }
        val auto = PageSources.pageKeys(second, NameCharset.AUTO, context.cacheDir)!!
        val own = PageSources.pageKeys(second, "windows-1251", context.cacheDir)!!
        // The first page the two charsets give another place.
        val page = auto.indices.first { auto[it] != own[it] }
        library.setNameCharset(ref(second), "windows-1251")
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 3 + names.size }
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        val seek = viewer.findViewById<SeekBar>(R.id.viewer_seek)
        shadowOf(seek).onSeekBarChangeListener.onProgressChanged(seek, page, true)
        idle()
        assertEquals(page, seek.progress)
        // Opens the book again at the page shown.
        val adapter = viewer.pageAdapter
        Prefs(context).hideScannerTags = true
        idleUntil("the book open again") { viewer.pageAdapter.let { it != null && it !== adapter } && viewer.openSettled() }
        assertEquals(page, seek.progress)
    }

    @Test
    fun aDirectionPickedInAChapterRolledIntoIsKeptForItWhereItHasItsOwn() {
        library.setBookLayout(ref(second), FolderLayout.Direction("ttb"))
        val viewer = rollOn()
        ReaderSheet(viewer).tap(R.id.btn_dir_ltr)
        assertEquals("ltr", library.bookLayout(bookId(second))?.dir)
        assertNull(library.folderLayout(second.parent!!))
        assertNull(library.bookLayout(bookId(first)))
    }

    /** The next chapter, made anew: pages of [heights], 100 px wide, and a ComicInfo.xml of [info] when given. */
    private fun next(info: String? = null, heights: List<Int> = listOf(800, 800, 800)) = pagesOf(second, heights, info)

    private fun pagesOf(file: File, heights: List<Int>, info: String? = null) {
        val pages = heights.mapIndexed { i, h -> Fixtures.entry("p%02d.png".format(i), TestImages.png(100, h)) }
        val comicInfo = info?.let { listOf(Fixtures.entry("ComicInfo.xml", "<ComicInfo>$it</ComicInfo>".toByteArray())) }.orEmpty()
        Fixtures.zip(file, *(pages + comicInfo).toTypedArray())
    }

    /** ComicInfo's Emanata data naming [dir], confirmed. */
    private fun confirmed(dir: ReadingDirection) = EmanataData(direction = BookMetadata.Direction(dir, BookMetadata.From.BOOK, vetted = true)).xml()

    private fun ViewerActivity.continuous() = strip().visibility == View.VISIBLE

    /** The first chapter opens as a strip that does not hold the second one's pages. */
    private fun assertOpensByItself() {
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        assertTrue(viewer.continuous())
        assertEquals(3, viewer.strip().adapter?.itemCount)
    }

    @Test
    fun aNextChapterWithAConfirmedDirectionInItsDataOpensByItself() {
        next(confirmed(ReadingDirection.LTR))
        assertOpensByItself()
        // Read in only once it opens.
        assertFalse(library.embedSeeded(bookId(second)))
        assertFalse(launch(second).continuous())
    }

    @Test
    fun aNextChapterDetectedRightToLeftOpensByItself() {
        next("<Manga>YesAndRightToLeft</Manga>")
        assertOpensByItself()
        assertFalse(launch(second).continuous())
    }

    @Test
    fun aNextChapterLaidInForItsFoldersDirectionOpensByItselfOnceThatIsAutoAgain() {
        next("<Manga>YesAndRightToLeft</Manga>")
        library.setFolderLayout(first.parent!!, FolderLayout.Direction("ttb"))
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { viewer.strip().adapter?.itemCount == 6 }
        ReaderSheet(viewer).tap(R.id.btn_dir_auto).dialog.dismiss()
        idleUntil("the next book looked at again") { viewer.openSettled() }
        assertTrue(viewer.continuous())
        assertEquals(3, viewer.strip().adapter?.itemCount)
    }

    @Test
    fun aDirectionDetectedForTheNextChapterCountsOnlyWhileDetectionIsOn() {
        next("<Manga>YesAndRightToLeft</Manga>")
        Prefs(context).detectDirection = false
        rollOn()
    }

    /** Paged by default, the first chapter a strip by a Yes to the question about its tall pages. */
    private fun firstReadsAsAStripForItsTallPages() {
        Prefs(context).apply {
            pageMode = "paged"
            readingDir = "ltr"
            detectDirection = false
        }
        library.setTallStrip(ref(first), true)
    }

    @Test
    fun aNextChapterKeptFromReadingAsAStripOpensByItself() {
        firstReadsAsAStripForItsTallPages()
        library.setTallStrip(ref(second), false)
        assertOpensByItself()
        assertFalse(launch(second).continuous())
    }

    @Test
    fun aNextChapterNotAskedAboutItsTallPagesReadsOnInTheStrip() {
        firstReadsAsAStripForItsTallPages()
        val viewer = rollOn()
        idle()
        assertTrue(viewer.continuous())
        assertEquals(second.absolutePath, viewer.openPath())
    }

    @Test
    fun slicesReadOnIntoSlicesWithADirectionOfTheirOwn() {
        Prefs(context).apply {
            pageMode = "paged"
            readingDir = "ltr"
        }
        pagesOf(first, listOf(300, 380, 260, 450, 320))
        next(heights = listOf(310, 390, 270, 460, 330))
        library.setBookLayout(ref(second), FolderLayout.Direction("ttb"))
        val viewer = launch(first)
        assertTrue(viewer.continuous())
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 10 }
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertTrue(viewer.continuous())
        // Its slices are known to be its own: its direction handed back, they still read as one.
        ReaderSheet(viewer).tap(R.id.btn_dir_auto)
        idleUntil("its direction detected") { viewer.openSettled() }
        assertTrue(viewer.continuous())
    }

    @Test
    fun aChapterRolledIntoHasItsEmbeddedDataReadIn() {
        next(confirmed(ReadingDirection.TTB))
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        assertNull(library.bookLayout(bookId(second)))
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertEquals(FolderLayout.Direction("ttb"), library.bookLayout(bookId(second)))
        assertTrue(viewer.continuous())
    }

    @Test
    fun screenReadersHearWhichChapterAPageInSightIsOf() {
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        val strip = viewer.strip()
        // Pages here do not decode, which is said after their names.
        val failed = ", " + viewer.getString(R.string.error_load)
        fun names() = strip.children.map { (strip.getChildViewHolder(it) as PageAdapter.PageHolder).images[0].createAccessibilityNodeInfo().contentDescription?.toString()?.substringBefore(failed) }.toList()
        assertEquals("Page 1", names().first())
        viewer.scrollUntil("the second book's first page in sight") { strip.findViewHolderForAdapterPosition(3) != null }
        assertEquals(first.absolutePath, viewer.openPath())
        assertEquals(listOf("Page 3", "Next chapter, Page 1"), names())
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertTrue(names().toString(), names().all { it == "Page 1" || it == "Page 2" || it == "Previous chapter, Page 3" })
        assertTrue(names().toString(), "Page 1" in names())
    }
}
