package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.ChainKind
import minty.emanata.ai.DeJpegTest
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelNames
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.PageEnhancer
import minty.emanata.data.AiSuggest
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.Thumbs
import minty.emanata.data.TwoPage
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.NetSkip
import minty.emanata.net.Remotes
import minty.emanata.net.ShareSpeed
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import minty.emanata.testing.CompactedPage
import minty.emanata.testing.CoverLooks
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.CountDownLatch
import kotlin.random.Random

/** The reader offers a quick cleanup for a folder of low-quality JPEGs, uses it by itself, or keeps quiet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityAiSuggestTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val downloads = OfflineDownloads()

    @get:Rule
    internal val compacted = CompactedPage()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var library: Library

    /** Which models run is what is tested, not their pages: none is processed. */
    private class Idle : PageEnhancer {
        override val worker: CoroutineDispatcher = Dispatchers.Main

        override fun enhances(source: PageSource): Boolean = false

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome = AiOutcome.Later
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.detectDirection = false
        prefs.twoPage = TwoPage.OFF
        prefs.modelAsk = false
        prefs.aiEnabled = true
        ViewerActivity.enhancerOf = { Idle() }
    }

    @After
    fun tearDown() {
        ViewerActivity.enhancerOf = { it }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun jpeg(quality: Int, width: Int = 64): ByteArray =
        DeJpegTest.jpeg(Bitmap.createBitmap(width, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, quality)

    private val folder by lazy { tmp.newFolder("series") }

    /** Makes each book's bytes its own: books alike are one book. */
    private var made = 0

    /** A book of [pages] JPEG pages of [quality] in [dir], in an archive of its own shape. */
    private fun book(name: String = "Sample v01.cbz", quality: Int = 75, dir: File = folder, pages: Int = 6): File {
        val page = jpeg(quality, width = 64 + made++)
        return Fixtures.zip(File(dir, name), *Array(pages) { Fixtures.entry("p%02d.jpg".format(it), page) })
    }

    private fun intent(path: String) = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path)

    /** Waits for what an open starts, the clock moving on a little for what it puts off. */
    private fun settle(viewer: ViewerActivity) =
        idleUntil("the book open and all its open started done", step = { pass(1) }) { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && scanned(viewer) }

    /** True once the open book's first page showed and nothing its open started runs. */
    private fun scanned(viewer: ViewerActivity) = viewer.openSettled() && viewer.scansStarted

    private fun open(path: String, focus: Boolean = true): ActivityController<ViewerActivity> {
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent(path)).setup().windowFocusChanged(focus)
        settle(c.get())
        return c
    }

    private fun open(book: File, focus: Boolean = true) = open(book.path, focus)

    private fun close(c: ActivityController<ViewerActivity>) {
        c.pause().stop().destroy()
    }

    /** What the bar says; null while none shows. */
    private fun said(viewer: ViewerActivity): String? =
        if (viewer.note.shown) viewer.findViewById<TextView>(R.id.viewer_note_text).text.toString() else null

    private fun buttons(viewer: ViewerActivity): List<Button> =
        viewer.findViewById<ViewGroup>(R.id.viewer_note_buttons).let { row -> (0 until row.childCount).map { row.getChildAt(it) as Button } }

    private fun tap(viewer: ViewerActivity, label: Int) {
        assertTrue("a bar shows", viewer.note.shown)
        buttons(viewer).single { it.text.toString() == context.getString(label) }.performClick()
        idle()
    }

    private val quick = BuiltInModels.QUICK
    private val asked = context.getString(R.string.ai_suggest_ask, ModelNames.short(quick))
    private val used = context.getString(R.string.ai_suggest_used, ModelNames.short(quick))
    private val quickOnly = AiPicks(mapOf(AiStep.ARTIFACTS to quick.id))

    private fun picks(dir: File = folder) = library.folderAiPicks(dir.path)

    private fun runs(viewer: ViewerActivity) = viewer.aiChainRun()!!.map { it.id }

    @Test
    fun useCleansUpTheFoldersBooksAndKeepsTheirUpscaler() {
        assertEquals("asks by default", AiSuggest.ASK, prefs.aiSuggest)
        val c = open(book())
        val viewer = c.get()
        assertEquals(asked, said(viewer))
        assertEquals(listOf(R.string.ai_suggest_use, R.string.ai_suggest_no, R.string.ai_suggest_always).map(context::getString), buttons(viewer).map { it.text.toString() })
        assertNull("nothing changes unasked", picks())
        tap(viewer, R.string.ai_suggest_use)
        assertNull(said(viewer))
        assertEquals(quickOnly, picks())
        assertEquals(listOf(quick.id, ModelCatalog.DEFAULT_UPSCALE), runs(viewer))
        assertEquals(AiSuggest.ASK, prefs.aiSuggest)
        close(c)

        val next = open(book("Sample v02.cbz")).get()
        assertNull("answered for the whole folder", said(next))
        assertEquals(listOf(quick.id, ModelCatalog.DEFAULT_UPSCALE), runs(next))
        val elsewhere = open(book("Other v01.cbz", dir = tmp.newFolder("other"))).get()
        assertEquals("another folder is asked about", asked, said(elsewhere))
        assertEquals(listOf(ModelCatalog.DEFAULT_UPSCALE), runs(elsewhere))
    }

    @Test
    fun noKeepsTheFolderQuiet() {
        val c = open(book())
        tap(c.get(), R.string.ai_suggest_no)
        assertNull(picks())
        assertTrue(library.aiSuggestDeclined(folder.path))
        close(c)
        assertNull(said(open(book("Sample v02.cbz")).get()))
    }

    @Test
    fun alwaysUsesItHereAndInEveryFolderFromNowOn() {
        val c = open(book())
        tap(c.get(), R.string.ai_suggest_always)
        assertEquals(AiSuggest.AUTO, prefs.aiSuggest)
        assertEquals(quickOnly, picks())
        close(c)
        val other = tmp.newFolder("other")
        val viewer = open(book("Other v01.cbz", dir = other)).get()
        assertEquals(used, said(viewer))
        assertEquals(quickOnly, picks(other))
        assertEquals(listOf(quick.id, ModelCatalog.DEFAULT_UPSCALE), runs(viewer))
    }

    @Test
    fun usedByItselfUndoTakesItBackForGood() {
        prefs.aiSuggest = AiSuggest.AUTO
        val c = open(book())
        assertEquals(used, said(c.get()))
        assertEquals(listOf(context.getString(R.string.ai_suggest_undo)), buttons(c.get()).map { it.text.toString() })
        assertEquals(quickOnly, picks())
        tap(c.get(), R.string.ai_suggest_undo)
        assertNull(picks())
        assertEquals(listOf(ModelCatalog.DEFAULT_UPSCALE), runs(c.get()))
        close(c)
        val next = open(book("Sample v02.cbz")).get()
        assertNull(said(next))
        assertNull("not used again", picks())
    }

    @Test
    fun aBookOfFinePagesIsLeftAlone() {
        assertNull(said(open(book(quality = 90)).get()))
        val png = TestImages.png(64, 96)
        val pngs = Fixtures.zip(File(folder, "Sample v02.cbz"), *Array(6) { Fixtures.entry("p%02d.png".format(it), png) })
        assertNull(said(open(pngs).get()))
    }

    @Test
    fun aCompactedBookIsOfferedTheCleanupItsJpegsWere() {
        fun pages(name: String, page: ByteArray) = Fixtures.zip(File(folder, name), *Array(6) { Fixtures.entry("p%02d.jxl".format(it), page) })
        assertNull("no JPEG inside", said(open(pages("Sample v01.cbz", compacted.without)).get()))
        assertEquals(asked, said(open(pages("Sample v02.cbz", compacted.jxl)).get()))
    }

    @Test
    fun thePagesInTheMiddleDecideNotTheCover() {
        val low = jpeg(75)
        val fine = jpeg(95)
        fun mixed(name: String, isLow: (Int) -> Boolean) =
            Fixtures.zip(File(folder, name), *Array(9) { Fixtures.entry("p%02d.jpg".format(it), if (isLow(it)) low else fine) })
        // Of 9 pages, 3 to 5 are judged.
        assertNull(said(open(mixed("a.cbz") { it !in 3..5 }).get()))
        assertEquals(asked, said(open(mixed("b.cbz") { it in 3..5 }).get()))
    }

    /** Opens a low-quality book named [name] once [set] did its part: nothing is said or picked. */
    private fun quiet(name: String, set: (File) -> Unit) {
        val dir = tmp.newFolder(name)
        val file = book(dir = dir)
        set(file)
        val was = picks(dir)
        val c = open(file)
        assertNull(name, said(c.get()))
        assertEquals(name, was, picks(dir))
        close(c)
    }

    @Test
    fun itKeepsQuietWhereAChoiceWasMade() {
        quiet("book") { library.setAiPicks(BookRef(BookIds.find(it)!!, it.path), AiPicks.of(prefs)) }
        quiet("folder") { library.setFolderAiPicks(it.parent!!, AiPicks(mapOf(AiStep.UPSCALE to ModelCatalog.DEFAULT_UPSCALE))) }
        quiet("off here") { library.setFolderAiPicks(it.parent!!, AiPicks.NONE) }
        quiet("declined") { library.setAiSuggestDeclined(it.parent!!, true) }
        prefs.aiSuggest = AiSuggest.OFF
        quiet("no suggestions") { }
        prefs.aiSuggest = AiSuggest.ASK
        prefs.aiEnabled = false
        quiet("AI off") { }
        prefs.aiEnabled = true
        // The chain it runs cleans up already.
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK_SMOOTH.id)
        quiet("cleaned up") { }
        prefs.setAiModel(AiStep.ARTIFACTS, null)
        assertEquals("said without any of these", asked, said(open(book(dir = tmp.newFolder("plain"))).get()))
    }

    @Test
    fun aFolderPickedForWithoutAModelOrWithADefaultChainIsAskedAbout() {
        // "This folder" tapped, nothing picked.
        library.setFolderAiPicks(folder.path, AiPicks())
        prefs.aiSuggest = AiSuggest.AUTO
        val viewer = open(book()).get()
        assertEquals(used, said(viewer))
        tap(viewer, R.string.ai_suggest_undo)
        assertEquals("as it was", AiPicks(), picks())
        // Manga or Everything else is a default chain, not models of its own.
        prefs.aiSuggest = AiSuggest.ASK
        val other = tmp.newFolder("other")
        library.setFolderChainKind(other.path, ChainKind.MANGA)
        assertEquals(context.getString(R.string.ai_suggest_ask, ModelNames.short(BuiltInModels.QUICK_MANGA)), said(open(book(dir = other)).get()))
    }

    @Test
    fun aSolidArchiveIsNotReadAheadForIt() {
        val page = jpeg(75)
        val solid = File(folder, "Sample v01.cbr").apply {
            writeBytes(Fixtures.rar5Bytes(*Array(6) { Fixtures.entry("p%02d.jpg".format(it), page) }, solid = true))
        }
        prefs.suggestRepack = false
        assertNull(said(open(solid).get()))
        val plain = File(folder, "Sample v02.cbr").apply {
            writeBytes(Fixtures.rar5Bytes(*Array(6) { Fixtures.entry("p%02d.jpg".format(it), page) }))
        }
        assertEquals(asked, said(open(plain).get()))
    }

    @Test
    fun aDocumentOfAnotherAppIsLeftAlone() {
        val dir = File(context.cacheDir, "handed").apply { mkdirs() }
        assertNull(said(open(book(dir = dir)).get()))
        assertNull(picks(dir))
    }

    @Test
    fun batterySaverPausesIt() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        power.setIsPowerSaveMode(true)
        context.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        idle()
        try {
            assertNull(said(open(book()).get()))
        } finally {
            power.setIsPowerSaveMode(false)
            context.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            idle()
        }
    }

    @Test
    fun aShareOnAMeteredConnectionIsNotReadForIt() {
        val share = tmp.newFolder("share")
        // Past its image, each page is noise, so every page is read from the share on its own.
        val pages = Array(40) { i -> Fixtures.entry("p%02d.jpg".format(i), jpeg(75) + Random(i).nextBytes(128 * 1024)) }
        val file = Fixtures.zip(File(share, "Sample v01.cbz"), *pages)
        val fake = FakeRemoteFs(share)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        val probe = Metered.probe
        // Any read of the pages judged, 19 to 21, waits here; opening the book reads the first few.
        val latch = CountDownLatch(1)
        try {
            Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true) }
            Metered.forget()
            fake.slowReads = file.length() * 39 / 80..file.length() * 43 / 80
            fake.slow = latch
            val c = open("/net/s1/Sample v01.cbz")
            assertNull(said(c.get()))
            assertEquals("the middle is not read", 0, fake.held.get())
            close(c)
            latch.countDown()

            Metered.probe = probe
            Metered.forget()
            assertEquals(asked, said(open("/net/s1/Sample v01.cbz").get()))
        } finally {
            latch.countDown()
            Metered.probe = probe
            Metered.forget()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun aShareNoLongerHeldBackIsJudgedWhileOpen() {
        val share = tmp.newFolder("share")
        book(dir = share)
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = ShareSpeed.SLOW))) { FakeRemoteFs(share) }
        try {
            prefs.slowSkip = prefs.slowSkip + NetSkip.ANY
            idle()
            val viewer = open("/net/s1/Sample v01.cbz").get()
            assertNull(said(viewer))
            prefs.slowSkip = prefs.slowSkip - NetSkip.ANY
            idle()
            settle(viewer)
            assertEquals(asked, said(viewer))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /**
     * Opens a book of low-quality pages behind a wraparound cover, whose direction, right to left,
     * is found after its first page shows, once [meanwhile] ran on the settled rest of the open.
     */
    private fun openFoundLate(meanwhile: (ActivityController<ViewerActivity>) -> Unit = {}, then: (ActivityController<ViewerActivity>) -> Unit) {
        val detector = Thumbs.detector
        val look = CountDownLatch(1)
        Thumbs.clear(context)
        try {
            Thumbs.detector = { CoverLooks.titleOnRed { look.await() } }
            prefs.detectDirection = true
            val inner = DeJpegTest.jpeg(Bitmap.createBitmap(650, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, 75)
            val file = Fixtures.zip(
                File(folder, "Series C 01.cbz"), Fixtures.entry("00.png", CoverLooks.wraparound()), Fixtures.entry("01.jpg", inner), Fixtures.entry("02.jpg", inner)
            )
            val c = Robolectric.buildActivity(ViewerActivity::class.java, intent(file.path)).setup().windowFocusChanged(true)
            val viewer = c.get()
            idleUntil("the scans under way") { viewer.scansStarted }
            pass(500)
            assertNull("nothing said before the direction is known", said(viewer))
            meanwhile(c)
            look.countDown()
            settle(viewer)
            then(c)
        } finally {
            look.countDown()
            Thumbs.detector = detector
            Thumbs.clear(context)
        }
    }

    private val quickManga = BuiltInModels.QUICK_MANGA
    private val askedManga = context.getString(R.string.ai_suggest_ask, ModelNames.short(quickManga))

    @Test
    fun aDirectionFoundLatePicksTheMangaCleanup() = openFoundLate { c ->
        assertEquals(ChainKind.MANGA, c.get().aiKindRun())
        assertEquals(askedManga, said(c.get()))
    }

    private fun turnAPage(c: ActivityController<ViewerActivity>) {
        c.get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(1, false)
        idle()
    }

    @Test
    fun aDirectionFoundOncePagesTurnedPicksTheCleanupOfTheNextOpen() {
        prefs.aiSuggest = AiSuggest.AUTO
        openFoundLate(::turnAPage) { c ->
            val viewer = c.get()
            assertEquals("read on as it opened", ChainKind.OTHER, viewer.aiKindRun())
            assertEquals(context.getString(R.string.ai_suggest_used, ModelNames.short(quickManga)), said(viewer))
            assertEquals(AiPicks(mapOf(AiStep.ARTIFACTS to quickManga.id)), picks())
            val next = open(viewer.intent.getStringExtra(ViewerActivity.EXTRA_PATH)!!).get()
            assertEquals(ChainKind.MANGA, next.aiKindRun())
        }
    }

    @Test
    fun aDirectionPickedOverOneFoundLateDecidesTheCleanup() = openFoundLate({
        turnAPage(it)
        it.windowFocusChanged(false)
    }) { c ->
        ReaderSheet(c.get()).tap(R.id.btn_dir_rtl).tap(R.id.btn_dir_ltr).dialog.dismiss()
        c.windowFocusChanged(true)
        idle()
        assertEquals(asked, said(c.get()))
    }

    @Test
    fun aDirectionFoundLateLeavesTheChainThatCleansUp() {
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK_SMOOTH.id, ChainKind.OTHER)
        openFoundLate { c ->
            assertEquals(ChainKind.MANGA, c.get().aiKindRun())
            assertEquals(askedManga, said(c.get()))
        }
    }

    @Test
    fun aDirectionFoundLateMovesToAChainThatCleansUp() {
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK_SMOOTH.id, ChainKind.MANGA)
        openFoundLate(::turnAPage) { c ->
            assertEquals(ChainKind.OTHER, c.get().aiKindRun())
            assertNull(said(c.get()))
        }
    }

    @Test
    fun itWaitsBehindADialogAndStaysWhileOneCoversIt() {
        prefs.aiSuggest = AiSuggest.AUTO
        val c = open(book(), focus = false)
        val viewer = c.get()
        assertNull(said(viewer))
        assertNull("not used unseen", picks())
        c.windowFocusChanged(true)
        idle()
        assertEquals(used, said(viewer))
        c.windowFocusChanged(false)
        pass(2 * ReaderNote.SHOW_MS)
        assertEquals(used, said(viewer))
        c.windowFocusChanged(true)
        pass(ReaderNote.SHOW_MS)
        assertNull(said(viewer))
    }

    /** Leaves [c]'s reader for Settings, makes [change] there and comes back. */
    private fun inSettings(c: ActivityController<ViewerActivity>, change: () -> Unit) {
        c.windowFocusChanged(false)
        c.pause().stop()
        change()
        idle()
        c.start().resume().windowFocusChanged(true)
        idle()
    }

    @Test
    fun anOfferSettingsMadePointlessGoes() {
        fun goes(name: String, change: () -> Unit) {
            val dir = tmp.newFolder(name)
            val c = open(book(dir = dir))
            assertEquals(name, asked, said(c.get()))
            inSettings(c, change)
            assertNull(name, said(c.get()))
            assertNull(name, picks(dir))
            close(c)
        }
        goes("suggestions off") { prefs.aiSuggest = AiSuggest.OFF }
        prefs.aiSuggest = AiSuggest.ASK
        goes("AI off") { prefs.aiEnabled = false }
        prefs.aiEnabled = true
        goes("cleaned up") { prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK_SMOOTH.id) }
        prefs.setAiModel(AiStep.ARTIFACTS, null)
        goes("another cleanup") { prefs.readingDir = "rtl" }
    }

    @Test
    fun anOfferSettingsLeftAloneStays() {
        val c = open(book())
        inSettings(c) { prefs.aiPaceWarn = false }
        assertEquals(asked, said(c.get()))
        tap(c.get(), R.string.ai_suggest_use)
        assertEquals(quickOnly, picks())
    }

    @Test
    fun undoStaysOnceSuggestionsAreSwitchedOff() {
        prefs.aiSuggest = AiSuggest.AUTO
        val c = open(book())
        inSettings(c) { prefs.aiSuggest = AiSuggest.OFF }
        assertEquals(used, said(c.get()))
        tap(c.get(), R.string.ai_suggest_undo)
        assertNull(picks())
    }

    @Test
    fun whatWaitedIsDroppedOnceItNoLongerHolds() {
        val c = open(book(), focus = false)
        library.setFolderAiPicks(folder.path, AiPicks.NONE)
        c.windowFocusChanged(true)
        idle()
        assertNull(said(c.get()))
        assertEquals(AiPicks.NONE, picks())
    }

    @Test
    fun aDirectionPickedWhileItWaitsPicksTheCleanup() {
        val c = open(book(), focus = false)
        ReaderSheet(c.get()).tap(R.id.btn_dir_rtl).dialog.dismiss()
        c.windowFocusChanged(true)
        idle()
        assertEquals(context.getString(R.string.ai_suggest_ask, ModelNames.short(BuiltInModels.QUICK_MANGA)), said(c.get()))
    }

    @Test
    fun itFollowsTheBarBeforeIt() {
        val c = open(book(), focus = false)
        val viewer = c.get()
        viewer.note.show("Another", emptyList())
        c.windowFocusChanged(true)
        idle()
        assertEquals("Another", said(viewer))
        pass(ReaderNote.SHOW_MS)
        assertEquals(asked, said(viewer))
    }

    @Test
    fun itWaitsForAnotherBarAndForTheSheet() {
        val c = open(book(), focus = false)
        val viewer = c.get()
        viewer.note.show("Another", emptyList())
        c.windowFocusChanged(true)
        idle()
        assertEquals("Another", said(viewer))
        val sheet = ReaderSheet(viewer)
        assertNull("the sheet takes the bar away", said(viewer))
        sheet.dialog.dismiss()
        c.windowFocusChanged(true)
        idle()
        assertEquals(asked, said(viewer))
    }

    @Test
    fun unansweredOnlyTheNextReaderAsksAgain() {
        val c = open(book())
        val viewer = c.get()
        assertEquals(asked, said(viewer))
        pass(ReaderNote.SHOW_MS)
        assertNull(said(viewer))
        val second = book("Sample v02.cbz")
        c.newIntent(intent(second.path))
        settle(viewer)
        assertNull("once per reader", said(viewer))
        assertNull(picks())
        assertFalse(library.aiSuggestDeclined(folder.path))
        close(c)
        assertNotNull(said(open(second).get()))
    }

    @Test
    fun aChapterRolledIntoIsJudgedToo() {
        prefs.pageMode = "continuous"
        prefs.readingDir = "ttb"
        prefs.autoNext = true
        val png = TestImages.png(12, 90)
        Fixtures.zip(File(folder, "a.cbz"), *Array(3) { Fixtures.entry("p%02d.png".format(it), png) })
        val tall = DeJpegTest.jpeg(Bitmap.createBitmap(16, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, 75)
        val next = Fixtures.zip(File(folder, "b.cbz"), *Array(3) { Fixtures.entry("p%02d.jpg".format(it), tall) })
        val viewer = open(File(folder, "a.cbz")).get()
        assertNull(said(viewer))
        val strip = viewer.findViewById<RecyclerView>(R.id.viewer_vertical)
        idleUntil("the next chapter laid in behind") { (strip.adapter?.itemCount ?: 0) >= 6 }
        idleUntil("the next chapter open", step = { strip.scrollBy(0, strip.height / 2); idle() }) {
            viewer.intent.getStringExtra(ViewerActivity.EXTRA_PATH) == next.absolutePath
        }
        settle(viewer)
        assertEquals(asked, said(viewer))
    }
}
