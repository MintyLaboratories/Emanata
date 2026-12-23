package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.text.format.Formatter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.net.DocTree
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.idleUntil
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.RandomAccessFile

/** A book on a share opened on a metered connection: Ask asks first for a large one (Open anyway or Cancel), Block and None refuse. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LargeBookWarningTest {
    /** Counts the books it is told to open, in every instance. */
    class HostActivity : AppCompatActivity(), LargeBookWarning.Host {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Emanata)
            super.onCreate(savedInstanceState)
        }

        override fun openConfirmed(path: String, page: Int) {
            opens += path to page
        }

        companion object {
            val opens = ArrayList<Pair<String, Int>>()
        }
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var controller: ActivityController<HostActivity>
    private val activity: HostActivity get() = controller.get()
    private val opened: Int get() = HostActivity.opens.size

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val dir = tmp.newFolder("share")
        RandomAccessFile(File(dir, "Large.cbz"), "rw").use { it.setLength(150_000_000) }
        RandomAccessFile(File(dir, "Small.cbz"), "rw").use { it.setLength(50_000_000) }
        val fake = FakeRemoteFs(dir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        HostActivity.opens.clear()
        controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        metered(true)
    }

    @After
    fun tearDown() {
        metered(false)
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    /** Runs what is due on the main thread: what a dialog's button or a recreate posts there. */
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Checks the book at [path], and waits until it opened or asked: at once, or once its share told its size. */
    private fun check(path: String, askNetwork: Boolean = true) {
        ShadowDialog.reset()
        val before = opened
        LargeBookWarning.check(activity, Remotes.file(path, askNetwork), 3)
        idleUntil("$path opened or asked about") { opened > before || shown() != null }
    }

    private fun shown(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    @Test
    fun theRule() {
        val ask = NetRules()
        assertEquals(NetPolicy.Start.ASK, NetPolicy.start(metered = true, bytes = 100_000_001, rules = ask))
        assertEquals(NetPolicy.Start.RUN, NetPolicy.start(metered = true, bytes = 100_000_000, rules = ask))
        assertEquals(NetPolicy.Start.RUN, NetPolicy.start(metered = false, bytes = 1L shl 40, rules = ask))
        assertEquals(NetPolicy.Start.RUN, NetPolicy.start(metered = true, bytes = 1L shl 40, rules = NetRules(started = MeteredStart.ALLOW)))
        assertEquals(NetPolicy.Start.BLOCK, NetPolicy.start(metered = true, bytes = 0, rules = NetRules(started = MeteredStart.BLOCK)))
        assertEquals(NetPolicy.Start.BLOCK, NetPolicy.start(metered = true, bytes = 0, rules = NetRules(started = MeteredStart.ALLOW, meteredNone = true)))
        assertEquals(NetPolicy.Start.RUN, NetPolicy.start(metered = false, bytes = 0, rules = NetRules(started = MeteredStart.BLOCK, meteredNone = true)))
    }

    @Test
    fun aLargeBookAsksAndOpenAnywayOpensIt() {
        check("/net/s1/Large.cbz")
        assertEquals(0, opened)
        val dialog = shown()!!
        val size = Formatter.formatShortFileSize(context, 150_000_000)
        assertEquals(context.getString(R.string.big_book_msg, "Large.cbz", size), dialog.findViewById<TextView>(android.R.id.message)!!.text.toString())
        assertEquals(context.getString(R.string.big_book_open), dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(listOf("/net/s1/Large.cbz" to 3), HostActivity.opens)
    }

    @Test
    fun aBookFromHistoryOrTheLibraryAsksItsShareForTheSize() {
        // Such files never ask the share for their stat; the warning asks anyway, off the main thread.
        check("/net/s1/Large.cbz", askNetwork = false)
        assertEquals(0, opened)
        assertTrue(shown() != null)
    }

    @Test
    fun aSecondTapWhileTheWarningIsOpenOrTheSizeIsAskedForAsksNothing() {
        check("/net/s1/Large.cbz", askNetwork = false)
        val first = shown()!!
        LargeBookWarning.check(activity, Remotes.file("/net/s1/Large.cbz"), 3)
        idle()
        assertTrue(ShadowDialog.getShownDialogs().count { it.isShowing } == 1)
        first.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        // Two taps before the size is known open the small book once.
        LargeBookWarning.check(activity, Remotes.file("/net/s1/Small.cbz", askNetwork = false), 0)
        LargeBookWarning.check(activity, Remotes.file("/net/s1/Small.cbz", askNetwork = false), 0)
        // The second tap asked nothing as it came; the first opens the book once its size is known.
        // Every size lookup ended: a second one the guard let through would have opened the book again.
        idleUntil("both taps answered") { opened > 0 && activity.lifecycleScope.coroutineContext[Job]!!.children.none { !it.isCompleted } }
        idle()
        assertEquals(1, opened)
    }

    @Test
    fun theWarningStaysAcrossARotationAndOpensThroughTheNewActivity() {
        check("/net/s1/Large.cbz")
        controller.recreate()
        idle()
        val dialog = shown()!!
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(listOf("/net/s1/Large.cbz" to 3), HostActivity.opens)
    }

    @Test
    fun cancelOpensNothing() {
        check("/net/s1/Large.cbz")
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(0, opened)
    }

    @Test
    fun aSmallBookOrAnUnmeteredConnectionOpensAtOnce() {
        check("/net/s1/Small.cbz")
        assertEquals(1, opened)
        metered(false)
        check("/net/s1/Large.cbz")
        assertEquals(2, opened)
        assertEquals(null, shown())
    }

    @Test
    fun theSizeAndTheActionsChoiceAreSettings() {
        Prefs(context).meteredWarnMb = 200
        check("/net/s1/Large.cbz")
        assertEquals(1, opened)
        Prefs(context).meteredWarnMb = 100
        Prefs(context).meteredStart = MeteredStart.ALLOW
        check("/net/s1/Large.cbz")
        assertEquals(2, opened)
    }

    @Test
    fun blockOpensNoBookOnAShareAndSaysWhy() {
        Prefs(context).meteredStart = MeteredStart.BLOCK
        ShadowToast.reset()
        LargeBookWarning.check(activity, Remotes.file("/net/s1/Small.cbz"), 0)
        idle()
        assertEquals(0, opened)
        assertEquals(null, shown())
        assertEquals(context.getString(R.string.big_book_blocked, "Small.cbz"), ShadowToast.getTextOfLatestToast())
        // Off a metered connection, or on the device, it opens.
        metered(false)
        check("/net/s1/Small.cbz")
        assertEquals(1, opened)
    }

    @Test
    fun noneBlocksOpeningWhateverTheActionsChoice() {
        val prefs = Prefs(context)
        prefs.meteredStart = MeteredStart.ALLOW
        prefs.meteredUse = MeteredUse.NONE
        LargeBookWarning.check(activity, Remotes.file("/net/s1/Small.cbz"), 0)
        idle()
        assertEquals(0, opened)
        assertTrue(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Small.cbz")))
        // A share call refused for it says so.
        val refused = RemoteException(RemoteException.Reason.METERED)
        assertEquals(R.string.share_metered_named, LocationSheet.failureTextNamed(refused))
        assertEquals(R.string.share_metered, LocationSheet.failureText(refused))
    }

    @Test
    fun theChapterOpenedAheadWaitsForABookThatWouldAskOrIsBlocked() {
        val prefs = Prefs(context)
        assertTrue(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Large.cbz", askNetwork = false)))
        assertFalse(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Small.cbz")))
        prefs.meteredStart = MeteredStart.BLOCK
        assertTrue(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Small.cbz")))
        prefs.meteredStart = MeteredStart.ALLOW
        assertFalse(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Large.cbz")))
        prefs.meteredStart = MeteredStart.ASK
        metered(false)
        assertFalse(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/s1/Large.cbz")))
    }

    @Test
    fun aBookListedWithoutASizeIsAskedForIt() {
        val fake = FakeRemoteFs(File(tmp.root, "share"))
        Remotes.serve(listOf(FakeRemoteFs.share())) {
            object : RemoteFs by fake {
                override fun stat(path: String) = fake.stat(path)?.copy(size = -1)
            }
        }
        check("/net/s1/Small.cbz")
        assertEquals(1, opened)
        check("/net/s1/Large.cbz")
        assertNotNull(shown())
        assertEquals(1, opened)
        assertTrue(LargeBookWarning.wouldHold(Prefs(context), Remotes.file("/net/s1/Large.cbz")))
        assertFalse(LargeBookWarning.wouldHold(Prefs(context), Remotes.file("/net/s1/Small.cbz")))
    }

    @Test
    fun aBookInAFolderAnotherAppServesOpensUnderNoneAndBlockAndNeverAsks() {
        val docs = FakeRemoteFs.share().copy(id = "d1", path = DocTree("content://provider/tree/books"))
        val fake = FakeRemoteFs(File(tmp.root, "share"))
        Remotes.serve(listOf(FakeRemoteFs.share(), docs)) { fake }
        val prefs = Prefs(context)
        prefs.meteredUse = MeteredUse.NONE
        check("/net/d1/Small.cbz")
        assertEquals(listOf("/net/d1/Small.cbz" to 3), HostActivity.opens)
        assertFalse(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/d1/Small.cbz")))
        prefs.meteredUse = MeteredUse.LIMITED
        prefs.meteredStart = MeteredStart.BLOCK
        check("/net/d1/Small.cbz")
        assertEquals(2, opened)
        prefs.meteredStart = MeteredStart.ASK
        check("/net/d1/Large.cbz")
        assertEquals(3, opened)
        assertFalse(LargeBookWarning.wouldHold(prefs, Remotes.file("/net/d1/Large.cbz")))
    }

    @Test
    fun aBookOnTheDeviceNeverAsks() {
        val local = tmp.newFile("Local.cbz").apply { RandomAccessFile(this, "rw").use { it.setLength(500_000_000) } }
        LargeBookWarning.check(activity, local, 0)
        assertEquals(1, opened)
    }
}
