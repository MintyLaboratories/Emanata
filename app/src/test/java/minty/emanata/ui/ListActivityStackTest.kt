package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.net.Remotes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.Semaphore

/** The operation stack on the library screen: its side, its bubbles' looks, folding, and canceling from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityStackTest {

    private lateinit var context: Application
    private lateinit var shelf: File
    private var controller: ActivityController<ListActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        shelf = File(Environment.getExternalStorageDirectory(), "stack").apply {
            deleteRecursively()
            mkdirs()
        }
        File(shelf, "one.cbz").writeBytes(ByteArray(10))
        Prefs(context).lastPath = shelf.absolutePath
        Prefs(context).thumbnails = false
        FileClipboard.clear()
        FileWork.reset()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        controller?.let { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        FileWork.reset()
        FileClipboard.clear()
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    /** Runs the main looper until the screen launched last is quiet: operations' news reach it there. */
    private fun idle() = controller!!.get().settle()

    private fun launch(): ListActivity =
        Robolectric.buildActivity(ListActivity::class.java).also { controller = it }.setup().get().also { idle() }

    private fun gravity(activity: ListActivity, id: Int) = (activity.findViewById<View>(id).layoutParams as CoordinatorLayout.LayoutParams).gravity

    /** Waits until no operation is left, or one waits or runs that [settled] says may stay. */
    private fun waitFor(what: String, settled: () -> Boolean) = idleUntil(what) { settled() && controller!!.get().quiet() }

    private fun pick(name: String) = FileClipboard.add(FileClipboard.Clip(listOf(FileClipboard.Item(File(shelf, name).absolutePath, false)), move = false))

    @Test
    fun theButtonAndItsStackSitOnTheHandedSide() {
        val activity = launch()
        for (id in listOf(R.id.fab, R.id.operation_stack)) assertEquals(Gravity.BOTTOM or Gravity.RIGHT, gravity(activity, id))
        Prefs(context).leftHanded = true
        idle()
        for (id in listOf(R.id.fab, R.id.operation_stack)) assertEquals(Gravity.BOTTOM or Gravity.LEFT, gravity(activity, id))
        Prefs(context).leftHanded = false
        idle()
        assertEquals(Gravity.BOTTOM or Gravity.RIGHT, gravity(activity, R.id.operation_stack))
    }

    /** In a mirrored layout too the sides are the hands', and a card opens beside its bubble. */
    @Test
    @Config(qualifiers = "ar-rXB-ldrtl-w900dp-h1400dp-mdpi")
    fun aMirroredLayoutKeepsTheHandedSide() {
        val activity = launch()
        val go = Semaphore(0)
        held(go)
        idle()
        val fab = activity.findViewById<View>(R.id.fab)
        for (left in listOf(false, true)) {
            Prefs(context).leftHanded = left
            idle()
            idleUntil("the button on its side") { fab.right > 0 && (fab.left < 450) == left }
            val button = activity.stack.buttons().single().second
            val bubble = button.parent as View
            button.performClick()
            idle()
            val card = activity.stack.cardView()!!
            val x = (card.rootView.layoutParams as android.view.WindowManager.LayoutParams).x
            val at = IntArray(2).also(bubble::getLocationInWindow)[0]
            assertTrue("card $x wide ${card.width}, bubble $at", if (left) x >= at + bubble.width else x + card.width <= at)
            button.performClick()
            idle()
        }
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun olderBubblesFoldIntoACountOnTheTopOne() {
        val activity = launch()
        for (i in 1..5) pick("$i.cbz")
        idle()
        // Above the button: three bubbles, the newest at the bottom.
        val buttons = activity.stack.buttons()
        assertEquals(3, buttons.size)
        assertEquals(FileClipboard.clips.value.takeLast(3).map { it.id }, buttons.map { it.first.order })
        val folded = (buttons.first().second.parent as View).findViewById<TextView>(R.id.op_folded)
        assertEquals(View.VISIBLE, folded.visibility)
        assertEquals("+2", folded.text.toString())
        assertEquals(View.GONE, (buttons[1].second.parent as View).findViewById<TextView>(R.id.op_folded).visibility)

        // Without the button, its place stays: still three.
        Prefs(context).listQuickFab = false
        idle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.fab).visibility)
        assertEquals(3, activity.stack.buttons().size)
        assertEquals("+2", (activity.stack.buttons().first().second.parent as View).findViewById<TextView>(R.id.op_folded).text.toString())
    }

    @Test
    fun theButtonStaysFixedAndTheStackAboveItInAnEmptyFolder() {
        val empty = File(shelf, "nothing").apply { mkdirs() }
        Prefs(context).lastPath = empty.absolutePath
        val activity = launch()
        val fab = activity.findViewById<View>(R.id.fab)
        val column = activity.findViewById<View>(R.id.operation_stack)
        assertEquals(View.VISIBLE, fab.visibility)
        val fabLp = fab.layoutParams as CoordinatorLayout.LayoutParams
        // Never moved out of a snackbar's way.
        assertTrue(fabLp.behavior is FixedBehavior)
        assertEquals(Gravity.NO_GRAVITY, fabLp.dodgeInsetEdges)
        val res = activity.resources
        val stackBottom = (column.layoutParams as CoordinatorLayout.LayoutParams).bottomMargin
        assertEquals(res.getDimensionPixelSize(R.dimen.op_stack_bottom) - res.getDimensionPixelSize(R.dimen.fab_bottom), stackBottom - fabLp.bottomMargin)
        pick("a.cbz")
        idle()
        assertEquals(1, activity.stack.buttons().size)
        // Hiding the button moves nothing.
        Prefs(context).listQuickFab = false
        idle()
        assertEquals(View.GONE, fab.visibility)
        assertEquals(stackBottom, (column.layoutParams as CoordinatorLayout.LayoutParams).bottomMargin)
        assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, column.layoutParams.height)
    }

    /** True when the floating button and the selection's bar, both shown after selecting a book, do not overlap. */
    private fun buttonClearsTheBar(): Boolean {
        val activity = launch()
        val recycler = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.recycler)
        var row: View? = null
        idleUntil("the first row laid out") { recycler.findViewHolderForAdapterPosition(0) != null }
        row = recycler.findViewHolderForAdapterPosition(0)!!.itemView
        row!!.performLongClick()
        idle()
        val fab = activity.findViewById<View>(R.id.fab)
        val bar = activity.findViewById<View>(R.id.selection_actions)
        assertEquals(View.VISIBLE, fab.visibility)
        assertEquals(View.VISIBLE, bar.visibility)
        assertTrue(bar.width > 0 && fab.width > 0)
        val a = android.graphics.Rect(fab.left, fab.top, fab.right, fab.bottom)
        return !a.intersect(bar.left, bar.top, bar.right, bar.bottom)
    }

    @Test
    @Config(qualifiers = "w460dp-h800dp")
    fun inANarrowWindowTheButtonSitsAboveTheSelectionsBar() {
        assertTrue(buttonClearsTheBar())
    }

    @Test
    @Config(qualifiers = "w924dp-h1480dp")
    fun inAWideWindowTheButtonSitsLowBesideTheSelectionsBar() {
        assertTrue(buttonClearsTheBar())
        val activity = controller!!.get()
        val low = (16 * activity.resources.displayMetrics.density).toInt()
        assertEquals(low, (activity.findViewById<View>(R.id.fab).layoutParams as CoordinatorLayout.LayoutParams).bottomMargin)
    }

    /** An operation that runs until [go] lets it end; returns its id once it runs. */
    private fun held(go: Semaphore): Long {
        val started = Semaphore(0)
        val id = FileWork.start(FileWork.Kind.COPY, "held.cbz") {
            started.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        started.acquire()
        return id
    }

    @Test
    fun aPasteAndAnOperationOfOneIdShowAsTwoBubbles() {
        val activity = launch()
        val go = Semaphore(0)
        val id = held(go)
        FileClipboard.add(FileClipboard.Clip(listOf(FileClipboard.Item(File(shelf, "one.cbz").absolutePath, false)), move = true, id = id))
        idle()
        assertEquals(setOf(Bubble.Work::class, Bubble.Paste::class), activity.stack.buttons().map { it.first::class }.toSet())
        assertEquals(2, activity.findViewById<android.widget.LinearLayout>(R.id.operation_stack).childCount)
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun pastesQueueAndStackInTheOrderTapped() {
        val activity = launch()
        val go = Semaphore(0)
        val first = held(go)
        val from = File(shelf, "from").apply { mkdirs() }
        for (name in listOf("a.cbz", "b.cbz")) File(from, name).writeBytes(ByteArray(10))
        val a = FileClipboard.Clip(listOf(FileClipboard.Item(File(from, "a.cbz").absolutePath, false)), move = true)
        val b = FileClipboard.Clip(listOf(FileClipboard.Item(File(from, "b.cbz").absolutePath, false)), move = false)
        FileClipboard.add(a)
        FileClipboard.add(b)
        idle()
        fun tapPaste(clip: FileClipboard.Clip) = activity.stack.buttons().first { (it.first as? Bubble.Paste)?.clip?.id == clip.id }.second.performClick()
        tapPaste(b)
        waitFor("b's paste queued") { FileWork.operations.value.size == 2 }
        tapPaste(a)
        waitFor("a's paste queued") { FileWork.operations.value.size == 3 }
        val shown = activity.stack.buttons().map { (it.first as Bubble.Work).status }
        assertEquals(FileWork.operations.value.map { it.id }, shown.map { it.id })
        assertEquals(listOf(first), shown.filter { it.running }.map { it.id })
        assertEquals(listOf(FileWork.Kind.COPY, FileWork.Kind.MOVE), shown.drop(1).map { it.kind })
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun progressMovesOnlyTheRingOfARoundBubble() {
        val activity = launch()
        val step = Semaphore(0)
        val reported = Semaphore(0)
        // Each report a second after the one before, so none is held back as too soon.
        val now = java.util.concurrent.atomic.AtomicLong(1_000)
        val clock = FileWork.clock
        FileWork.clock = { now.get() }
        try {
            FileWork.start(FileWork.Kind.MOVE, "a.cbz") { p ->
                for (done in listOf(1L, 6L)) {
                    step.acquire()
                    p.report(done, 10)
                    reported.release()
                    now.addAndGet(1_000)
                }
                step.acquire()
                FileWork.Outcome.Done(null)
            }
            step.release()
            reported.acquire()
            idle()
            val button = activity.stack.buttons().single().second
            val ring = (button.parent as View).findViewById<CircularProgressIndicator>(R.id.op_ring)
            val tint = button.backgroundTintList
            val described = button.contentDescription
            assertEquals(100, ring.progress)
            assertNotEquals(android.graphics.Color.TRANSPARENT, ring.trackColor)
            assertEquals(com.google.android.material.shape.RelativeCornerSize(0.5f), button.shapeAppearanceModel.topLeftCornerSize)
            step.release()
            reported.acquire()
            idle()
            assertEquals(600, ring.progress)
            assertTrue(tint === button.backgroundTintList)
            assertNotEquals(described, button.contentDescription)
            step.release()
            waitFor("every operation done") { FileWork.operations.value.isEmpty() }
        } finally {
            FileWork.clock = clock
        }
    }

    @Test
    fun theCardAndTheBubbleTellTheTimeLeftOfAJobWithAPlan() {
        val activity = launch()
        val at = Semaphore(0)
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COMPACT, "Book A.cbz") { p ->
            p.plan(listOf(600.0))
            p.report(0, 100)
            at.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        at.acquire()
        idle()
        val button = activity.stack.buttons().single().second
        val expected = context.getString(R.string.left_minutes, 10)
        assertTrue(button.contentDescription.toString(), button.contentDescription.toString().endsWith(expected))
        button.performClick()
        idle()
        val left = activity.stack.cardView()!!.findViewById<TextView>(R.id.op_left)
        assertEquals(View.VISIBLE, left.visibility)
        assertEquals(expected, left.text.toString())
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun theCardAndTheBubbleTellWhyAJobWaits() {
        val activity = launch()
        val at = Semaphore(0)
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COMPACT, "Book A.cbz") { p ->
            p.plan(listOf(600.0))
            p.paused(FileWork.Pause.HEAT)
            at.release()
            go.acquire()
            p.paused(null)
            at.release()
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        at.acquire()
        idle()
        val button = activity.stack.buttons().single().second
        val why = context.getString(R.string.op_paused_heat)
        assertTrue(button.contentDescription.toString(), button.contentDescription.toString().endsWith(why))
        button.performClick()
        idle()
        val left = activity.stack.cardView()!!.findViewById<TextView>(R.id.op_left)
        assertEquals(why, left.text.toString())
        go.release()
        at.acquire()
        waitFor("the time left back") { left.text.toString() == context.getString(R.string.left_minutes, 10) }
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun aJobWithoutAPlanTellsNoTimeLeft() {
        val activity = launch()
        val go = Semaphore(0)
        held(go)
        idle()
        activity.stack.buttons().single().second.performClick()
        idle()
        assertEquals(View.GONE, activity.stack.cardView()!!.findViewById<TextView>(R.id.op_left).visibility)
        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
    }

    @Test
    fun theCountListsWhatIsFoldedToPasteOrCancel() {
        val activity = launch()
        val from = File(shelf, "from").apply { mkdirs() }
        for (i in 1..4) File(from, "$i.cbz").writeBytes(ByteArray(10))
        for (i in 1..4) FileClipboard.add(FileClipboard.Clip(listOf(FileClipboard.Item(File(from, "$i.cbz").absolutePath, false)), move = false))
        idle()
        val top = activity.stack.buttons().first().second.parent as View
        val count = top.findViewById<TextView>(R.id.op_folded)
        assertEquals("+1", count.text.toString())
        val actions = androidx.core.view.ViewCompat.getAccessibilityDelegate(count)
        assertTrue(actions != null)
        count.performClick()
        idle()
        val rows = activity.stack.foldedView()!!.findViewById<android.widget.LinearLayout>(R.id.op_rows)
        assertEquals(1, rows.childCount)
        val oldest = FileClipboard.clips.value.first()
        assertTrue(rows.getChildAt(0).findViewById<TextView>(R.id.op_row_text).text.toString().contains("1.cbz"))

        // Its Cancel lets the pick go; the list goes with it.
        rows.getChildAt(0).findViewById<View>(R.id.op_row_cancel).performClick()
        idle()
        assertTrue(FileClipboard[oldest.id] == null)
        assertTrue(activity.stack.foldedView() == null)
        assertEquals(View.GONE, (activity.stack.buttons().first().second.parent as View).findViewById<TextView>(R.id.op_folded).visibility)

        // A row's tap pastes.
        FileClipboard.add(FileClipboard.Clip(listOf(FileClipboard.Item(File(from, "1.cbz").absolutePath, false)), move = false, id = 0))
        idle()
        (activity.stack.buttons().first().second.parent as View).findViewById<TextView>(R.id.op_folded).performClick()
        idle()
        activity.stack.foldedView()!!.findViewById<android.widget.LinearLayout>(R.id.op_rows).getChildAt(0).performClick()
        waitFor("the paste done") { FileWork.operations.value.isEmpty() && File(shelf, "1.cbz").exists() }
        assertTrue(FileClipboard[0] == null)
    }

    @Test
    fun longPressesAreAnnouncedAsCancel() {
        val activity = launch()
        pick("one.cbz")
        idle()
        val button = activity.stack.buttons().single().second
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        button.onInitializeAccessibilityNodeInfo(info)
        val longClick = info.actionList.first { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK }
        assertEquals(context.getString(R.string.cancel), longClick.label?.toString())
    }

    @Test
    fun theRunningBubbleDarkensWithARingWaitingOnesAreGrayAndALongPressCancels() {
        val activity = launch()
        val started = Semaphore(0)
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "a.cbz", count = 2) { p ->
            p.item("a.cbz", 0, 2)
            p.report(5, 10)
            started.release()
            go.acquire()
            FileWork.Outcome.Done(null, count = 2)
        }
        FileWork.start(FileWork.Kind.DELETE, "b.cbz") { throw AssertionError("canceled first") }
        started.acquire()
        idle()
        val (running, waiting) = activity.stack.buttons().map { it.second }
        fun color(view: View, attr: Int) = MaterialColors.getColor(view, attr)
        fun ring(button: FloatingActionButton) = (button.parent as View).findViewById<CircularProgressIndicator>(R.id.op_ring)

        assertEquals(View.VISIBLE, ring(running).visibility)
        assertEquals(250, ring(running).progress)
        assertEquals(color(running, com.google.android.material.R.attr.colorSecondary), ring(running).indicatorColor.single())
        assertNotEquals(color(running, com.google.android.material.R.attr.colorSecondary), running.backgroundTintList!!.defaultColor)
        assertEquals(View.INVISIBLE, ring(waiting).visibility)
        assertEquals(color(waiting, FabLook.WAITING_BACKGROUND), waiting.backgroundTintList!!.defaultColor)

        waiting.performLongClick()
        idle()
        assertEquals(context.getString(R.string.file_canceled), ShadowToast.getTextOfLatestToast())
        assertEquals(1, activity.stack.buttons().size)

        go.release()
        waitFor("every operation done") { FileWork.operations.value.isEmpty() }
        assertEquals(context.resources.getQuantityString(R.plurals.copied_count, 2, 2), ShadowToast.getTextOfLatestToast())
        assertTrue(activity.stack.buttons().isEmpty())
    }
}
