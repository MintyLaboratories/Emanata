package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.PageEnhancer
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.util.ReadProbe
import minty.emanata.util.ReadProbes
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

/** What a page turn does before its frame: the page change once, and nothing of what the reader does not see. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityTurnWorkTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val open = ArrayList<ActivityController<ViewerActivity>>()

    /** The items the reader said it moved to, in order. */
    private val moved = ArrayList<Int>()

    /** The pages decoded, in order. */
    private val decoded = ArrayList<Int>()

    /** The pages AI was told are read, in order. */
    private val read = ArrayList<Int>()

    private inner class Listener : PageEnhancer {
        override val worker: CoroutineDispatcher = Dispatchers.Main

        override fun enhances(source: PageSource): Boolean = false

        override fun reading(source: PageSource, index: Int) {
            read += index
        }

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome = AiOutcome.Later
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        prefs.detectDirection = false
        prefs.twoPage = TwoPage.OFF
        ViewerActivity.enhancerOf = { Listener() }
        ReadProbes.current = object : ReadProbe {
            override fun moved(item: Int) {
                moved += item
            }

            override fun decoded(page: Int) {
                decoded += page
            }
        }
    }

    @After
    fun tearDown() {
        ReadProbes.current = null
        ViewerActivity.enhancerOf = { it }
        open.forEach { it.pause().stop().destroy() }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(vararg names: String): ViewerActivity {
        val book = Fixtures.zip(File(tmp.newFolder(), "book.cbz"), *names.map { Fixtures.entry(it, TestImages.png(40, 60)) }.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().also(open::add)
        val viewer = controller.get()
        idleUntil("the book open and all its open started done") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }
        idle()
        moved.clear()
        read.clear()
        return viewer
    }

    private fun flat() = launch(*Array(8) { "p%02d.png".format(it) })

    private fun ViewerActivity.next() = findViewById<View>(R.id.btn_next_page).performClick()

    @Test
    fun aTurnHandlesThePageChangeOnce() {
        val viewer = flat()
        for (page in 1..3) {
            viewer.next()
            idle()
        }
        assertEquals(listOf(1, 2, 3), moved)
        assertEquals("4 / 8", viewer.findViewById<TextView>(R.id.viewer_page_text).text.toString())
        assertEquals(3, viewer.findViewById<SeekBar>(R.id.viewer_seek).progress)
    }

    @Test
    fun aTurnBackAndThePagersOwnTurnHandleItOnceToo() {
        val viewer = flat()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        pager.setCurrentItem(4, false)
        idle()
        viewer.findViewById<View>(R.id.btn_prev_page).performClick()
        idle()
        assertEquals(listOf(4, 3), moved)
    }

    @Test
    fun thePageNumberTurnsAtOnceAndTheRestFollowsItsFrame() {
        val viewer = flat()
        viewer.next()
        assertEquals("2 / 8", viewer.findViewById<TextView>(R.id.viewer_page_text).text.toString())
        assertEquals("before the frame", emptyList<Int>(), read)
        idle()
        assertEquals(listOf(1), read)
    }

    @Test
    fun turnsWithinOneFrameAreFollowedOnce() {
        val viewer = flat()
        repeat(3) { viewer.next() }
        idle()
        assertEquals(listOf(1, 2, 3), moved)
        assertEquals(listOf(3), read)
    }

    /** Runs [block] with frames drawn only as the clock moves on, given the items the pager attaches, in order. */
    private fun framesHeld(viewer: ViewerActivity, block: (list: RecyclerView, attached: MutableList<Int>) -> Unit) {
        val list = viewer.findViewById<ViewPager2>(R.id.viewer_pager).getChildAt(0) as RecyclerView
        val attached = ArrayList<Int>()
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                attached += list.getChildAdapterPosition(view)
            }

            override fun onChildViewDetachedFromWindow(view: View) = Unit
        })
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(FRAME)
        try {
            block(list, attached)
        } finally {
            ShadowChoreographer.setPaused(false)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(1))
        }
    }

    @Test
    fun thePageTurnedToIsInPlaceBeforeItsFrame() {
        val viewer = flat()
        framesHeld(viewer) { list, attached ->
            for (page in 1..3) {
                viewer.next()
                assertEquals("within the touch", emptyList<Int>(), attached)
                idle()
                assertEquals("before the frame", listOf(page), attached)
                val shown = list.findViewHolderForAdapterPosition(page)!!.itemView
                assertEquals(listOf(0, 0, list.width, list.height), listOf(shown.left, shown.top, shown.right, shown.bottom))
                assertEquals("the frame is still to come", page - 1, read.size)
                attached.clear()
                shadowOf(Looper.getMainLooper()).idleFor(FRAME)
                assertEquals("in the frame", emptyList<Int>(), attached)
                assertEquals((1..page).toList(), read)
            }
        }
    }

    @Test
    fun aSecondTurnBeforeTheFrameIsLaidOutByTheFrame() {
        val viewer = flat()
        framesHeld(viewer) { _, attached ->
            repeat(3) {
                viewer.next()
                idle()
            }
            assertEquals(listOf(1), attached)
            shadowOf(Looper.getMainLooper()).idleFor(FRAME)
            assertEquals(listOf(1, 3), attached)
            assertEquals(listOf(3), read)
        }
    }

    @Test
    fun turningTheScreenForAWidePageOpenedOnAndBackDecodesEachPageOnce() {
        Prefs(context).widePages = WidePages.ORIENTATION
        // Opened from another book, it comes into a pager laid out already.
        val viewer = flat()
        val pages = Array(8) { Fixtures.entry("p%02d.png".format(it), if (it == 3) TestImages.png(80, 60) else TestImages.png(40, 60)) }
        val book = Fixtures.zip(File(tmp.newFolder(), "wide.cbz"), *pages)
        decoded.clear()
        open.last().newIntent(Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, 3))
        fun settle(page: String) {
            idleUntil("page $page shown") { viewer.findViewById<TextView>(R.id.viewer_page_text).text.toString() == page && viewer.openSettled() }
            idle()
            idleUntil("its neighbors decoded") { viewer.openSettled() }
        }
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        val (across, down) = pager.width to pager.height
        assertTrue("$across x $down", across in 1 until down)
        // The window keeps its size here, so the pager is given the one it has on a turned screen.
        fun turnScreen(way: String, width: Int, height: Int) {
            RuntimeEnvironment.setQualifiers(way)
            viewer.onConfigurationChanged(viewer.resources.configuration)
            pager.layoutParams = pager.layoutParams.also {
                it.width = width
                it.height = height
            }
            idle()
            assertEquals(width to height, pager.width to pager.height)
        }
        try {
            settle("4 / 8")
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, viewer.requestedOrientation)
            turnScreen("land", down, across)
            settle("4 / 8")
            viewer.next()
            turnScreen("port", across, down)
            settle("5 / 8")
            assertEquals(decoded.distinct(), decoded)
        } finally {
            RuntimeEnvironment.setQualifiers("port")
        }
    }

    @Test
    fun theChapterNameIsSetOnlyWhereItChanges() {
        val viewer = launch("Part 1/01.png", "Part 1/02.png", "Part 1/03.png", "Part 2/01.png", "Part 2/02.png")
        val text = viewer.findViewById<TextView>(R.id.viewer_chapter_text)
        val names = ArrayList<String>()
        text.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                names += s.toString()
            }
        })
        repeat(4) {
            viewer.next()
            idle()
        }
        assertEquals(listOf("Part 2"), names)
    }

    private companion object {
        val FRAME: Duration = Duration.ofMillis(16)
    }
}
