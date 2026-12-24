package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import kotlinx.coroutines.Job
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.NetSkip
import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.ShareSpeed
import minty.emanata.reader.Fixtures
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

/** A share slow to answer, as one waking its disk: the reader says so after a while, and no longer once data arrives. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityShareWaitTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var fake: FakeRemoteFs

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        val share = tmp.newFolder("share")
        // Pages of noise, so each is read from the share apart from the others.
        val pages = (0 until PAGES).map { i -> Fixtures.entry("Tale 001-%03d.png".format(i), noise(300, 450, i)) }
        Fixtures.zip(File(share, "Tale 001.cbz"), *pages.toTypedArray())
        // Held until the test opens the hold: only a hang ends it.
        fake = FakeRemoteFs(share).apply { slowCapMs = Waits.LIVENESS_MS }
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        // As on a device: the main thread never waits on the share.
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
        // Silence on the share is timed by the clock the looper idles.
        Remotes.clock = { SystemClock.uptimeMillis() }
    }

    @After
    fun tearDown() {
        fake.slow?.countDown()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        Remotes.clock = { System.nanoTime() / 1_000_000 }
        RemoteChannel.thrifty = false
    }

    private fun noise(w: Int, h: Int, seed: Int, jpeg: Boolean = false): ByteArray {
        val random = Random(seed)
        val bitmap = Bitmap.createBitmap(IntArray(w * h) { (0xFF shl 24) or random.nextInt(0x1000000) }, w, h, Bitmap.Config.ARGB_8888)
        val format = if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
        return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
    }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun launch(path: String = "/net/s1/Tale 001.cbz"): ViewerActivity {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_PATH, path)
        return Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
    }

    /**
     * Battery saver on: nothing is fetched ahead from the share and no page sizes or seams
     * are scanned there, so the share reads only what the reader shows ([holdLaterPages]).
     */
    private fun saveBattery() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>().getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
    }

    /** Makes the share slow to read the book's later pages; once [settled], only what the test asks for next reads them. */
    private fun holdLaterPages(): CountDownLatch {
        val size = File(tmp.root, "share/Tale 001.cbz").length()
        fake.slowReads = size * 3 / 5 until size - 256 * 1024
        return CountDownLatch(1).also { fake.slow = it }
    }

    /** Waits until the share holds a request, as one waking its disk. */
    private fun awaitHeld() = idleUntil("the share holding a request") { fake.held.get() > 0 }

    /** True once the first page showed and the scans it holds back were let go ([ViewerActivity.openSettled] counts them only then). */
    private fun ViewerActivity.scansReleased() =
        ViewerActivity::class.java.getDeclaredField("scansReleased").apply { isAccessible = true }.getBoolean(this)

    /**
     * Waits until the book is open, its first page shows, its scans were let go, and
     * nothing the open started still runs: no decode, no auto-crop measure, no job.
     * The reader then asks the share for nothing more on its own.
     */
    private fun ViewerActivity.settled() = idleUntil(SETTLED) { isSettled() }

    private fun ViewerActivity.isSettled() = progress().visibility != View.VISIBLE && scansReleased() && openSettled() &&
        pageAdapter?.let { !it.blankAt(pages().currentItem) && it.measures == 0 } == true

    /** Waits as [settled]; how many items the pager had meanwhile, each time that changed. */
    private fun ViewerActivity.layoutsUntilSettled(): List<Int> {
        val looper = shadowOf(Looper.getMainLooper())
        val counts = ArrayList<Int>()
        awaitUntil(SETTLED) {
            while (!looper.isIdle) {
                looper.runOneTask()
                pages().adapter?.itemCount?.let { if (it != counts.lastOrNull()) counts += it }
            }
            isSettled()
        }
        return counts
    }

    private fun ViewerActivity.note() = findViewById<View>(R.id.viewer_share_wait)

    private fun ViewerActivity.progress() = findViewById<View>(R.id.viewer_progress)

    private fun ViewerActivity.pages() = findViewById<ViewPager2>(R.id.viewer_pager)

    @Test
    fun onAShareWhereReadAheadIsSkippedNoPageIsDecodedAhead() {
        fun ahead(speed: ShareSpeed): Int {
            Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = speed))) { fake }
            val viewer = launch()
            idleUntil("the pages laid out") { viewer.pages().adapter != null }
            val adapter = viewer.pages().adapter as PageAdapter
            return PageAdapter::class.java.getDeclaredField("preload").apply { isAccessible = true }.getInt(adapter)
        }
        assertEquals(0, ahead(ShareSpeed.SLOW))
        assertTrue(ahead(ShareSpeed.FAST) > 0)
    }

    @Test
    fun readAheadNoLongerSkippedOnSlowSharesReachesTheOpenBook() {
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = ShareSpeed.SLOW))) { fake }
        val viewer = launch()
        idleUntil("the book open and all its open started done") { viewer.progress().visibility != View.VISIBLE && viewer.openSettled() }
        fun ahead() = PageAdapter::class.java.getDeclaredField("preload").apply { isAccessible = true }.getInt(viewer.pages().adapter as PageAdapter)
        assertEquals(0, ahead())
        Prefs(ApplicationProvider.getApplicationContext()).slowSkip = emptySet()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ahead() > 0)
        // The pages now read ahead are in before the share goes.
        idleUntil("the pages read ahead") { !viewer.busy }
    }

    /** The open book's seam scan, if any. */
    private fun ViewerActivity.seamsJob(): Job? =
        ViewerActivity::class.java.getDeclaredField("seamsJob").apply { isAccessible = true }.get(this) as Job?

    @Test
    fun skippingEverythingOnSlowSharesStopsTheSeamScanUnderWay() {
        // JPEG pages, read for their sides alone: the seam scan reads them from the share ahead of the reader.
        val pages = (0 until 31).map { i -> Fixtures.entry("Tale 002-%03d.jpg".format(i), noise(160, 240, i, jpeg = true)) }
        val book = Fixtures.zip(File(tmp.root, "share/Tale 002.cbz"), *pages.toTypedArray())
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = ShareSpeed.SLOW))) { fake }
        // Reads of the later pages wait until the test ends.
        fake.slowReads = book.length() * 3 / 5 until book.length() - 256 * 1024
        fake.slow = CountDownLatch(1)
        val viewer = launch("/net/s1/Tale 002.cbz")
        // Scans start once the first page is drawn: a frame's time passes each round.
        idleUntil("a seam scan waiting on the share", step = { idleFor(16) }) { viewer.seamsJob()?.isActive == true && fake.held.get() > 0 }
        val scan = viewer.seamsJob()!!
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.slowSkip = prefs.slowSkip + NetSkip.ANY
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the seam scan still reads the share", scan.isCancelled)
    }

    @Test
    fun skipChoicesLettingGoOfSlowSharesStartTheScansOnTheOpenBook() {
        // JPEG pages, read for their sides alone: the seam scan reads them from the share ahead of the reader.
        val pages = (0 until 31).map { i -> Fixtures.entry("Tale 002-%03d.jpg".format(i), noise(160, 240, i, jpeg = true)) }
        val book = Fixtures.zip(File(tmp.root, "share/Tale 002.cbz"), *pages.toTypedArray())
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = ShareSpeed.SLOW))) { fake }
        // Reads of the later pages wait until the test ends.
        fake.slowReads = book.length() * 3 / 5 until book.length() - 256 * 1024
        fake.slow = CountDownLatch(1)
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.slowSkip = prefs.slowSkip + NetSkip.ANY
        val viewer = launch("/net/s1/Tale 002.cbz")
        // Scans would start once the first page is drawn: a frame's time passes each round.
        idleUntil("the scans let go and all the open started done", step = { idleFor(16) }) { viewer.scansReleased() && viewer.openSettled() }
        assertTrue("a size scan reads a share skipped for everything", viewer.sizesJob()?.isActive != true)
        assertTrue("a seam scan reads a share skipped for everything", viewer.seamsJob()?.isActive != true)
        prefs.slowSkip = prefs.slowSkip - NetSkip.ANY
        shadowOf(Looper.getMainLooper()).idle()
        idleUntil("a size scan reading the share", step = { idleFor(16) }) { viewer.sizesJob()?.isActive == true }
        idleUntil("a seam scan reading the share", step = { idleFor(16) }) { viewer.seamsJob()?.isActive == true }
    }

    /** The open book's page size scan, if any. */
    private fun ViewerActivity.sizesJob(): Job? =
        ViewerActivity::class.java.getDeclaredField("sizesJob").apply { isAccessible = true }.get(this) as Job?

    @Test
    fun aBookOpeningSlowlySaysSoAfterTwoSecondsUntilItOpens() {
        val held = CountDownLatch(1)
        fake.slow = held
        val viewer = launch()
        awaitHeld()
        idleFor(1_500)
        assertEquals(View.VISIBLE, viewer.progress().visibility)
        assertEquals(View.GONE, viewer.note().visibility)
        idleFor(600)
        assertEquals(View.VISIBLE, viewer.note().visibility)
        // Waking the disk takes long, but fails nothing.
        idleFor(15_000)
        assertEquals(View.VISIBLE, viewer.note().visibility)
        fake.slow = null
        held.countDown()
        idleUntil("the book open") { viewer.progress().visibility != View.VISIBLE }
        assertEquals(View.GONE, viewer.note().visibility)
        assertFalse(viewer.isFinishing)
        assertEquals(PAGES, viewer.pages().adapter!!.itemCount)
    }

    @Test
    fun aPageRefusedOnAShareWithoutAUserNameSaysGuestsAre() {
        Remotes.serve(listOf(FakeRemoteFs.share().copy(user = "", password = ""))) { fake }
        saveBattery()
        val viewer = launch()
        viewer.settled()
        fake.refuse = RemoteException.Reason.DENIED
        viewer.pages().setCurrentItem(PAGES - 2, false)
        fun shown() = ((viewer.pages().getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(PAGES - 2) as? PageAdapter.PageHolder)?.images?.get(0)?.drawable
        idleUntil("the page to fail") { shown() is ErrorPageDrawable }
        assertEquals(viewer.getString(R.string.share_no_guest), (shown() as ErrorPageDrawable).reason)
    }

    @Test
    fun aPageLoadingSlowlySaysSoUntilItShows() {
        saveBattery()
        val viewer = launch()
        viewer.settled()
        val held = holdLaterPages()
        viewer.pages().setCurrentItem(PAGES - 2, false)
        awaitHeld()
        idleFor(1_500)
        assertEquals(View.GONE, viewer.note().visibility)
        idleFor(600)
        assertEquals(View.VISIBLE, viewer.note().visibility)
        fake.slow = null
        held.countDown()
        idleUntil("the note gone") { viewer.note().visibility != View.VISIBLE }
        assertEquals(View.GONE, viewer.note().visibility)
        assertFalse(viewer.isFinishing)
    }

    @Test
    fun otherWorkOnTheShareAnsweringNeverHidesTheWait() {
        File(tmp.root, "share/notes.txt").writeText("cover scan")
        saveBattery()
        val viewer = launch()
        viewer.settled()
        val held = holdLaterPages()
        viewer.pages().setCurrentItem(PAGES - 2, false)
        awaitHeld()
        idleFor(1_500)
        // A cover scan reading another file of the same share, answered at once.
        thread { Remotes.open("/net/s1/notes.txt").use { it.read(0, ByteArray(4), 0, 4) } }.join()
        idleFor(600)
        assertEquals(View.VISIBLE, viewer.note().visibility)
        assertEquals(View.VISIBLE, viewer.findViewById<View>(R.id.viewer_share_wait_spinner).visibility)
        fake.slow = null
        held.countDown()
        idleUntil("the note gone") { viewer.note().visibility != View.VISIBLE }
        assertFalse(viewer.isFinishing)
    }

    @Test
    fun aPageThatShowsAtOnceSaysNothing() {
        val viewer = launch()
        viewer.settled()
        idleFor(3_000)
        assertEquals(View.GONE, viewer.note().visibility)
    }

    @Test
    fun twoPagesCroppedTogetherSayWhileMeasuredSlowly() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.twoPage = TwoPage.ON
        prefs.autoCrop = true
        saveBattery()
        val viewer = launch()
        viewer.settled()
        val held = holdLaterPages()
        // A pair far ahead: its shared crop measures both pages from the share first.
        val pages = viewer.pages()
        pages.setCurrentItem(pages.adapter!!.itemCount - 2, false)
        awaitHeld()
        idleFor(2_100)
        assertEquals(View.VISIBLE, viewer.note().visibility)
        fake.slow = null
        held.countDown()
        idleUntil("the note gone") { viewer.note().visibility != View.VISIBLE }
        assertEquals(View.GONE, viewer.note().visibility)
        assertFalse(viewer.isFinishing)
    }

    /** Its folder's listing tells its stat too. */
    @Test
    fun aBookOpensWithoutAskingForItsStatAlone() {
        val viewer = launch()
        viewer.settled()
        assertEquals(1, fake.lists)
        assertEquals(0, fake.stats)
    }

    /**
     * Opens book Tale 003 of 16 pages, the 14th called a front cover by a ComicInfo.xml stored after
     * the first [before] pages, until it settled; its file.
     */
    private fun openWithACoverInside(before: Int): File {
        // On a share fast enough to read page sizes ahead.
        Remotes.serve(listOf(FakeRemoteFs.share().copy(speed = ShareSpeed.FAST))) { fake }
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
        val pages = (1..16).map { i -> Fixtures.entry("Tale 003-%03d.png".format(i), noise(200, 300, i)) }
        val info = "<ComicInfo><Pages>${(0..15).joinToString("") { "<Page Image=\"$it\"${if (it == 13) " Type=\"FrontCover\"" else ""}/>" }}</Pages></ComicInfo>"
        val entries = pages.take(before) + Fixtures.entry("ComicInfo.xml", info.toByteArray()) + pages.drop(before)
        val book = Fixtures.zip(File(tmp.root, "share/Tale 003.cbz"), *entries.toTypedArray())
        launch("/net/s1/Tale 003.cbz").settled()
        return book
    }

    /**
     * Opens the book of [openWithACoverInside] again, its direction not detected, while the share
     * holds back its ComicInfo.xml, until its first page shows. The hold, and the reader.
     */
    private fun reopenWithItsComicInfoHeld(): Pair<CountDownLatch, ViewerActivity> {
        Prefs(ApplicationProvider.getApplicationContext()).detectDirection = false
        val book = openWithACoverInside(before = 14)
        val at = book.readBytes().toString(Charsets.ISO_8859_1).indexOf("ComicInfo.xml").toLong()
        fake.slowReads = at until at + 13
        val held = CountDownLatch(1).also { fake.slow = it }
        val viewer = launch("/net/s1/Tale 003.cbz")
        idleUntil("the first page shown") { viewer.progress().visibility != View.VISIBLE && viewer.pageAdapter?.blankAt(0) == false }
        awaitHeld()
        idleUntil("the pages decoded") { !viewer.busy }
        assertFalse("its ComicInfo may lay it out again", viewer.openSettled())
        return held to viewer
    }

    /** Opens the book of [openWithACoverInside] again; how many items its layouts had ([layoutsUntilSettled]), the share held until the reader is up so none goes unseen. */
    private fun layoutsOnReopening(): List<Int> {
        val held = CountDownLatch(1).also { fake.slow = it }
        val viewer = launch("/net/s1/Tale 003.cbz")
        held.release()
        return viewer.layoutsUntilSettled()
    }

    private fun CountDownLatch.release() {
        fake.slow = null
        countDown()
    }

    @Test
    fun aBookWhosePageSizesAreKnownShowsBeforeItsComicInfoIsRead() {
        Prefs(ApplicationProvider.getApplicationContext()).twoPage = TwoPage.ON
        val (held, viewer) = reopenWithItsComicInfoHeld()
        assertEquals("[1][2 3]...[14 15][16]", 9, viewer.pages().adapter!!.itemCount)
        held.release()
        idleUntil("the cover laid out alone") { viewer.pages().adapter!!.itemCount == 10 }
    }

    @Test
    fun aBookWhoseComicInfoWasReadForItsDirectionIsLaidOutByItAtOnce() {
        Prefs(ApplicationProvider.getApplicationContext()).twoPage = TwoPage.ON
        openWithACoverInside(before = 14)
        assertEquals(listOf(10), layoutsOnReopening())
    }

    /** The zip's end, read as it opens, holds it. */
    @Test
    fun aBookWhoseComicInfoIsStoredLastIsLaidOutByItAtOnce() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.twoPage = TwoPage.ON
        prefs.detectDirection = false
        openWithACoverInside(before = 16)
        assertEquals(listOf(10), layoutsOnReopening())
    }

    @Test
    fun aStripShowsBeforeItsComicInfoIsReadAndIsPagedByItOnceChosen() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.twoPage = TwoPage.ON
        prefs.perSeries = false
        prefs.pageMode = "continuous"
        prefs.readingDir = "ttb"
        // No page size is read but those the book opens on.
        prefs.saverScans = true
        saveBattery()
        val (held, viewer) = reopenWithItsComicInfoHeld()
        assertEquals(View.VISIBLE, viewer.findViewById<View>(R.id.viewer_vertical).visibility)
        ReaderSheet(viewer).tap(R.id.btn_dir_ltr).dialog.dismiss()
        assertEquals("[1][2 3]...[14 15][16]", 9, viewer.pages().adapter!!.itemCount)
        held.release()
        idleUntil("the cover laid out alone") { viewer.pages().adapter!!.itemCount == 10 }
    }

    private companion object {
        const val PAGES = 16
        const val SETTLED = "the first page shown, its scans let go, all the open started done"
    }
}
