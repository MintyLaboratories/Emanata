package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.os.Environment
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.snackbar.Snackbar
import minty.emanata.R
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.FakeArchive
import minty.emanata.data.BookCaches
import minty.emanata.data.BookIds
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.net.FakeWeb
import minty.emanata.net.MeteredStart
import minty.emanata.net.Remotes
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch

/** Download on the catalog's screen: what it offers, asks and says, and what opens afterwards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w900dp-h700dp")
class CatalogDownloadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private var controller: ActivityController<CatalogActivity>? = null
    private lateinit var top: File
    private val one = archive.pdf("One.pdf")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        prefs = Prefs(context)
        CatalogShare.metered(false)
        FileWork.reset()
        ShadowToast.reset()
        ShadowDialog.reset()
        top = File(Environment.getExternalStorageDirectory(), "!Downloaded")
        top.deleteRecursively()
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        idleUntil("the downloads") { !FileWork.busy }
        controller?.let { c -> idleUntil("the screen's leftover work") { c.get().model.top.job?.isActive != true && c.get().copyJob?.isActive != true } }
        close()
        FileWork.reset()
        share.close()
        web.close()
    }

    private fun close() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    private val screen: CatalogActivity get() = controller!!.get()
    private val grid: RecyclerView get() = screen.findViewById(R.id.catalog_grid)

    private fun launch(path: String = "/net/${CatalogShare.ID}") {
        controller = Robolectric.buildActivity(CatalogActivity::class.java, CatalogActivity.intentOf(context, path)).setup()
        settle()
    }

    private fun settle() {
        idleUntil("the catalog listed") { !screen.model.top.loading && screen.copyJob?.isActive != true && (grid.adapter as CatalogAdapter).settled }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun cell(title: String): View {
        val at = (grid.adapter as CatalogAdapter).currentList.indexOfFirst { it.entry?.title == title }
        return grid.findViewHolderForAdapterPosition(at)!!.itemView
    }

    private fun dialog() = ShadowDialog.getLatestDialog() as AlertDialog

    private fun menu(title: String): List<String> {
        cell(title).performLongClick()
        return dialog().listView.let { l -> (0 until l.adapter.count).map { l.adapter.getItem(it).toString() } }
    }

    private fun choose(title: String, action: String) {
        val at = menu(title).indexOf(action)
        assertTrue(action, at >= 0)
        shadowOf(dialog().listView).performItemClick(at)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun mark(title: String) = cell(title).findViewById<TextView>(R.id.catalog_closed).takeIf { it.visibility == View.VISIBLE }?.text?.toString()

    /** Waits for the download, told and marked. */
    private fun downloaded(file: File) {
        idleUntil("the download told") { file.isFile && FileWork.operations.value.isEmpty() }
        settle()
    }

    private fun started(): Intent? = shadowOf(screen).nextStartedActivity

    private fun opened() = started()?.getStringExtra(ViewerActivity.EXTRA_PATH)

    private fun snackbar(): Snackbar.SnackbarLayout? {
        fun find(v: View): Snackbar.SnackbarLayout? =
            v as? Snackbar.SnackbarLayout ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return find(screen.window.decorView)
    }

    @Test
    fun aBookGoesToTheItemsFolderIsMarkedAndOpensFromThere() {
        archive.item("item-a", "Item: A", one, archive.pdf("Two.pdf"))
        launch("/net/${CatalogShare.ID}/item-a")
        assertEquals(listOf("Open", "Download", "Share link", "Open in browser"), menu("One"))
        assertNull(mark("One"))
        choose("One", "Download")
        val copy = File(top, "Item_ A/One.pdf")
        downloaded(copy)
        assertArrayEquals(one.bytes, copy.readBytes())
        assertEquals("Downloaded" to null, mark("One") to mark("Two"))
        assertEquals("Copied; 1 new file is in Device / Downloaded / Item_ A", snackbar()!!.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).text.toString())
        snackbar()!!.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
        val show = started()!!
        assertEquals(ListActivity::class.java.name to copy.path, show.component!!.className to show.getStringExtra(ListActivity.EXTRA_HIGHLIGHT))
        assertEquals(copy.parentFile!!, File(show.data!!.path!!))
        // From now on a tap opens the copy, asking the server nothing; reading it online is still there.
        val asked = web.asked.size
        cell("One").performClick()
        assertEquals(copy.path, opened())
        assertEquals(asked, web.asked.size)
        assertEquals(listOf("Open", "Read online", "Share link", "Open in browser"), menu("One"))
        choose("One", "Read online")
        assertEquals(CatalogShare.path("item-a", "One.pdf"), opened())
        // The copy deleted, it is as before.
        copy.delete()
        controller!!.pause().stop().start().resume()
        settle()
        assertNull(mark("One"))
        cell("One").performClick()
        assertEquals(CatalogShare.path("item-a", "One.pdf"), opened())
    }

    /** As by turning the device right after the tap. */
    @Test
    fun aDownloadTappedGoesOnThoughTheScreenClosesAtOnce() {
        archive.item("item-a", "Item: A", one, archive.pdf("Two.pdf"))
        launch("/net/${CatalogShare.ID}/item-a")
        val closing = controller!!
        closing.closeRightAfter { choose("One", "Download") }
        controller = null
        val copy = File(top, "Item_ A/One.pdf")
        idleUntil("the download") { copy.isFile && !FileWork.busy }
        assertArrayEquals(one.bytes, copy.readBytes())
    }

    @Test
    fun anItemOfOneBookIsDownloadedFromTheList() {
        archive.item("item-a", "Item A", one)
        archive.item("item-b", "Item B", archive.pdf("Two.pdf"), archive.pdf("Three.pdf"))
        archive.collection("shelf-a", "Shelf A")
        launch()
        assertFalse("Download" in menu("Shelf A"))
        val gate = CountDownLatch(1)
        val metadata = web.answerOf("archive.org", "/metadata/item-a")
        web.on("archive.org", "/metadata/item-a") { gate.await(); metadata(it) }
        choose("Item A", "Download")
        assertTrue(screen.findViewById<View>(R.id.catalog_pending).isShown)
        gate.countDown()
        val copy = File(top, "One.pdf")
        downloaded(copy)
        assertFalse(screen.findViewById<View>(R.id.catalog_pending).isShown)
        assertArrayEquals(one.bytes, copy.readBytes())
        cell("Item A").performClick()
        settle()
        assertEquals(copy.path, opened())
        // One of several lists them.
        choose("Item B", "Download")
        idleUntil("its list") { screen.model.top.title == "Item B" }
        settle()
        assertEquals("Several books are here: long-press one to download it", ShadowToast.getTextOfLatestToast())
        assertFalse(FileWork.busy)
    }

    @Test
    fun aCopyIsStillKnownOnceTheCacheIsClearedAndItsFolderListed() {
        archive.item("item-a", "Item A", one, archive.pdf("Two.pdf"))
        launch("/net/${CatalogShare.ID}/item-a")
        choose("One", "Download")
        val copy = File(top, "Item A/One.pdf")
        downloaded(copy)
        close()
        BookCaches.clear(context)
        // As the library lists its folder.
        BookIds.find(copy)
        launch("/net/${CatalogShare.ID}/item-a")
        assertEquals("Downloaded" to null, mark("One") to mark("Two"))
        cell("One").performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(copy.path, opened())
    }

    @Test
    fun aBookThatCannotBeHadIsNotOffered() {
        archive.item("item-a", "Item A", one, meta = JSONObject().put("access-restricted-item", "true"))
        launch("/net/${CatalogShare.ID}/item-a")
        assertFalse("Download" in menu("One"))
    }

    @Test
    fun aNameTakenAsks() {
        archive.item("item-a", "Item A", one)
        val there = File(top, "One.pdf")
        fun again(): AlertDialog {
            there.parentFile!!.mkdirs()
            there.writeText("mine")
            choose("One", "Download")
            idleUntil("asked") { dialog().isShowing && dialog().getButton(AlertDialog.BUTTON_NEUTRAL)?.text == "Keep both" }
            return dialog()
        }
        launch("/net/${CatalogShare.ID}/item-a")
        again().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(FileWork.busy)
        again().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("replaced") { there.length() == one.bytes.size.toLong() }
        downloaded(there)
        BookIds.removed(there.path)
        there.delete()
        controller!!.pause().stop().start().resume()
        settle()
        again().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        downloaded(File(top, "One (2).pdf"))
        assertEquals("mine", there.readText())
    }

    @Test
    fun onAMeteredConnectionItIsBlockedOrAsks() {
        val large = FakeArchive.Book("Large.pdf", ByteArray(2_000_000) { it.toByte() })
        archive.item("item-a", "Item A", large)
        launch("/net/${CatalogShare.ID}/item-a")
        CatalogShare.metered(true)
        prefs.meteredStart = MeteredStart.BLOCK
        choose("Large", "Download")
        idleUntil("told") { ShadowToast.getTextOfLatestToast() == "Download blocked on a metered connection. See Settings › Network." }
        prefs.meteredStart = MeteredStart.ASK
        prefs.meteredWarnMb = 1
        choose("Large", "Download")
        idleUntil("asked") { dialog().isShowing && dialog().getButton(AlertDialog.BUTTON_POSITIVE)?.text == "Download anyway" }
        dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(FileWork.busy || top.exists())
        choose("Large", "Download")
        idleUntil("asked again") { dialog().isShowing && dialog().getButton(AlertDialog.BUTTON_POSITIVE)?.text == "Download anyway" }
        dialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        downloaded(File(top, "Large.pdf"))
        prefs.meteredStart = MeteredStart.ASK
    }

    @Test
    fun itGoesOnAfterTheScreenClosesAndIsNotStartedTwice() {
        archive.item("item-a", "Item A", one)
        val gate = CountDownLatch(1)
        val whole = web.answerOf("node1.archive.org", "/9/items/item-a/One.pdf")
        web.on("node1.archive.org", "/9/items/item-a/One.pdf") { gate.await(); whole(it) }
        launch("/net/${CatalogShare.ID}/item-a")
        choose("One", "Download")
        idleUntil("it runs") { FileWork.current != null }
        assertTrue("the catalog can't be removed meanwhile", FileWork.usesShare(CatalogShare.ID))
        choose("One", "Download")
        idleUntil("told") { ShadowToast.getTextOfLatestToast() == "One.pdf is being downloaded already" }
        settle()
        close()
        gate.countDown()
        val copy = File(top, "One.pdf")
        idleUntil("the download") { !FileWork.busy }
        assertArrayEquals(one.bytes, copy.readBytes())
        assertEquals(1, FileWork.operations.value.size)
    }
}
