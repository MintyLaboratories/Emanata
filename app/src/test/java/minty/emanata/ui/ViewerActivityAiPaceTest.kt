package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.core.widget.NestedScrollView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.AiStep
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.OfflineDownloads
import minty.emanata.ai.PageEnhancer
import minty.emanata.ai.ReaderAi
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
            detailBytes: Long, remake: Boolean, canceled: () -> Boolean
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
    private fun shownNote(viewer: ViewerActivity) = viewer.aiPaceNote?.takeIf { it.isShownOrQueued }

    @Test
    fun aChainThatCannotKeepUpIsToldAfterTenDweltPagesAndTheActionOpensTheSheetAtAi() {
        val viewer = open(book("Sample v01.cbz")).get()
        // Item 0, opened, is no sample; items 1 to 10 are, each once left.
        read(viewer, 0..10)
        assertNull(shownNote(viewer))
        read(viewer, 11..11, ms = 0)
        assertNotNull(shownNote(viewer))
        val note = shownNote(viewer)!!
        assertEquals(viewer.resources.getQuantityString(R.plurals.ai_pace_note, 10, 10, 10), note.view.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text).text.toString())
        assertEquals(ViewerActivity.AI_PACE_NOTE_MS, note.duration)

        val sheet = openSheetFrom(viewer, note)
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
        val sheet = openSheetFrom(viewer, shownNote(viewer)!!)
        assertEquals(BottomSheetBehavior.STATE_EXPANDED, sheet.behavior.state)
        assertHeadingShown(sheet)
    }

    /** Taps [note]'s action: the reader settings sheet it opens, laid out and scrolled. */
    private fun openSheetFrom(viewer: ViewerActivity, note: Snackbar): BottomSheetDialog {
        note.view.findViewById<Button>(com.google.android.material.R.id.snackbar_action).performClick()
        idle()
        val sheet = ShadowDialog.getShownDialogs().filterIsInstance<BottomSheetDialog>().last { it.shownBy(viewer) }
        assertTrue(sheet.isShowing)
        val heading = sheet.findViewById<View>(R.id.sheet_ai_section)!!
        val scroll = heading.parent.parent as NestedScrollView
        idleUntil("the sheet scrolled to AI processing") { heading.top > 0 && scroll.scrollY > 0 && sheet.behavior.state != BottomSheetBehavior.STATE_SETTLING }
        return sheet
    }

    /** The AI processing heading lies within the part of [sheet] on screen. */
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
        first.get().aiPaceNote!!.dismiss()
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
        viewer.aiPaceNote!!.dismiss()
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
}
