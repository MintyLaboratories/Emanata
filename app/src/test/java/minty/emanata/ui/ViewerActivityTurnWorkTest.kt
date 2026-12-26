package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.PreferenceManager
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
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.util.ReadProbe
import minty.emanata.util.ReadProbes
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
}
