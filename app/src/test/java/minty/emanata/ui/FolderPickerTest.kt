package minty.emanata.ui

import minty.emanata.testing.assertTyping
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import minty.emanata.testing.withIoBusy
import minty.emanata.testing.toggleFavorite
import android.Manifest
import android.app.Application
import android.app.Dialog
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.ComicFolders
import minty.emanata.data.Library
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import minty.emanata.files.DeviceSpace
import minty.emanata.net.AesGcmBox
import minty.emanata.net.ChangeRefused
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeRemoteFs.Change
import minty.emanata.net.Metered
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.ShareStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class FolderPickerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var root: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        root = Environment.getExternalStorageDirectory()
        root.mkdirs()
    }

    @After
    fun tearDown() {
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        ComicFolders.maxListings = ComicFolders.MAX_LISTINGS
        ComicFolders.beforeLook = null
        DeviceSpace.canWrite = { it.canWrite() }
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    /** Waits until a dialog other than [shown] opens: each list of folders is read on the IO pool. Returns it. */
    private fun dialogAfter(what: String, shown: Dialog?): AlertDialog {
        idleUntil(what) { ShadowDialog.getLatestDialog()?.let { it !== shown && it.isShowing } == true }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.items(): List<String> =
        (0 until listView.adapter.count).map { listView.adapter.getItem(it).toString() }

    private fun AlertDialog.list(): ListView = findViewById(R.id.picker_list)!!

    /** The rows as they read: `..` and the folder names. */
    private fun AlertDialog.rows(): List<String> {
        val list = list()
        return (0 until list.adapter.count).map {
            list.adapter.getView(it, null, list).findViewById<TextView>(R.id.picker_row_name).text.toString()
        }
    }

    private fun AlertDialog.crumbs(): List<String> = findViewById<CrumbBar>(R.id.picker_crumbs)!!.crumbs.map { it.label }

    /** The crumb bar as it reads on screen, separators included. */
    private fun AlertDialog.crumbText(): String = texts(findViewById<CrumbBar>(R.id.picker_crumbs)!!).joinToString(" ")

    private fun texts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun AlertDialog.tapRow(name: String) {
        val at = rows().indexOf(name)
        assertTrue("no row $name in ${rows()}", at >= 0)
        list().performItemClick(list().adapter.getView(at, null, list()), at, at.toLong())
    }

    /** Taps the crumb reading [label], as a finger would. */
    private fun AlertDialog.tapCrumb(label: String) {
        val view = findText(findViewById<CrumbBar>(R.id.picker_crumbs)!!, label)
        assertTrue("crumb $label not tappable", view!!.performClick())
    }

    private fun findText(view: View, text: String): TextView? = when (view) {
        is TextView -> view.takeIf { it.text.toString() == text }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findText(view.getChildAt(it), text) }
        else -> null
    }

    /** Waits until [dialog] shows the folder with [crumbs]. */
    private fun waitFor(dialog: AlertDialog, vararg crumbs: String) =
        idleUntil("the picker at ${crumbs.joinToString(" / ")}") { dialog.crumbs() == crumbs.toList() }

    private fun AlertDialog.home(): View = findViewById(R.id.picker_home)!!

    /** Presses and releases the back key on the dialog's window, where the system delivers it. */
    private fun AlertDialog.pressBack() {
        val decor = window!!.decorView
        decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
    }

    private fun activity() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()

    @Test
    fun listsFavoriteFoldersFirstThenRootsThenBrowsingInOneDialog() {
        val library = Library(context)
        val alpha = File(root, "Alpha").apply { mkdirs() }
        val beta = File(root, "Beta").apply { mkdirs() }
        val book = File(root, "a.cbz").apply { createNewFile() }
        listOf(beta, book, alpha).forEach { library.toggleFavorite(it) }
        val activity = activity()
        var picked: String? = null
        FolderPicker(activity, activity.lifecycleScope) { picked = it }.show()
        val first = dialogAfter("the picker", null)
        assertEquals(listOf("Alpha", "Beta", "Device", "Other folder…"), first.items())

        first.listView.performItemClick(null, 3, 3)
        val browser = dialogAfter("the device's folders", first)
        waitFor(browser, "Storage")
        assertEquals(listOf("Alpha", "Beta"), browser.rows())
        assertEquals(View.GONE, browser.home().visibility)

        browser.tapRow("Alpha")
        waitFor(browser, "Storage", "Alpha")
        assertSame("the same dialog shows the next folder", browser, ShadowDialog.getLatestDialog())
        assertTrue(browser.isShowing)
        assertEquals(listOf(".."), browser.rows())
        assertEquals(View.VISIBLE, browser.home().visibility)
        assertEquals(View.VISIBLE, browser.findViewById<View>(R.id.picker_empty)!!.visibility)
        assertEquals("No folders here", browser.findViewById<TextView>(R.id.picker_empty)!!.text.toString())

        browser.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(alpha.absolutePath, picked)
    }

    @Test
    fun parentRowCrumbsHouseAndBackMoveInPlace() {
        val deep = File(root, "a/b/c").apply { mkdirs() }
        File(root, "a/b/c2").mkdirs()
        val activity = activity()
        var picked: String? = null
        FolderPicker(activity, activity.lifecycleScope) { picked = it }.browseFrom(deep.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "a", "b", "c")
        assertEquals("no app icon and no separator before the root", "Storage / a / b / c", dialog.crumbText())
        assertEquals(View.GONE, dialog.findViewById<CrumbBar>(R.id.picker_crumbs)!!.locationsButton.visibility)

        dialog.tapRow("..")
        waitFor(dialog, "Storage", "a", "b")
        assertEquals(listOf("..", "c", "c2"), dialog.rows())
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.picker_empty)!!.visibility)

        dialog.tapCrumb("a")
        waitFor(dialog, "Storage", "a")

        dialog.home().performClick()
        waitFor(dialog, "Storage")
        assertFalse("no .. at a root", ".." in dialog.rows())

        dialog.tapRow("a")
        waitFor(dialog, "Storage", "a")
        dialog.pressBack()
        waitFor(dialog, "Storage")
        assertTrue("back goes up while there is an up", dialog.isShowing)
        dialog.pressBack()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("back at a root closes the picker", dialog.isShowing)
        assertNull(picked)
        assertSame(dialog, ShadowDialog.getLatestDialog())
    }

    @Test
    fun listsOnlyFoldersInNaturalOrderWithoutDotFolders() {
        val top = File(root, "top")
        listOf("10", "9", ".hidden", "Comics").forEach { File(top, it).mkdirs() }
        File(top, "book.cbz").createNewFile()
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope) {}.browseFrom(top.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "top")
        assertEquals(listOf("..", "9", "10", "Comics"), dialog.rows())
    }

    @Test
    fun aFolderGoneByThenListsItsNearestParentSayingSo() {
        val a = File(root, "a").apply { mkdirs() }
        val doomed = File(a, "doomed").apply { mkdirs() }
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope) {}.browseFrom(File(a, "missing/deeper").absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "a")
        assertEquals("That folder no longer exists", ShadowToast.getTextOfLatestToast())

        ShadowToast.reset()
        doomed.delete()
        dialog.tapRow("doomed")
        idleUntil("the gone note") { ShadowToast.getTextOfLatestToast() == "That folder no longer exists" }
        idleUntil("a read again without doomed") { dialog.rows() == listOf("..") }
        assertEquals(listOf("Storage", "a"), dialog.crumbs())
        assertSame(dialog, ShadowDialog.getLatestDialog())
    }

    /** A share served from a local folder holding `Series/Inner`, its root among the storage roots. */
    private fun share(): Pair<FakeRemoteFs, StorageRoot> {
        val dir = tmp.newFolder("share")
        File(dir, "Series/Inner").mkdirs()
        val fake = FakeRemoteFs(dir)
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        Remotes.connector = { fake }
        return fake to StorageRoots.list(context).first { it.kind == StorageRoot.Kind.SHARE }
    }

    @Test
    fun aShareThatFailsShowsTheFolderEmptyWithTheReason() {
        val (fake, share) = share()
        fake.offline = true
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope) {}.browseFrom(share.path + "/Series")
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A", "Series")
        assertEquals(listOf(".."), dialog.rows())
        assertEquals("Share A isn't reachable", dialog.findViewById<TextView>(R.id.picker_empty)!!.text.toString())
        assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.picker_empty)!!.visibility)
    }

    @Test
    fun aSlowFolderShowsReadingAndANewerMoveWins() {
        val (fake, share) = share()
        val activity = activity()
        var picked: String? = null
        val picker = FolderPicker(activity, activity.lifecycleScope) { picked = it }
        picker.browseFrom(share.path + "/Series")
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A", "Series")
        assertEquals(listOf("..", "Inner"), dialog.rows())
        val progress = dialog.findViewById<View>(R.id.picker_progress)!!

        val gate = CountDownLatch(1)
        fake.slow = gate
        val listed = fake.lists
        dialog.tapRow("Inner")
        awaitUntil("the share asked for Inner") { fake.held.get() == 1 }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FolderBrowser.PROGRESS_DELAY_MS - 1))
        assertEquals(View.INVISIBLE, progress.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertEquals(View.VISIBLE, progress.visibility)
        assertEquals("the folder shown stays until the next one is read", listOf("Share A", "Series"), dialog.crumbs())

        val stale = picker.browser!!.reading!!
        dialog.home().performClick()
        waitFor(dialog, "Storage")
        assertEquals(View.INVISIBLE, progress.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FolderBrowser.PROGRESS_DELAY_MS))
        assertEquals("no bar after a read faster than the delay", View.INVISIBLE, progress.visibility)
        fake.slow = null
        gate.countDown()
        idleUntil("the read of Inner over") { stale.isCompleted }
        assertTrue(fake.lists > listed)
        assertEquals(listOf("Storage"), dialog.crumbs())

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(root.absolutePath, picked)
    }

    @Test
    fun closingThePickerDuringAReadDropsTheRead() {
        val (fake, share) = share()
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(share.path + "/Series")
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A", "Series")
        val progress = dialog.findViewById<View>(R.id.picker_progress)!!

        val gate = CountDownLatch(1)
        fake.slow = gate
        dialog.tapRow("Inner")
        awaitUntil("the share asked for Inner") { fake.held.get() == 1 }
        val held = picker.browser!!.reading!!
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FolderBrowser.PROGRESS_DELAY_MS))
        assertEquals("no bar on a closed picker", View.INVISIBLE, progress.visibility)

        File(tmp.root, "share/Series/Inner").delete()
        ShadowToast.reset()
        val listed = fake.lists
        fake.slow = null
        gate.countDown()
        idleUntil("the read of Inner over") { held.isCompleted }
        assertEquals("only the held listing ran", listed + 1, fake.lists)
        assertSame("no read after the picker closed", held, picker.browser!!.reading)
        assertNull("no gone note after the picker closed", ShadowToast.getTextOfLatestToast())
        assertEquals(listOf("Share A", "Series"), dialog.crumbs())
    }

    @Test
    fun aShareFolderGoneAfterItWasListedListsItsParentAgain() {
        val (_, share) = share()
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope) {}.browseFrom(share.path + "/Series")
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A", "Series")
        assertEquals(listOf("..", "Inner"), dialog.rows())

        File(tmp.root, "share/Series/Inner").delete()
        dialog.tapRow("Inner")
        idleUntil("the gone note") { ShadowToast.getTextOfLatestToast() == "That folder no longer exists" }
        idleUntil("Series read again without Inner") { dialog.rows() == listOf("..") }
        assertEquals(listOf("Share A", "Series"), dialog.crumbs())
    }

    @Test
    fun aFolderGoneWithItsWholeRootKeepsTheFolderShown() {
        File(root, "a/b").mkdirs()
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(File(root, "a").absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "a")
        val progress = dialog.findViewById<View>(R.id.picker_progress)!!

        assertTrue(root.deleteRecursively())
        dialog.tapRow("b")
        val read = picker.browser!!.reading!!
        idleUntil("the gone note") { ShadowToast.getTextOfLatestToast() == "That folder no longer exists" }
        idleUntil("the read over") { read.isCompleted }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FolderBrowser.PROGRESS_DELAY_MS))
        assertEquals("no bar once nothing is left to read", View.INVISIBLE, progress.visibility)
        assertSame("nowhere else to read", read, picker.browser!!.reading)
        assertEquals(listOf("Storage", "a"), dialog.crumbs())
        assertEquals(listOf("..", "b"), dialog.rows())
        assertTrue(dialog.isShowing)
    }

    @Test
    fun thePickerTakesAllTheHeightOfferedUpToItsCap() {
        val activity = activity()
        val layout = android.view.LayoutInflater.from(activity).inflate(R.layout.dialog_folder_picker, null) as FillHeightLayout
        val width = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
        layout.measure(width, View.MeasureSpec.makeMeasureSpec(layout.maxHeight / 2, View.MeasureSpec.AT_MOST))
        assertEquals("an empty picker still fills what is offered", layout.maxHeight / 2, layout.measuredHeight)
        layout.measure(width, View.MeasureSpec.makeMeasureSpec(layout.maxHeight * 2, View.MeasureSpec.AT_MOST))
        assertEquals(layout.maxHeight, layout.measuredHeight)
        layout.measure(width, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals(layout.maxHeight, layout.measuredHeight)
    }

    @Test
    fun theConvertedFolderIsListedByTheNameItIsShownBy() {
        File(root, "!Converted").mkdirs()
        File(root, "Alpha").mkdirs()
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope) {}.browseFrom(root.absolutePath)
        val browser = dialogAfter("the device's folders", null)
        waitFor(browser, "Storage")
        assertEquals(listOf("Converted", "Alpha"), browser.rows())
        browser.tapRow("Converted")
        waitFor(browser, "Storage", "Converted")
    }

    /** The output location: no share, no favorite on one, its own title. */
    @Test
    fun aDevicePickerOffersNoShares() {
        share()
        val library = Library(context)
        library.toggleFavorite(File(root, "Alpha").apply { mkdirs() })
        library.toggleFavorite(Remotes.file("/net/s1/Series"))
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope, title = R.string.pref_output_location, deviceOnly = true) {}.show()
        val first = dialogAfter("the picker", null)
        assertEquals(listOf("Alpha", "Device", "Other folder…"), first.items())
        assertEquals("Output location", first.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        first.dismiss()
        FolderPicker(activity, activity.lifecycleScope) {}.show()
        assertEquals(listOf("Alpha", "Series", "Device", "Share A", "Other folder…"), dialogAfter("the other picker", first).items())
    }

    /** An online catalog is no place to start in or keep files; one of its folders may be a favorite. */
    @Test
    fun noPickerOffersAnOnlineCatalog() {
        val items = tmp.newFolder("items").also { File(it, "item").mkdirs() }
        Remotes.serve(listOf(Share(ArchiveAddress.ID, "Catalog", ArchiveAddress, "", ""))) { FakeRemoteFs(items) }
        Library(context).toggleFavorite(Remotes.file("/net/${ArchiveAddress.ID}/item"))
        assertEquals(StorageRoot.Kind.CATALOG, StorageRoots.list(context).last().kind)
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.show()
        val first = dialogAfter("the picker", null)
        assertEquals(listOf("Device", "Other folder…"), first.items())
        picker.showLibraries {}
        assertEquals(listOf("Device", "Other folder…"), dialogAfter("the Locations", first).items())
        // Still named where a path in it is told.
        assertEquals("Catalog / item", FolderPicker.describe(context, "/net/${ArchiveAddress.ID}/item/").toString().trim())
    }

    @Test
    fun describeUsesTheFavoriteLabelElseTheCrumbs() {
        val library = Library(context)
        val stacks = File(root, "stacks/Comics").apply { mkdirs() }
        File(root, "books/Comics").apply { mkdirs() }.let { library.toggleFavorite(it) }
        library.toggleFavorite(stacks)
        assertEquals("stacks/Comics", FolderPicker.describe(context, stacks.absolutePath).toString())
        assertEquals("Device / Other", FolderPicker.describe(context, File(root, "Other").absolutePath).toString())
    }
    /** A drive in the temporary folder holding [folders], as a root of [kind] named [label]. */
    private fun drive(name: String, label: String, kind: StorageRoot.Kind, vararg folders: String): StorageRoot {
        val dir = tmp.newFolder(name)
        folders.forEach { File(dir, it).mkdirs() }
        return StorageRoot(dir.absolutePath, label, kind)
    }

    private fun AlertDialog.ok(): Button = getButton(DialogInterface.BUTTON_POSITIVE)

    private fun AlertDialog.new(): Button = getButton(DialogInterface.BUTTON_NEUTRAL)

    private fun color(view: View, attr: Int) = MaterialColors.getColor(view, attr)

    /** Presses New and answers its question with [name] (or what it offers when null); returns what it offered. */
    private fun AlertDialog.makeFolder(picker: FolderPicker, name: String?): String {
        new().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("New keeps the picker open", isShowing)
        val ask = picker.browser!!.newFolderDialog!!
        assertTrue(ask.isShowing)
        val input = findEdit(ask.window!!.decorView)!!
        val offered = input.text.toString()
        ask.assertTyping(input, selected = offered)
        if (name != null) input.setText(name)
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return offered
    }

    private fun findEdit(view: View): EditText? = when (view) {
        is EditText -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findEdit(view.getChildAt(it)) }
        else -> null
    }

    /** The rows marked suggested, by name. */
    private fun AlertDialog.suggestedRows(): List<String> {
        val list = list()
        return (0 until list.adapter.count).mapNotNull {
            val row = list.adapter.getView(it, null, list)
            val name = row.findViewById<TextView>(R.id.picker_row_name).text.toString()
            name.takeIf { row.contentDescription == "$name, suggested" }
        }
    }

    @Test
    fun parentAtStorageLeadsToTheVolumeListWhileADriveIsMounted() {
        File(root, "Alpha").mkdirs()
        val usb = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB, "Scans")
        val card = drive("5E6F-7A8B", "SD card", StorageRoot.Kind.REMOVABLE)
        val roots = StorageRoots.ordered(StorageRoots.list(context) + usb + card)
        val activity = activity()
        var picked: String? = null
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { roots }) { picked = it }
        picker.browseFrom(root.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage")
        assertEquals(listOf("..", "Alpha"), dialog.rows())
        assertTrue(dialog.ok().isEnabled)

        dialog.tapRow("..")
        waitFor(dialog, "Storage devices")
        assertEquals(listOf("Storage", "SD card", "Drive A"), dialog.rows())
        assertTrue(picker.browser!!.atVolumes)
        assertFalse("OK is off on the volume list", dialog.ok().isEnabled)
        assertFalse("New is off on the volume list", dialog.new().isEnabled)
        assertEquals(View.VISIBLE, dialog.home().visibility)
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.picker_empty)!!.visibility)

        dialog.tapRow("Drive A")
        waitFor(dialog, "Drive A")
        assertEquals("the parent row at a drive's root leads back to the list", listOf("..", "Scans"), dialog.rows())
        assertTrue(dialog.ok().isEnabled)
        assertTrue(dialog.new().isEnabled)
        dialog.pressBack()
        waitFor(dialog, "Storage devices")
        dialog.tapRow("Storage")
        waitFor(dialog, "Storage")
        dialog.pressBack()
        waitFor(dialog, "Storage devices")
        assertTrue(dialog.isShowing)
        dialog.pressBack()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("back on the volume list closes the picker", dialog.isShowing)
        assertNull(picked)
    }

    /** Tells the app that a volume was mounted or pulled out, as the system does. */
    private fun volumesChange() {
        context.sendBroadcast(Intent(Intent.ACTION_MEDIA_MOUNTED, Uri.parse("file:///storage/1A2B-3C4D")))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun aDrivePluggedInOrOutShowsInTheFirstList() {
        val a = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB)
        val b = drive("5E6F-7A8B", "Drive B", StorageRoot.Kind.USB)
        Library(context).toggleFavorite(File(root, "Alpha").apply { mkdirs() })
        val device = StorageRoots.list(context)
        var mounted = device + a
        var listed = 0
        var picked: String? = null
        val activity = activity()
        FolderPicker(activity, activity.lifecycleScope, listRoots = { listed++; mounted }) { picked = it }.show()
        val dialog = dialogAfter("the picker", null)
        assertEquals(listOf("Alpha", "Device", "Drive A", "Other folder…"), dialog.items())

        mounted = device
        volumesChange()
        idleUntil("the drive gone") { dialog.items() == listOf("Alpha", "Device", "Other folder…") }
        mounted = device + b
        volumesChange()
        idleUntil("the other drive there") { dialog.items() == listOf("Alpha", "Device", "Drive B", "Other folder…") }
        assertTrue(dialog.isShowing)

        dialog.listView.performItemClick(null, 2, 2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a row picks what it says", b.path, picked)
        assertFalse(dialog.isShowing)
        val before = listed
        volumesChange()
        assertEquals("closed, it no longer listens", before, listed)
    }

    @Test
    fun aDrivePluggedInOrOutShowsInTheOpenPicker() {
        File(root, "Alpha").mkdirs()
        val usb = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB, "Scans")
        val device = StorageRoots.list(context)
        var mounted = device
        var listed = 0
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { listed++; mounted }) {}
        picker.browseFrom(root.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage")
        assertEquals(listOf("Alpha"), dialog.rows())

        mounted = device + usb
        volumesChange()
        assertEquals("the parent row comes with the drive", listOf("..", "Alpha"), dialog.rows())
        dialog.tapRow("..")
        assertEquals(listOf("Storage", "Drive A"), dialog.rows())
        mounted = device
        volumesChange()
        assertEquals("the open volume list drops it", listOf("Storage"), dialog.rows())
        mounted = device + usb
        volumesChange()
        assertEquals(listOf("Storage", "Drive A"), dialog.rows())

        dialog.tapRow("Storage")
        waitFor(dialog, "Storage")
        mounted = device
        volumesChange()
        assertEquals("the parent row goes with the drive", listOf("Alpha"), dialog.rows())
        assertEquals("nothing shown was on it", 0, ShadowToast.shownToastCount())
        dialog.pressBack()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("back closes the picker again", dialog.isShowing)
        val before = listed
        volumesChange()
        assertEquals("closed, it no longer listens", before, listed)
    }

    @Test
    fun aDrivePulledOutWhileItsFolderShowsLeadsToStorage() {
        File(root, "Alpha").mkdirs()
        val usb = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB, "Scans")
        val device = StorageRoots.list(context)
        var mounted = device + usb
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { mounted }) {}
        picker.browseFrom(usb.path + "/Scans")
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Drive A", "Scans")
        dialog.new().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(picker.browser!!.newFolderDialog!!.isShowing)

        // Unmounted, its folder may still answer for a moment.
        mounted = device
        volumesChange()
        waitFor(dialog, "Storage")
        assertEquals("Drive A was removed", ShadowToast.getTextOfLatestToast())
        assertFalse("no folder is made on it", picker.browser!!.newFolderDialog!!.isShowing)
        assertEquals(listOf("Alpha"), dialog.rows())
        assertTrue(dialog.isShowing)
    }

    /** The drive is served as a share, whose listing can be held. */
    @Test
    fun aDrivePulledOutWhileItsFolderIsReadLeadsToStorage() {
        File(root, "Alpha").mkdirs()
        val (fake, share) = share()
        val usb = StorageRoot(share.path, "Drive A", StorageRoot.Kind.USB)
        val device = StorageRoots.list(context).filter { it.kind == StorageRoot.Kind.DEVICE }
        var mounted = device + usb
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { mounted }) {}
        picker.browseFrom(root.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage")
        dialog.tapRow("..")
        waitFor(dialog, "Storage devices")

        val gate = CountDownLatch(1)
        fake.slow = gate
        try {
            dialog.tapRow("Drive A")
            awaitUntil("the drive asked for its folders") { fake.held.get() == 1 }
            val read = picker.browser!!.reading!!
            mounted = device
            volumesChange()
            assertTrue("its read is dropped", read.isCancelled)
            waitFor(dialog, "Storage")
            assertEquals("Drive A was removed", ShadowToast.getTextOfLatestToast())
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals(listOf("Alpha"), dialog.rows())
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun theVolumeListLeavesSharesOutAndOkPicksAVolume() {
        val (_, share) = share()
        val usb = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB)
        val roots = StorageRoots.ordered(StorageRoots.list(context) + usb)
        val activity = activity()
        var picked: String? = null
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { roots }) { picked = it }
        picker.browseFrom(share.path)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A")
        assertEquals("no parent row at a share's root", listOf("Series"), dialog.rows())

        dialog.home().performClick()
        waitFor(dialog, "Storage")
        dialog.tapRow("..")
        waitFor(dialog, "Storage devices")
        assertEquals(listOf("Storage", "Drive A"), dialog.rows())
        dialog.tapRow("Drive A")
        waitFor(dialog, "Drive A")
        dialog.ok().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(usb.path, picked)
    }

    @Test
    fun newMakesAFolderInTheFolderShownAndMovesIntoIt() {
        val activity = activity()
        var picked: String? = null
        val picker = FolderPicker(activity, activity.lifecycleScope) { picked = it }
        picker.show()
        val first = dialogAfter("the picker", null)
        first.listView.performItemClick(null, 1, 1)
        val dialog = dialogAfter("the device's folders", first)
        waitFor(dialog, "Storage")
        assertEquals("New", dialog.new().text.toString())
        assertEquals("no warning outside a root's Location", color(dialog.new(), androidx.appcompat.R.attr.colorPrimary), dialog.new().currentTextColor)

        assertEquals("Emanata", dialog.makeFolder(picker, null))
        waitFor(dialog, "Storage", "Emanata")
        assertTrue(File(root, "Emanata").isDirectory)

        assertEquals("only a root offers a name", "", dialog.makeFolder(picker, "Vol 2"))
        waitFor(dialog, "Storage", "Emanata", "Vol 2")
        dialog.tapRow("..")
        waitFor(dialog, "Storage", "Emanata")

        ShadowToast.reset()
        dialog.makeFolder(picker, "Vol 2")
        idleUntil("the taken note") { ShadowToast.getTextOfLatestToast() == "That name is already taken" }
        assertEquals(listOf("Storage", "Emanata"), dialog.crumbs())
        dialog.makeFolder(picker, "a/b")
        assertEquals("That name isn't allowed", ShadowToast.getTextOfLatestToast())
        assertFalse(File(root, "Emanata/a").exists())

        dialog.tapRow("Vol 2")
        waitFor(dialog, "Storage", "Emanata", "Vol 2")
        dialog.ok().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(File(root, "Emanata/Vol 2").absolutePath, picked)
    }

    @Test
    fun newOnAShareMakesTheFolderThereOrSaysItFailed() {
        val (fake, share) = share()
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope, forLocation = true) {}
        picker.browseFrom(share.path)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A")
        assertEquals("a share's root is no volume root", color(dialog.new(), androidx.appcompat.R.attr.colorPrimary), dialog.new().currentTextColor)
        dialog.tapRow("Series")
        waitFor(dialog, "Share A", "Series")

        dialog.makeFolder(picker, "Fresh")
        waitFor(dialog, "Share A", "Series", "Fresh")
        assertTrue(File(tmp.root, "share/Series/Fresh").isDirectory)

        fake.readOnly = true
        ShadowToast.reset()
        dialog.makeFolder(picker, "Other")
        idleUntil("the failure note") { ShadowToast.getTextOfLatestToast() == "Not allowed there" }
        assertEquals(listOf("Share A", "Series", "Fresh"), dialog.crumbs())

        fake.refuses[Change.MKDIR] = ChangeRefused.Why.READ_ONLY
        dialog.makeFolder(picker, "Other")
        idleUntil("the read-only note") { ShadowToast.getTextOfLatestToast() == "The share is read-only" }
    }

    @Test
    fun newMakesItsFolderThoughThePickerClosesAtOnce() {
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(root.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage")
        withIoBusy {
            dialog.makeFolder(picker, "Fresh")
            picker.browser!!.close()
        }
        idleUntil("the folder made") { File(root, "Fresh").isDirectory }
    }

    @Test
    fun newInAReadOnlyLocationSaysSo() {
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(root.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage")
        DeviceSpace.canWrite = { false }
        ShadowToast.reset()
        // Too long for any file system, so making it fails.
        val name = "b".repeat(300)
        dialog.makeFolder(picker, name)
        idleUntil("the read-only note") { ShadowToast.getTextOfLatestToast() == "$name is in a read-only location" }
        assertEquals(listOf("Storage"), dialog.crumbs())
    }

    @Test
    fun newWarnsAtAVolumeRootWhenPickingALibrarysLocation() {
        File(root, "a").mkdirs()
        val usb = drive("1A2B-3C4D", "Drive A", StorageRoot.Kind.USB, "b")
        val roots = StorageRoots.ordered(StorageRoots.list(context) + usb)
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope, forLocation = true, listRoots = { roots }) {}
        picker.browseFrom(usb.path)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Drive A")
        val warn = color(dialog.new(), com.google.android.material.R.attr.colorTertiary)
        val plain = color(dialog.new(), androidx.appcompat.R.attr.colorPrimary)
        assertEquals(warn, dialog.new().currentTextColor)
        assertEquals("Emanata", dialog.makeFolder(picker, ""))
        dialog.tapRow("b")
        waitFor(dialog, "Drive A", "b")
        assertEquals(plain, dialog.new().currentTextColor)
        dialog.home().performClick()
        waitFor(dialog, "Storage")
        assertEquals(warn, dialog.new().currentTextColor)
    }

    @Test
    fun suggestsFoldersNamedLikeComicsOrHoldingBooksOneLevelDown() {
        val top = File(root, "top")
        File(top, "My Comics").mkdirs()
        File(top, "Stuff").mkdirs()
        File(top, "Stuff/a.cbz").createNewFile()
        File(top, "Deep/x").mkdirs()
        File(top, "Deep/x/b.CBR").createNewFile()
        File(top, "Deeper/x/y").mkdirs()
        File(top, "Deeper/x/y/c.cbz").createNewFile()
        File(top, "Plain").mkdirs()
        File(top, "Plain/d.pdf").createNewFile()
        File(top, "Hidden/.x").mkdirs()
        File(top, "Hidden/.x/e.cbz").createNewFile()
        File(top, "Odd/f.cbz").mkdirs()
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(top.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "top")
        idleUntil("the search over") { picker.browser!!.suggesting?.isCompleted == true }
        assertEquals(listOf("Deep", "My Comics", "Stuff"), dialog.suggestedRows())

        val list = dialog.list()
        val nameAt = { name: String -> list.adapter.getView(dialog.rows().indexOf(name), null, list).findViewById<TextView>(R.id.picker_row_name) }
        val primary = color(list, androidx.appcompat.R.attr.colorPrimary)
        assertEquals(primary, nameAt("Stuff").currentTextColor)
        assertFalse(primary == nameAt("Plain").currentTextColor)
    }

    /** The picker at a folder of 40, used by touch and scrolled to its end, where "top/Z" is [fill]ed. */
    private fun scrolledPicker(fill: (File) -> Unit): Pair<FolderPicker, AlertDialog> {
        val top = File(root, "top")
        repeat(40) { File(top, "Plain $it").mkdirs() }
        fill(File(top, "Z"))
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(top.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "top")
        idleUntil("the search over") { picker.browser!!.suggesting?.isCompleted == true }
        val list = dialog.list()
        assertTrue("a list touched keeps its place by its first row, not a selected one", list.isInTouchMode)
        list.setSelection(list.count - 1)
        idleUntil("the list at its end") { !list.isLayoutRequested && list.lastVisiblePosition == list.count - 1 }
        assertTrue("${list.firstVisiblePosition}", list.firstVisiblePosition > 0)
        return picker to dialog
    }

    private fun assertAtTop(list: ListView) {
        assertEquals(0, list.firstVisiblePosition)
        assertEquals(list.paddingTop, list.getChildAt(0).top)
    }

    @Test
    fun aFolderEnteredFromAScrolledListOpensAtItsTopWithNamesSuggestedAtOnce() {
        val (_, dialog) = scrolledPicker { z -> repeat(40) { File(z, "Comics $it").mkdirs() } }
        dialog.tapRow("Z")
        waitFor(dialog, "Storage", "top", "Z")
        idleUntil("the list laid out") { !dialog.list().isLayoutRequested }
        assertAtTop(dialog.list())
        assertEquals(40, dialog.suggestedRows().size)
    }

    @Test
    fun goingBackUpShowsTheListWhereItWasLeft() {
        val (_, dialog) = scrolledPicker { z -> File(z, "Deep/Deeper").mkdirs() }
        val list = dialog.list()
        fun place() = list.firstVisiblePosition to list.getChildAt(0).top
        val at = place()
        val ways = listOf<() -> Unit>({ dialog.tapRow("..") }, { dialog.pressBack() }, { dialog.tapCrumb("top") })
        for ((i, up) in ways.withIndex()) {
            dialog.tapRow("Z")
            waitFor(dialog, "Storage", "top", "Z")
            if (i == 2) {
                dialog.tapRow("Deep")
                waitFor(dialog, "Storage", "top", "Z", "Deep")
            }
            idleUntil("the list laid out") { !list.isLayoutRequested }
            assertAtTop(list)
            up()
            waitFor(dialog, "Storage", "top")
            idleUntil("the list laid out") { !list.isLayoutRequested }
            assertEquals("way $i", at, place())
        }
    }

    @Test
    fun aFolderMarkedBeforeItsListIsLaidOutOpensAtItsTop() {
        val (picker, dialog) = scrolledPicker { z ->
            repeat(40) {
                File(z, "Set $it").mkdirs()
                File(z, "Set $it/a.cbz").createNewFile()
            }
        }
        val list = dialog.list()
        // Frames only as the clock moves: every mark comes before the new list's first layout.
        ShadowChoreographer.setPaused(true)
        try {
            dialog.tapRow("Z")
            waitFor(dialog, "Storage", "top", "Z")
            idleUntil("the search over") { picker.browser!!.suggesting?.isCompleted == true }
            assertTrue("no layout yet", list.isLayoutRequested)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            assertFalse(list.isLayoutRequested)
            assertAtTop(list)
        } finally {
            ShadowChoreographer.setPaused(false)
        }
        assertEquals(40, dialog.suggestedRows().size)
        // Laid out, a later change leaves the list where the reader scrolled it.
        list.setSelection(20)
        idleUntil("the list scrolled") { !list.isLayoutRequested && list.firstVisiblePosition > 0 }
        val at = list.firstVisiblePosition
        (list.adapter as FolderBrowser.RowAdapter).notifyDataSetChanged()
        idleUntil("the list laid out again") { !list.isLayoutRequested }
        assertEquals(at, list.firstVisiblePosition)
    }

    @Test
    fun theSearchLooksAtEveryFolderBeforeGoingDeeper() {
        val top = File(root, "top")
        File(top, "A/x").mkdirs()
        File(top, "A/x/a.cbz").createNewFile()
        File(top, "B").mkdirs()
        File(top, "B/b.cbz").createNewFile()
        File(top, "C").mkdirs()
        File(top, "C/c.cbz").createNewFile()
        ComicFolders.maxListings = 3
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(top.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "top")
        idleUntil("the search over") { picker.browser!!.suggesting?.isCompleted == true }
        assertEquals("three listings: A, B and C, none below A", listOf("B", "C"), dialog.suggestedRows())
    }

    @Test
    fun aShareIsNotSearched() {
        val (fake, share) = share()
        File(tmp.root, "share/Comics").mkdirs()
        File(tmp.root, "share/Series/a.cbz").createNewFile()
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(share.path)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Share A")
        val listed = fake.lists
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Comics", "Series"), dialog.rows())
        assertEquals(emptyList<String>(), dialog.suggestedRows())
        assertNull(picker.browser!!.suggesting)
        assertEquals(listed, fake.lists)
    }

    @Test
    fun aMoveOrClosingDropsTheSearch() {
        val top = File(root, "top")
        File(top, "A").mkdirs()
        File(top, "A/a.cbz").createNewFile()
        // A book in top itself, so the search from Storage stops at top and never lists A.
        File(top, "z.cbz").createNewFile()
        val gate = CountDownLatch(1)
        val held = AtomicInteger()
        ComicFolders.beforeLook = { dir ->
            if (dir.parentFile == top) {
                held.incrementAndGet()
                gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            }
        }
        val activity = activity()
        val picker = FolderPicker(activity, activity.lifecycleScope) {}
        picker.browseFrom(top.absolutePath)
        val dialog = dialogAfter("the picker", null)
        waitFor(dialog, "Storage", "top")
        awaitUntil("the search at A") { held.get() == 1 }
        val search = picker.browser!!.suggesting!!
        dialog.home().performClick()
        waitFor(dialog, "Storage")
        assertTrue("a move drops the search", search.isCancelled)

        dialog.tapRow("top")
        waitFor(dialog, "Storage", "top")
        awaitUntil("the search at A again") { held.get() == 2 }
        val again = picker.browser!!.suggesting!!
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("closing drops the search", again.isCancelled)
        gate.countDown()
        idleUntil("both searches over") { search.isCompleted && again.isCompleted }
        assertEquals("nothing marked after the drop", emptyList<String>(), dialog.suggestedRows())
    }
}
