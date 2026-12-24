package minty.emanata.ui

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.Fallback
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
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** Back in the reader after Home, AI work goes on with the item read and the next one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityAiReturnTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** AI on asks for the default upscaler: kept off the network. */
    @get:Rule
    val downloads = OfflineDownloads()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /**
     * Pages processed in the reader's place on a thread of their own, each page asked for listed
     * in [asked] and each made in [made]; the page [stall] names waits until its work is stopped
     * or [going] opens.
     */
    private inner class Work(private val ai: ReaderAi) : PageEnhancer {
        override val worker: CoroutineDispatcher = thread.asCoroutineDispatcher()

        override fun enhances(source: PageSource): Boolean = true

        override fun chainKey(source: PageSource): String? = ai.chainKey(source)

        override fun runs(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = true

        override fun pageMs(source: PageSource): Long = PAGE_MS

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            asked += index
            models()
            if (index == stall) {
                awaitUntil("page $index stopped or let go") { canceled() || going.count == 0L }
                if (canceled()) return AiOutcome.Skipped(Fallback.FAILED)
            }
            made += index
            return AiOutcome.Done(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
        }
    }

    private val thread = Executors.newSingleThreadExecutor()
    private val asked: MutableList<Int> = Collections.synchronizedList(ArrayList())
    private val made: MutableList<Int> = Collections.synchronizedList(ArrayList())

    /** The page whose work waits for [going]; none by default. */
    @Volatile
    private var stall = -1
    private val going = CountDownLatch(1)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.detectDirection = false
        prefs.twoPage = TwoPage.OFF
        prefs.aiEnabled = true
        prefs.preload = 2
        ViewerActivity.enhancerOf = { Work(it) }
    }

    @After
    fun tearDown() {
        going.countDown()
        ViewerActivity.enhancerOf = { it }
        thread.shutdownNow()
    }

    private fun book(pages: Int = 8): File =
        Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *(0 until pages).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(40, 60)) }.toTypedArray())

    private fun open(book: File): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().windowFocusChanged(true)
        idleUntil("the book open and all its open started done") { c.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && c.get().openSettled() }
        return c
    }

    private fun turnTo(viewer: ViewerActivity, item: Int) {
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        pager.setCurrentItem(item, false)
        idleUntil("item $item shown") { !viewer.pageAdapter!!.blankAt(item) }
    }

    /** Leaves for the home screen as the system does, [ms] away, the app put on the background list when [background]; then comes back. */
    private fun homeAndBack(c: ActivityController<ViewerActivity>, ms: Long, background: Boolean = false) {
        c.windowFocusChanged(false).pause().stop()
        c.get().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        if (background) c.get().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        c.restart().resume().windowFocusChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun afterHomeAndBackTheNextPageIsProcessedAheadOnTheNextTurn() {
        val c = open(book())
        val viewer = c.get()
        idleUntil("pages 0 and 1 processed") { made.toSet().containsAll(listOf(0, 1)) && !viewer.pageAdapter!!.decoding }
        homeAndBack(c, 9_000)
        turnTo(viewer, 1)
        idleUntil("page 2 processed ahead") { 2 in made }
        turnTo(viewer, 2)
        idleUntil("page 3 processed ahead") { 3 in made }
        assertEquals(listOf(0, 1, 2, 3), made.toList())
        c.pause().stop().destroy()
    }

    @Test
    fun theNextPageStoppedByHomeIsMadeOnReturnAndTheOneAfterOnTheNextTurn() {
        stall = 2
        val c = open(book())
        val viewer = c.get()
        idleUntil("pages 0 and 1 processed") { made.toSet().containsAll(listOf(0, 1)) && !viewer.pageAdapter!!.decoding }
        turnTo(viewer, 1)
        idleUntil("page 2 under way") { 2 in asked }
        // Home, another app opened: the page under way stops and the models close.
        homeAndBack(c, 11_000, background = true)
        going.countDown()
        idleUntil("page 2 made after the return") { 2 in made }
        turnTo(viewer, 2)
        idleUntil("page 3 processed ahead") { 3 in made }
        assertEquals("page 2 asked again after it stopped", listOf(0, 1, 2, 2, 3), asked.toList())
        c.pause().stop().destroy()
    }

    private companion object {
        /** A page's time, slower than flipping ([AiHold.FLIP_MS]). */
        const val PAGE_MS = 5_000L
    }
}
