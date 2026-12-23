package minty.emanata.ui

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** The reader's bar: one at a time, gone once answered or after its time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderNoteTest {
    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)
    private val root = LayoutInflater.from(context).inflate(R.layout.activity_viewer, null)
    private val view = root.findViewById<ViewGroup>(R.id.viewer_note)
    private val row = view.findViewById<LinearLayout>(R.id.viewer_note_buttons)
    private val log = ArrayList<String>()
    private val note = ReaderNote(view) { log += "gone" }

    private fun action(label: Int) = ReaderNote.Action(label) { log += context.getString(label) }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun buttons() = (0 until row.childCount).map { row.getChildAt(it) as Button }

    @Test
    fun itShowsItsTextAndButtonsInOrderUntilItsTimeIsUp() {
        assertEquals(View.GONE, view.visibility)
        note.show("First", listOf(action(R.string.close), action(R.string.cancel)))
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals("First", view.findViewById<TextView>(R.id.viewer_note_text).text.toString())
        assertEquals(listOf(R.string.close, R.string.cancel).map(context::getString), buttons().map { it.text.toString() })
        pass(ReaderNote.SHOW_MS - 1)
        assertTrue(note.shown)
        pass(1)
        assertFalse(note.shown)
        pass(1_000)
        assertEquals(View.GONE, view.visibility)
        assertEquals(listOf("gone"), log)
    }

    @Test
    fun aButtonAnswersOnceAndTheBarGoes() {
        note.show("First", listOf(action(R.string.close)))
        val button = buttons().single()
        button.performClick()
        assertFalse(note.shown)
        // Tapped again as it fades out.
        button.performClick()
        assertEquals(listOf(context.getString(R.string.close), "gone"), log)
        pass(ReaderNote.SHOW_MS)
        assertEquals(View.GONE, view.visibility)
        assertEquals("its time does not end it twice", 2, log.size)
    }

    @Test
    fun anotherTakesItsPlaceForItsOwnTime() {
        note.show("First", listOf(action(R.string.close)))
        pass(ReaderNote.SHOW_MS - 1_000)
        note.show("Second", listOf(action(R.string.cancel)))
        assertEquals(listOf(context.getString(R.string.cancel)), buttons().map { it.text.toString() })
        pass(ReaderNote.SHOW_MS - 1)
        assertTrue(note.shown)
        assertTrue("the place was never free", log.isEmpty())
        pass(1)
        assertFalse(note.shown)
        assertEquals(listOf("gone"), log)
    }

    @Test
    fun oneShownAsAnotherFadesOutStays() {
        note.show("First", listOf(action(R.string.close)))
        note.dismiss()
        note.show("Second", listOf(action(R.string.cancel)))
        pass(1_000)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1f, view.alpha)
        assertTrue(note.shown)
    }

    @Test
    fun heldItStaysAndItsTimeStartsOverAfter() {
        note.show("First", listOf(action(R.string.close)))
        pass(ReaderNote.SHOW_MS - 1_000)
        note.hold(true)
        pass(3 * ReaderNote.SHOW_MS)
        assertTrue(note.shown)
        note.hold(false)
        pass(ReaderNote.SHOW_MS - 1)
        assertTrue(note.shown)
        pass(1)
        assertFalse(note.shown)
        // Shown while held, it waits as well.
        note.hold(true)
        note.show("Second", listOf(action(R.string.close)))
        pass(3 * ReaderNote.SHOW_MS)
        assertTrue(note.shown)
    }

    @Test
    fun oneThatNoLongerHoldsGoesOnceNothingCoversIt() {
        var holds = true
        note.show("First", listOf(action(R.string.close))) { holds }
        note.hold(true)
        note.hold(false)
        assertTrue(note.shown)
        note.hold(true)
        holds = false
        assertTrue("covered", note.shown)
        note.hold(false)
        assertFalse(note.shown)
        assertEquals(listOf("gone"), log)
        // The next one is judged by its own.
        note.show("Second", listOf(action(R.string.close)))
        note.hold(false)
        assertTrue(note.shown)
    }

    @Test
    fun dismissedWithNoneShownNothingHappens() {
        note.dismiss()
        assertTrue(log.isEmpty())
    }

    @Test
    fun theButtonsGoUnderTheTextWhereTheyDoNotFitBesideIt() {
        note.show("A text of some length, for a bar over the page.", listOf(action(R.string.close), action(R.string.cancel)))
        fun orientationAt(width: Int): Int {
            view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(2_000, MeasureSpec.AT_MOST))
            assertTrue(view.measuredWidth <= width)
            return (view as LinearLayout).orientation
        }
        assertEquals(LinearLayout.HORIZONTAL, orientationAt(3_000))
        assertEquals(LinearLayout.VERTICAL, orientationAt(300))
    }
}
