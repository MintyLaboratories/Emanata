package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.PageEnhancer
import minty.emanata.ai.ReaderAi
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration

/** The reader says when AI can't keep up with the reading pace: after 10 dwelt pages, once an hour per chain, unless switched off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityAiPaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** AI on asks for the default upscaler: kept off the network. */
    @get:Rule
    val downloads = OfflineDownloads()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs

    /** Pages processed in the reader's place: never in time while [slow] (put off, as by heat), else at once. */
    private inner class Work(private val ai: ReaderAi) : PageEnhancer {
        override val worker: CoroutineDispatcher = Dispatchers.Main

        override fun enhances(source: PageSource): Boolean = true

        /** Books whose pages are named "b…" have a chain of their own; others run [ai]'s. */
        override fun chainKey(source: PageSource): String? = if (source.pageName(0)?.startsWith("b") == true) "own chain" else ai.chainKey(source)

        override fun runs(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = true

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome = if (slow) AiOutcome.Later else AiOutcome.Done(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
    }

    @Volatile
    private var slow = true

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.detectDirection = false
        prefs.twoPage = TwoPage.OFF
        prefs.aiEnabled = true
        ViewerActivity.enhancerOf = { Work(it) }
    }

    /** The wall clock the alerts' hour is judged on. */
    private var now = 1_000_000L

    @Before
    fun clock() {
        ViewerActivity.keepUpClock = { now }
    }

    @After
    fun tearDown() {
        ViewerActivity.enhancerOf = { it }
        ViewerActivity.keepUpClock = System::currentTimeMillis
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** A book of [pages] portrait pages named [prefix]00.png on. */
    private fun book(name: String, pages: Int = 24, prefix: String = "p"): File =
        Fixtures.zip(File(tmp.newFolder(), name), *(0 until pages).map { Fixtures.entry("$prefix%02d.png".format(it), TestImages.png(40, 60)) }.toTypedArray())

    private fun open(book: File): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        // In front with nothing over it: an alert due shows.
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().windowFocusChanged(true)
        idleUntil("the book open and all its open started done") { c.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && c.get().openSettled() }
        return c
    }

    /** Turns to each of [items] in turn, reading each for [ms] once shown. */
    private fun read(viewer: ViewerActivity, items: IntRange, ms: Long = 2_000) {
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        for (item in items) {
            if (pager.currentItem != item) pager.setCurrentItem(item, false)
            idleUntil("item $item shown") { !viewer.pageAdapter!!.blankAt(item) }
            // The read-ahead decoded on the looper's clock as it stands: AI on the next item is not held up by it.
            idleUntil("the read-ahead past item $item decoded") { !viewer.pageAdapter!!.decoding }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
    }

    /** The bar showing now, if any. */
    private fun shownNote(viewer: ViewerActivity): View? = viewer.findViewById<View>(R.id.viewer_note).takeIf { viewer.note.shown }

    /** The buttons of the bar showing now, in order. */
    private fun buttons(viewer: ViewerActivity): List<Button> =
        shownNote(viewer)!!.findViewById<ViewGroup>(R.id.viewer_note_buttons).let { row -> (0 until row.childCount).map { row.getChildAt(it) as Button } }

    private fun tap(viewer: ViewerActivity, label: Int) {
        buttons(viewer).single { it.text.toString() == context.getString(label) }.performClick()
        idle()
    }

    /** The labels of the bar's buttons, in order. */
    private fun labels(viewer: ViewerActivity) = buttons(viewer).map { it.text.toString() }

    private fun strings(vararg ids: Int) = ids.map(context::getString)

    @Test
    fun aChainThatCannotKeepUpIsToldAfterTenDweltPagesAndTheActionOpensTheSheetAtAi() {
        val viewer = open(book("Sample v01.cbz")).get()
        // Item 0, opened, is no sample; items 1 to 10 are, each once left.
        read(viewer, 0..10)
        assertNull(shownNote(viewer))
        read(viewer, 11..11, ms = 0)
        assertNotNull(shownNote(viewer))
        val note = shownNote(viewer)!!
        assertEquals(viewer.resources.getQuantityString(R.plurals.ai_pace_note, 10, 10, 10), note.findViewById<TextView>(R.id.viewer_note_text).text.toString())
        assertEquals(strings(R.string.ai_off_folder, R.string.ai_pace_action), labels(viewer))

        val sheet = openSheetFrom(viewer)
        val heading = sheet.findViewById<View>(R.id.sheet_ai_section)!!
        val scroll = heading.parent.parent as NestedScrollView
        assertEquals(heading.top, scroll.scrollY)
        assertHeadingShown(sheet)
    }

    @Test
    @Config(qualifiers = "w360dp-h2000dp")
    fun onATallScreenTheActionShowsTheAiHeadingAtFullHeight() {
        // At half height the sheet would end its scroll with the heading below the half shown.
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..11)
        val sheet = openSheetFrom(viewer)
        assertEquals(BottomSheetBehavior.STATE_EXPANDED, sheet.behavior.state)
        assertHeadingShown(sheet)
    }

    /** Taps the bar's AI settings: the reader settings sheet it opens, laid out and scrolled. */
    private fun openSheetFrom(viewer: ViewerActivity): BottomSheetDialog {
        tap(viewer, R.string.ai_pace_action)
        assertNull("the sheet takes the bar's place", shownNote(viewer))
        val sheet = ShadowDialog.getShownDialogs().filterIsInstance<BottomSheetDialog>().last { it.shownBy(viewer) }
        assertTrue(sheet.isShowing)
        val heading = sheet.findViewById<View>(R.id.sheet_ai_section)!!
        val scroll = heading.parent.parent as NestedScrollView
        idleUntil("the sheet scrolled to image processing") { heading.top > 0 && scroll.scrollY > 0 && sheet.behavior.state != BottomSheetBehavior.STATE_SETTLING }
        return sheet
    }

    /** The image processing heading lies within the part of [sheet] on screen. */
    private fun assertHeadingShown(sheet: BottomSheetDialog) {
        val heading = sheet.findViewById<View>(R.id.sheet_ai_section)!!
        val scroll = heading.parent.parent as NestedScrollView
        val panel = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)!!
        val ground = panel.parent as View
        val top = panel.top + scroll.top + heading.top - scroll.scrollY
        assertTrue("heading at $top..${top + heading.height}, sheet shows ${panel.top}..${ground.height}", top >= panel.top && top + heading.height <= ground.height)
    }

    @Test
    fun withTheSwitchOffNothingIsSaid() {
        prefs.aiPaceWarn = false
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..12)
        assertNull(shownNote(viewer))
    }

    @Test
    fun aChainKeepingUpIsNotTold() {
        slow = false
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..12)
        assertNull(shownNote(viewer))
    }

    @Test
    fun aChainIsToldAtMostOnceAnHourAcrossReadersButAnotherChainIsTold() {
        val first = open(book("Sample v01.cbz"))
        read(first.get(), 0..11)
        assertNotNull(shownNote(first.get()))
        first.get().note.dismiss()
        idle()
        // Ten more pages of the same chain: quiet.
        read(first.get(), 12..22)
        assertNull(shownNote(first.get()))
        first.pause().stop().destroy()

        // Another reader of the same chain, as after a restart: quiet within the hour.
        val again = open(book("Sample v02.cbz")).get()
        read(again, 0..11)
        assertNull(shownNote(again))

        // A book with its own chain: told.
        val own = open(book("Other v01.cbz", prefix = "b")).get()
        read(own, 0..11)
        assertNotNull(shownNote(own))
    }

    @Test
    fun theHourHoldsAcrossARestartAndEndsOnTheClock() {
        val first = open(book("Sample v01.cbz"))
        read(first.get(), 0..11)
        assertNotNull(shownNote(first.get()))
        first.pause().stop().destroy()

        // The app made again: the window is gone, the last alert kept.
        ViewerActivity.forgetKeepUp()
        now += AiKeepUp.QUIET_MS - 1
        val again = open(book("Sample v02.cbz")).get()
        read(again, 0..11)
        assertNull("within the hour", shownNote(again))
        now += 1
        // Item 11's sample fills a window still due: told at once.
        read(again, 12..12, ms = 0)
        assertNotNull("an hour on", shownNote(again))
    }

    @Test
    fun anotherChainLiftsTheHourEvenBackToTheFirst() {
        val first = open(book("Sample v01.cbz"))
        read(first.get(), 0..11)
        assertNotNull(shownNote(first.get()))
        first.pause().stop().destroy()
        // A book with its own chain, read without an alert.
        val own = open(book("Other v01.cbz", prefix = "b"))
        read(own.get(), 0..3)
        assertNull(shownNote(own.get()))
        own.pause().stop().destroy()

        val back = open(book("Sample v02.cbz")).get()
        read(back, 0..11)
        assertNotNull("a plain reset: the first chain is told again within the hour", shownNote(back))
    }

    @Test
    fun openingABookOfAnotherChainLiftsTheHourWithoutASample() {
        val first = open(book("Sample v01.cbz"))
        read(first.get(), 0..11)
        assertNotNull(shownNote(first.get()))
        first.pause().stop().destroy()
        // A book with its own chain, its first item read only: no sample.
        val own = open(book("Other v01.cbz", prefix = "b"))
        read(own.get(), 0..0)
        own.pause().stop().destroy()

        val back = open(book("Sample v02.cbz")).get()
        read(back, 0..11)
        assertNotNull("told again within the hour", shownNote(back))
    }

    @Test
    fun openingABookOfAnotherChainStartsTheWindowOverWithoutASample() {
        val first = open(book("Sample v01.cbz"))
        // Five samples: items 1 to 5.
        read(first.get(), 0..6)
        first.pause().stop().destroy()
        val own = open(book("Other v01.cbz", prefix = "b"))
        read(own.get(), 0..0)
        own.pause().stop().destroy()

        // Five more would make ten: the window started over at the other book.
        val back = open(book("Sample v02.cbz")).get()
        read(back, 0..10)
        assertNull(shownNote(back))
        read(back, 11..11, ms = 0)
        assertNotNull("ten since", shownNote(back))
    }

    @Test
    fun aChainChangedInSettingsLiftsTheHour() {
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..11)
        assertNotNull(shownNote(viewer))
        viewer.note.dismiss()
        idle()
        val other = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        prefs.setAiModel(AiStep.UPSCALE, other.id)
        idle()
        prefs.setAiModel(AiStep.UPSCALE, ModelCatalog.DEFAULT_UPSCALE)
        idle()
        // Item 11 was up through the changes; ten from item 12 on.
        read(viewer, 12..21)
        assertNull(shownNote(viewer))
        read(viewer, 22..22, ms = 0)
        assertNotNull("told again within the hour", shownNote(viewer))
    }

    @Test
    fun openingABookWithAnotherChainStartsTheWindowOverAndTheSameChainCarriesOn() {
        val first = open(book("Sample v01.cbz"))
        read(first.get(), 0..6)
        first.pause().stop().destroy()
        // Five samples of the default chain, then eight, then nine of the book's own: no window of ten.
        val own = open(book("Other v01.cbz", prefix = "b"))
        read(own.get(), 0..9)
        assertNull(shownNote(own.get()))
        read(own.get(), 10..10)
        assertNull(shownNote(own.get()))
        read(own.get(), 11..11, ms = 0)
        assertNotNull("ten of its own", shownNote(own.get()))
        own.pause().stop().destroy()

        // The default chain again, its window started over: five here and five in the next book make ten.
        val next = open(book("Sample v02.cbz"))
        read(next.get(), 0..6)
        next.pause().stop().destroy()
        val last = open(book("Sample v03.cbz")).get()
        read(last, 0..5)
        assertNull(shownNote(last))
        read(last, 6..6, ms = 0)
        assertNotNull(shownNote(last))
    }

    @Test
    fun theChainChangedInSettingsAndBackStartsTheWindowOver() {
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..10)
        val other = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        prefs.setAiModel(AiStep.UPSCALE, other.id)
        idle()
        prefs.setAiModel(AiStep.UPSCALE, ModelCatalog.DEFAULT_UPSCALE)
        idle()
        // Nine samples before the changes, which leave out item 10: item 11 would be the tenth without them.
        read(viewer, 11..12, ms = 2_000)
        assertNull(shownNote(viewer))
        read(viewer, 13..21)
        assertNotNull("ten since the changes", shownNote(viewer))
    }

    @Test
    fun anAlertDueWhileTheSheetIsOpenIsDropped() {
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..10)
        val sheet = ReaderSheet(viewer)
        read(viewer, 11..11, ms = 0)
        assertNull(shownNote(viewer))
        sheet.dialog.dismiss()
        idle()
        // The window started over; the hour was not spent. Item 11, left at once, is no sample.
        read(viewer, 12..21)
        assertNull(shownNote(viewer))
        read(viewer, 22..22, ms = 0)
        assertNotNull(shownNote(viewer))
    }

    @Test
    fun anAlertDueWhileADialogOrMenuHasTheFocusIsDropped() {
        val c = open(book("Sample v01.cbz"))
        read(c.get(), 0..10)
        c.windowFocusChanged(false)
        read(c.get(), 11..11, ms = 0)
        assertNull(shownNote(c.get()))
        c.windowFocusChanged(true)
        read(c.get(), 12..21)
        assertNull(shownNote(c.get()))
        read(c.get(), 22..22, ms = 0)
        assertNotNull(shownNote(c.get()))
    }

    /** Reads until the bar shows, then changes settings by [change] with the reader out of focus. */
    private fun toldThen(name: String, change: () -> Unit): ViewerActivity {
        ViewerActivity.forgetKeepUp()
        now += AiKeepUp.QUIET_MS
        val c = open(book(name))
        read(c.get(), 0..11)
        assertNotNull(name, shownNote(c.get()))
        c.windowFocusChanged(false)
        change()
        idle()
        c.windowFocusChanged(true)
        idle()
        return c.get()
    }

    @Test
    fun theBarGoesOnceSettingsSwitchedItOffOrChangedTheModels() {
        assertNull("the warning off", shownNote(toldThen("Sample v01.cbz") { prefs.aiPaceWarn = false }))
        prefs.aiPaceWarn = true
        assertNull("other models", shownNote(toldThen("Sample v02.cbz") { prefs.setAiModel(AiStep.UPSCALE, null) }))
        prefs.setAiModel(AiStep.UPSCALE, ModelCatalog.DEFAULT_UPSCALE)
        assertNotNull("another setting", shownNote(toldThen("Sample v03.cbz") { prefs.aiDot = true }))
    }

    /** A book in [folder], beside others there. */
    private fun bookIn(folder: File, name: String, pages: Int = 24): File = File(folder, name).also { book(name, pages).copyTo(it) }

    private fun runs(viewer: ViewerActivity) = viewer.aiChainRun()!!.isNotEmpty()

    @Test
    fun turnOffForThisFolderStopsAiForItsBooksOnly() {
        val folder = tmp.newFolder("series")
        val viewer = open(bookIn(folder, "Sample v01.cbz")).get()
        assertTrue(runs(viewer))
        read(viewer, 0..11)
        tap(viewer, R.string.ai_off_folder)
        assertNull(shownNote(viewer))
        assertEquals(AiPicks.NONE, Library(context).folderAiPicks(folder.path))
        assertFalse(runs(viewer))
        assertTrue("image processing stays on", Prefs(context).aiEnabled)
        assertFalse("another book of the folder", runs(open(bookIn(folder, "Sample v02.cbz", pages = 12)).get()))
        assertTrue("a book elsewhere", runs(open(book("Other v01.cbz")).get()))
    }

    @Test
    fun aBookWithItsOwnModelsIsTurnedOffAlone() {
        val folder = tmp.newFolder("series")
        val file = bookIn(folder, "Sample v01.cbz")
        val library = Library(context)
        val id = BookIds.find(file)!!
        val other = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != ModelCatalog.DEFAULT_UPSCALE }
        library.setAiPicks(BookRef(id, file.path), AiPicks.NONE.with(AiStep.UPSCALE, other.id))
        val viewer = open(file).get()
        read(viewer, 0..11)
        assertEquals(strings(R.string.ai_off_book, R.string.ai_pace_action), labels(viewer))
        tap(viewer, R.string.ai_off_book)
        assertEquals(AiPicks.NONE, library.aiPicks(id))
        assertNull("its folder stays as it was", library.folderAiPicks(folder.path))
        assertFalse(runs(viewer))
        // Of other pages: a book like this one is this book.
        assertTrue(runs(open(bookIn(folder, "Sample v02.cbz", pages = 12)).get()))
    }

    @Test
    fun aDocumentOfAnotherAppIsTurnedOffAlone() {
        // Handed over: kept in the cache, in no folder of the user's.
        val dir = File(context.cacheDir, "handed").apply { mkdirs() }
        val file = File(dir, "Sample v01.cbz").also { book("Sample v01.cbz").copyTo(it, overwrite = true) }
        val viewer = open(file).get()
        read(viewer, 0..11)
        assertEquals(strings(R.string.ai_off_book, R.string.ai_pace_action), labels(viewer))
        tap(viewer, R.string.ai_off_book)
        assertFalse(runs(viewer))
        assertNull(Library(context).folderAiPicks(dir.path))
    }

    @Test
    fun theBarSitsAboveTheBottomBarAndKeepsItsTaps() {
        val viewer = open(book("Sample v01.cbz")).get()
        read(viewer, 0..11)
        val note = shownNote(viewer)!!
        val bottom = viewer.findViewById<View>(R.id.viewer_bottom)
        val root = viewer.findViewById<View>(R.id.viewer_root)
        assertEquals(View.VISIBLE, bottom.visibility)
        assertTrue("laid out", note.height > 0)
        assertTrue("${note.y + note.height} over ${bottom.top}", note.y + note.height <= bottom.top)
        // Its text, away from the buttons: neither a page turned nor the bars hidden.
        val text = note.findViewById<View>(R.id.viewer_note_text)
        val at = IntArray(2).also(text::getLocationInWindow)
        val origin = IntArray(2).also(root::getLocationInWindow)
        val x = (at[0] - origin[0] + text.width / 2).toFloat()
        val y = (at[1] - origin[1] + text.height / 2).toFloat()
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(now, now, action, x, y, 0)
            assertTrue(root.dispatchTouchEvent(e))
            e.recycle()
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
        assertEquals(11, viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem)
        assertEquals(View.VISIBLE, bottom.visibility)
        assertNotNull("still shown", shownNote(viewer))
        // Unanswered, it goes.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ReaderNote.SHOW_MS))
        assertNull(shownNote(viewer))
        assertEquals(View.GONE, note.visibility)
    }

    @Test
    fun anotherBookOpenedTakesTheBarAway() {
        val c = open(book("Sample v01.cbz"))
        read(c.get(), 0..11)
        assertNotNull(shownNote(c.get()))
        c.newIntent(Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book("Sample v02.cbz").absolutePath))
        assertNull(shownNote(c.get()))
    }
}
