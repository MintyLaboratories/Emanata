package minty.emanata.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookRef
import minty.emanata.data.BookId
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookIds
import minty.emanata.data.Bookmark
import android.Manifest
import android.app.Application
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.Presence
import minty.emanata.data.PresenceCheck
import minty.emanata.data.ShareRemoval
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.Thumbs
import minty.emanata.net.AesGcmBox
import minty.emanata.net.DavUrl
import minty.emanata.files.BookUris
import minty.emanata.files.FileWork
import minty.emanata.files.ShareUpload
import minty.emanata.files.UploadJournal
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.ServerFailure
import minty.emanata.net.SecretBox
import minty.emanata.net.ShareSpeed
import minty.emanata.net.ShareSpeeds
import minty.emanata.net.ShareStore
import minty.emanata.net.SpeedMeter
import minty.emanata.reader.Fixtures
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.toggleFavorite
import minty.emanata.testing.whileNotStored
import minty.emanata.util.AppDispatchers
import minty.emanata.util.CacheFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.FutureTask
import javax.crypto.spec.SecretKeySpec

/** Network shares in the library: the location picker, browsing, failures and the share form. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivitySharesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var fake: FakeRemoteFs
    private lateinit var box: SecretBox

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        val device = Environment.getExternalStorageDirectory()
        File(device, "attic").mkdirs()
        Prefs(context).lastPath = File(device, "attic").absolutePath
        val dir = tmp.newFolder("share")
        File(dir, "Series").mkdirs()
        File(dir, "Series/001.cbz").writeBytes(ByteArray(10))
        File(dir, "Loose.cbz").writeBytes(ByteArray(10))
        fake = FakeRemoteFs(dir)
        box = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore.defaultBox = box
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        Remotes.connector = { fake }
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into, free space told, covers settled. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false } &&
            locations?.spaceJobs?.none { !it.isCompleted } != false &&
            (findViewById<RecyclerView>(R.id.recycler).adapter as? BookAdapter)?.coversBusy != true

    /** The screen [launch] started. */
    private lateinit var shown: ListActivity

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also {
        shown = it
        idle()
    }

    /** Runs the main looper until the screen is quiet. */
    private fun idle() = idleUntil("the library screen quiet") { shown.quiet() }

    private fun rows(recycler: RecyclerView): List<String> {
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 20000)
        return (0 until recycler.childCount).mapNotNull { i ->
            when (val title = recycler.getChildAt(i).findViewById<View>(R.id.title)) {
                is TitleView -> title.text.toString()
                is TextView -> title.text.toString()
                else -> null
            }
        }
    }

    /** Counts the notes [activity] puts up from now on, in the layout its notes go to. */
    private fun notesPutUp(activity: ListActivity): () -> Int {
        var parent: View = activity.findViewById(R.id.recycler)
        while (parent !is CoordinatorLayout && parent.id != android.R.id.content) parent = parent.parent as View
        var added = 0
        (parent as ViewGroup).setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) {
                if (child is Snackbar.SnackbarLayout) added++
            }

            override fun onChildViewRemoved(parent: View, child: View) = Unit
        })
        return { added }
    }

    private fun sheetList(): LinearLayout = ShadowDialog.getLatestDialog().findViewById(R.id.locations_list)

    private fun openSheet(activity: ListActivity) {
        activity.findViewById<CrumbBar>(R.id.pathbar).locationsButton.performClick()
        idle()
    }

    private fun row(name: String): View {
        val list = sheetList()
        return (0 until list.childCount).map { list.getChildAt(it) }
            .first { it.findViewById<TextView>(R.id.location_name).text == name }
    }

    @Test
    fun aShareIsALocationBrowsedLikeADrive() {
        val activity = launch()
        openSheet(activity)
        assertEquals(listOf("Device", "Share A"), activity.locations?.shownRoots?.map { it.name })
        // Its free space comes from the share.
        assertEquals(
            activity.getString(R.string.location_free, "3.0 GB", "8.0 GB"),
            row("Share A").findViewById<TextView>(R.id.location_detail).text.toString()
        )
        row("Share A").performClick()
        idle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        assertEquals(listOf("Share A"), bar.crumbs.map { it.label })
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())

        // Into a folder: the share's name stays the root crumb.
        activity.findViewById<RecyclerView>(R.id.recycler).let { r ->
            rows(r)
            (0 until r.childCount).map { r.getChildAt(it) }
                .first { (it.findViewById<View>(R.id.title) as? TitleView)?.text?.toString() == "Series" }
                .performClick()
        }
        idle()
        assertEquals(listOf("Share A", "Series"), bar.crumbs.map { it.label })
        assertEquals(listOf("001.cbz"), rows(activity.findViewById(R.id.recycler)))
    }

    @Test
    fun aBookBeingUploadedShowsOnlyWithHiddenFiles() {
        for (path in listOf("~Loose.cbz", "Series/~001.cbz")) fake.create(path, ByteArray(10).inputStream(), 10)
        Prefs(context).lastPath = "/net/s1"
        val recycler = launch().findViewById<RecyclerView>(R.id.recycler)
        assertEquals(listOf("Loose.cbz", "Series"), rows(recycler).sorted())
        Prefs(context).showHidden = true
        assertEquals(listOf("Loose.cbz", "Series", "~Loose.cbz"), rows(launch().findViewById(R.id.recycler)).sorted())
    }

    /** The app stopped in the middle of an upload over a book: listing its folder puts the book back and deletes the upload. */
    @Test
    fun listingAFolderPutsRightWhatAnUploadLeft() {
        val journal = ShareUpload.journalIn(context)
        val content = UploadJournal.Content(4_000, ByteArray(1024) { 7 }, ByteArray(1024) { 7 })
        fake.create("~Loose.cbz", ByteArray(2_000) { 7 }.inputStream(), 2_000)
        fake.rename("Loose.cbz", ".Loose.cbz.1.emanata-kept")
        journal.put(
            UploadJournal.Entry("e", "/net/s1/~Loose.cbz", content, System.currentTimeMillis(), "/net/s1/Loose.cbz", "/net/s1/.Loose.cbz.1.emanata-kept")
        )
        Prefs(context).showHidden = true
        Prefs(context).lastPath = "/net/s1"
        assertEquals(listOf("Loose.cbz", "Series"), rows(launch().findViewById(R.id.recycler)).sorted())
        assertEquals(listOf("Loose.cbz", "Series"), fake.list("").map { it.name }.sorted())
        assertTrue(journal.entries().isEmpty())
    }

    @Test
    fun aShareWithoutThumbnailsIsNotReadForBookIds() {
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        val activity = launch()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())
        idle()
        assertEquals(0L, fake.bytesRead)
    }

    @Test
    fun onAMeteredConnectionShareBooksAreNotReadForPageCountsAndANoteSaysSo() {
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        Prefs(context).setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.LENGTH)))
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true) }
        Metered.forget()
        val activity = launch()
        val notes = notesPutUp(activity)
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())
        // Said as the reading for page counts ends, having read nothing; the note shows once posted.
        idleUntil("the note") { activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text) != null }
        assertEquals(0L, fake.bytesRead)
        val note = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        assertEquals(activity.getString(R.string.facts_metered), note?.text?.toString())
        // Said once, though the folder was listed again once its subfolders were counted.
        assertEquals(1, notes())

        // Unmetered, the next listing reads them.
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        openSheet(activity)
        row("Device").performClick()
        idle()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertTrue(fake.bytesRead > 0)
    }

    @Test
    fun anUnreachableShareSaysSoAndRetries() {
        fake.offline = true
        val activity = launch()
        openSheet(activity)
        assertEquals(
            activity.getString(R.string.share_unreachable),
            row("Share A").findViewById<TextView>(R.id.location_detail).text.toString()
        )
        row("Share A").performClick()
        idle()
        assertEquals(activity.getString(R.string.share_unreachable_named, "Share A"), activity.findViewById<TextView>(R.id.empty_text).text)
        val retry = activity.findViewById<View>(R.id.empty_retry)
        assertEquals(View.VISIBLE, retry.visibility)
        fake.offline = false
        retry.performClick()
        idle()
        assertEquals(View.GONE, retry.visibility)
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())
    }

    @Test
    fun aShareTakesNewFoldersButIsNotSearchedForDuplicates() {
        val activity = launch()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        activity.invalidateOptionsMenu()
        idle()
        val menu = activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).menu
        assertTrue(menu.findItem(R.id.menu_new_folder).isVisible)
        assertFalse(menu.findItem(R.id.menu_dupes).isVisible)
        // Once the settings let shares be searched for duplicates, they are; the largest files never are.
        Prefs(context).similarShares = true
        activity.invalidateOptionsMenu()
        idle()
        assertTrue(menu.findItem(R.id.menu_dupes).isVisible)
        assertFalse(menu.findItem(R.id.menu_large).isVisible)
    }

    /** Taps "Add location…" and picks [kind] from what it offers. */
    private fun addLocation(kind: Int) {
        sheetList().findViewById<View>(R.id.location_add).performClick()
        idle()
        val offer = ShadowDialog.getLatestDialog() as AlertDialog
        val labels = (0 until offer.listView.adapter.count).map { offer.listView.adapter.getItem(it).toString() }
        assertEquals(listOf("Network share…", "From another app…", "Internet Archive", "OPDS catalog…"), labels)
        val at = labels.indexOf(context.getString(kind))
        offer.listView.performItemClick(null, at, at.toLong())
        idle()
    }

    @Test
    fun theFormAddsAShareAndSaysWhatIsWrongWithAPath() {
        val activity = launch()
        openSheet(activity)
        addLocation(R.string.share_add)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        // A share not added yet has no speed measured to show.
        assertEquals(View.GONE, dialog.findViewById<TextView>(R.id.share_speed_measured)!!.visibility)
        assertEquals(activity.getString(R.string.share_speed_hint_auto), dialog.findViewById<TextView>(R.id.share_speed_hint)!!.text.toString())
        dialog.findViewById<TextView>(R.id.share_name)!!.text = "Share B"
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "nas.local"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(dialog.isShowing)
        assertEquals(
            activity.getString(R.string.share_problem_no_share),
            dialog.findViewById<TextInputLayout>(R.id.share_path_layout)!!.error.toString()
        )
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "nas.local/books/more"
        dialog.findViewById<TextView>(R.id.share_user)!!.text = "user"
        dialog.findViewById<TextView>(R.id.share_password)!!.text = "pw"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the share stored") { !dialog.isShowing }
        idle()
        assertFalse(dialog.isShowing)
        val added = ShareStore(context, box).all().last()
        assertEquals("Share B", added.name)
        assertEquals("more", added.path.dir)
        assertEquals("pw", added.password)
        assertEquals(listOf("Device", "Share A", "Share B"), activity.locations?.shownRoots?.map { it.name })
    }

    @Test
    fun theFormAddsAWebDavShareAndEditsItAsOne() {
        val activity = launch()
        openSheet(activity)
        addLocation(R.string.share_add)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val pathLayout = dialog.findViewById<TextInputLayout>(R.id.share_path_layout)!!
        assertEquals(activity.getString(R.string.share_path), pathLayout.hint.toString())
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "https://nas.local/dav"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(activity.getString(R.string.share_problem_web), pathLayout.error.toString())
        dialog.findViewById<View>(R.id.share_kind_webdav)!!.performClick()
        idle()
        assertEquals(activity.getString(R.string.share_address), pathLayout.hint.toString())
        assertEquals(null, pathLayout.error)
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "http://nas.example/dav"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(activity.getString(R.string.share_problem_insecure), pathLayout.error.toString())
        // Plain http within the local network is taken, with a warning.
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "http://192.168.200.7/dav"
        idle()
        assertEquals(activity.getString(R.string.share_http_warning), pathLayout.helperText.toString())
        // With a password, that is what it warns of, asking nothing.
        dialog.findViewById<TextView>(R.id.share_password)!!.text = "pw"
        assertEquals(activity.getString(R.string.share_http_password_warning), pathLayout.helperText.toString())
        dialog.findViewById<TextView>(R.id.share_password)!!.text = ""
        assertEquals(activity.getString(R.string.share_http_warning), pathLayout.helperText.toString())
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "https://nas.local/dav/comics"
        dialog.findViewById<TextView>(R.id.share_user)!!.text = "user"
        dialog.findViewById<TextView>(R.id.share_password)!!.text = "pw"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the share stored") { !dialog.isShowing }
        idle()
        assertFalse(dialog.isShowing)
        val added = ShareStore(context, box).all().last()
        assertEquals("comics", added.name)
        assertEquals(DavUrl(true, "nas.local", 443, "dav/comics"), added.path)
        assertEquals("pw", added.password)
        assertEquals(listOf("Device", "Share A", "comics"), activity.locations?.shownRoots?.map { it.name })

        // Editing it opens on WebDAV with its address.
        openSheet(activity)
        row("comics").performLongClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).listView.performItemClick(null, 0, 0)
        idle()
        val edit = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(R.id.share_kind_webdav, edit.findViewById<MaterialButtonToggleGroup>(R.id.share_kind)!!.checkedButtonId)
        assertEquals("https://nas.local/dav/comics", edit.findViewById<TextView>(R.id.share_path)!!.text.toString())
        assertEquals(activity.getString(R.string.share_address), edit.findViewById<TextInputLayout>(R.id.share_path_layout)!!.hint.toString())
    }

    @Test
    fun aShareFolderFoundGoneGoesToItsNearestParent() {
        Prefs(context).lastPath = "/net/s1/Series/Gone/Deeper"
        val activity = launch()
        assertEquals(listOf("Share A", "Series"), activity.findViewById<CrumbBar>(R.id.pathbar).crumbs.map { it.label })
        assertEquals(listOf("001.cbz"), rows(activity.findViewById(R.id.recycler)))
        assertEquals(activity.getString(R.string.folder_gone), ShadowToast.getTextOfLatestToast())
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.empty_retry).visibility)
    }

    @Test
    fun pathsOnARemovedShareCountAsGone() {
        Prefs(context).lastPath = "/net/gone1/Series"
        val activity = launch()
        assertEquals(listOf("Device"), activity.findViewById<CrumbBar>(R.id.pathbar).crumbs.map { it.label })
        val orphan = Remotes.file("/net/gone1/Series/001.cbz", askNetwork = false)
        assertFalse(orphan.exists())
        assertFalse(orphan.isFile)
        assertFalse(Remotes.file("/net/gone1/Series", askNetwork = false).isDirectory)
    }

    @Test
    fun aKeystoreFailureKeepsTheFormOpenSayingSo() {
        val activity = launch()
        openSheet(activity)
        ShareStore.defaultBox = object : SecretBox {
            override fun seal(plain: ByteArray): ByteArray = throw java.security.GeneralSecurityException("keystore")
            override fun open(sealed: ByteArray): ByteArray = box.open(sealed)
        }
        addLocation(R.string.share_add)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "nas.local/books"
        dialog.findViewById<TextView>(R.id.share_password)!!.text = "pw"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the store's failure said") { dialog.findViewById<TextInputLayout>(R.id.share_password_layout)!!.error != null }
        assertTrue(dialog.isShowing)
        assertEquals(
            activity.getString(R.string.share_save_failed),
            dialog.findViewById<TextInputLayout>(R.id.share_password_layout)!!.error.toString()
        )
        assertEquals(listOf("Share A"), ShareStore(context, box).all().map { it.name })
    }

    @Test
    fun aShareThereIsNoRoomForKeepsTheFormOpenSayingSo() {
        val activity = launch()
        openSheet(activity)
        addLocation(R.string.share_add)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val password = dialog.findViewById<TextInputLayout>(R.id.share_password_layout)!!
        dialog.findViewById<TextView>(R.id.share_path)!!.text = "nas.local/books"
        fun saved(typed: String): String {
            password.editText!!.setText(typed)
            password.error = null
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idleUntil("the store's failure said") { password.error != null }
            return password.error.toString()
        }
        whileNotStored(context, "shares") { for (typed in listOf("", "pw")) assertEquals("Couldn't save it; check the free space", saved(typed)) }
        assertTrue(dialog.isShowing)
        assertEquals(listOf("Share A"), ShareStore(context, box).all().map { it.name })
    }

    /** Taps Remove in the menu of "Share A" in the location picker. */
    private fun tapRemove(activity: ListActivity) {
        openSheet(activity)
        row("Share A").performLongClick()
        idle()
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        val labels = (0 until menu.listView.adapter.count).map { menu.listView.adapter.getItem(it).toString() }
        val remove = labels.indexOf(activity.getString(R.string.share_remove))
        menu.listView.performItemClick(null, remove, remove.toLong())
        idle()
    }

    /** Removes "Share A" from the location picker, ticking "forget its library" when [forget]. */
    private fun removeShare(activity: ListActivity, forget: Boolean) {
        tapRemove(activity)
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        val check = confirm.findViewById<android.widget.CheckBox>(R.id.dialog_check)!!
        assertFalse("not ticked at first", check.isChecked)
        assertEquals(activity.getString(R.string.share_remove_library), check.text.toString())
        check.isChecked = forget
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        // Removed off the main thread, then the picker shows the locations left.
        idleUntil("the share removed") { activity.locations?.shownRoots?.none { it.name == "Share A" } == true }
        idle()
    }

    /** A book on the share, as the library keeps it. */
    private val loose = BookRef(BookId(0x100), "/net/s1/Loose.cbz")

    private fun fillLibrary(): Library = Library(context).apply {
        toggleFavoriteFolder("/net/s1/Series")
        addHistory(minty.emanata.data.HistoryItem(loose.path, "Loose.cbz", 2, 10, 1000, loose.id))
        addBookmark(minty.emanata.data.Bookmark(loose.path, "Loose.cbz", 3, "", 1000, loose.id))
        toggleFavoriteFolder("/books/attic")
    }

    @Test
    fun aLongPressEditsOrRemovesAShare() {
        val prefs = Prefs(context)
        prefs.setLocationStart("/net/s1", "/net/s1/Series")
        val library = fillLibrary()
        val activity = launch()
        removeShare(activity, forget = false)
        assertEquals(emptyList<String>(), ShareStore(context, box).all().map { it.name })
        assertEquals(listOf("Device"), activity.locations?.shownRoots?.map { it.name })
        assertEquals("its Location goes with it", "/net/s1", prefs.locationStart("/net/s1"))
        assertEquals("its library stays unless asked", 2, library.favorites().size)
        assertEquals(1, library.history().size)
        assertEquals(1, library.bookmarks().size)
    }

    @Test
    fun aRemovedShareTakesItsThumbnailsAndLinksAlongUnasked() {
        val thumbs = Thumbs.dirIn(context.cacheDir).apply { mkdirs() }
        val (gone, stays) = listOf("/net/s1/Series|0|1|true", "/books/attic|0|1|true").map { File(thumbs, CacheFiles.nameOf(it, "k", ends = '|') + ".webp") }
        for (f in listOf(gone, stays)) f.writeBytes(ByteArray(10))
        val link = BookUris.of(context, loose.path)
        val activity = launch()
        removeShare(activity, forget = false)
        idleUntil("its thumbnails gone") { !gone.exists() }
        assertTrue(stays.exists())
        assertEquals(null, BookUris.pathOf(context, link))
    }

    @Test
    fun aShareAFileOperationUsesIsNotRemoved() {
        val go = java.util.concurrent.Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "Loose.cbz", paths = listOf(loose.path)) {
            go.acquire()
            FileWork.Outcome.Done(null)
        }
        try {
            val library = fillLibrary()
            tapRemove(launch())
            assertEquals(context.getString(R.string.share_remove_in_use, "Share A"), ShadowToast.getTextOfLatestToast())
            assertEquals("nothing asked", null, ShadowDialog.getLatestDialog().findViewById<View>(R.id.dialog_check))
            // Started while the question was open.
            assertFalse(ShareRemoval.remove(context, "s1"))
            assertEquals(listOf("Share A"), ShareStore(context, box).all().map { it.name })
            assertEquals(1, library.history().size)
        } finally {
            go.release()
            FileWork.reset()
        }
        assertTrue(ShareRemoval.remove(context, "s1"))
    }

    @Test
    fun removingAShareCanForgetItsFavoritesHistoryAndBookmarks() {
        val library = fillLibrary()
        library.setRead(loose, true)
        val activity = launch()
        removeShare(activity, forget = true)
        idleUntil("its lists forgotten") { !AskedWrites.busy }
        assertEquals(listOf("/books/attic"), library.favorites())
        assertEquals(0, library.history().size)
        assertEquals(0, library.bookmarks().size)
        assertTrue("read marks are not named, so they stay", library.isRead(loose.id))
    }

    @Test
    fun aShareWhoseRemovalCannotBeStoredStays() {
        val library = fillLibrary()
        val activity = launch()
        tapRemove(activity)
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        confirm.findViewById<android.widget.CheckBox>(R.id.dialog_check)!!.isChecked = true
        ShadowToast.reset()
        whileNotStored(context, "shares") {
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() != null }
        }
        idle()
        assertEquals(context.getString(R.string.file_not_done), ShadowToast.getTextOfLatestToast())
        assertEquals(listOf("Share A"), ShareStore(context, box).all().map { it.name })
        assertEquals(2, library.favorites().size)
        assertEquals(1, library.history().size)
    }

    @Test
    fun aStarStillOnItsWayAsItsShareIsRemovedIsForgottenToo() {
        val library = fillLibrary()
        val activity = launch()
        val hold = CompletableDeferred<Unit>()
        CoroutineScope(AppDispatchers.main).launch {
            AskedWrites.make(AskedWrites.Kind.FAVORITES.at(listOf(loose.path)), read = { hold.await() }) { library.setFavorite(loose, true) }
        }
        try {
            removeShare(activity, forget = true)
        } finally {
            hold.complete(Unit)
        }
        idleUntil("the star made") { !AskedWrites.busy }
        idle()
        assertEquals(listOf("/books/attic"), library.favorites())
        assertEquals(0, library.history().size)
    }

    @Test
    fun freeSpaceShowsAsKeptAndIsAskedAgainOnlyWhenOld() {
        val activity = launch()
        openSheet(activity)
        val asked = fake.attempts
        val free = activity.getString(R.string.location_free, "3.0 GB", "8.0 GB")
        assertEquals(free, row("Share A").findViewById<TextView>(R.id.location_detail).text.toString())
        ShadowDialog.getLatestDialog().dismiss()
        idle()
        fake.offline = true
        openSheet(activity)
        assertEquals("shown as kept, without asking", free, row("Share A").findViewById<TextView>(R.id.location_detail).text.toString())
        assertEquals(asked, fake.attempts)
    }

    @Test
    fun aShareKnownToFailIsNotShownWithTheFreeSpaceItHad() {
        val activity = launch()
        fun detail(): String {
            openSheet(activity)
            return row("Share A").findViewById<TextView>(R.id.location_detail).text.toString().also {
                ShadowDialog.getLatestDialog().dismiss()
                idle()
            }
        }
        val free = activity.getString(R.string.location_free, "3.0 GB", "8.0 GB")
        assertEquals(free, detail())
        var later = 0L
        Remotes.clock = { System.nanoTime() / 1_000_000 + later }
        for ((reason, text) in listOf(null to R.string.share_unreachable, RemoteException.Reason.NO_ENCRYPTION to R.string.share_no_encryption)) {
            fake.offline = reason == null
            fake.refuse = reason
            openSheet(activity)
            row("Share A").performClick()
            idle()
            assertEquals(activity.getString(text), detail())
            // Also once it would be asked again.
            later += Remotes.QUIET_MS
            assertEquals(activity.getString(text), detail())
        }
        fake.refuse = null
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(free, detail())
    }

    @Test
    fun theFormClearsAPasswordAndTurnsThumbnailsOff() {
        val activity = launch()
        openSheet(activity)
        row("Share A").performLongClick()
        idle()
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        menu.listView.performItemClick(null, 0, 0)
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val clear = dialog.findViewById<View>(R.id.share_password_clear)!!
        assertEquals(View.VISIBLE, clear.visibility)
        clear.performClick()
        assertEquals(View.GONE, clear.visibility)
        assertEquals(
            activity.getString(R.string.share_password_cleared),
            dialog.findViewById<TextInputLayout>(R.id.share_password_layout)!!.helperText.toString()
        )
        dialog.findViewById<android.widget.CompoundButton>(R.id.share_thumbnails)!!.isChecked = false
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the share stored") { !dialog.isShowing }
        idle()
        val saved = ShareStore(context, box).all().single()
        assertEquals("", saved.password)
        assertFalse(saved.passwordLost)
        assertFalse(saved.thumbnails)
        assertFalse(Remotes.thumbnails("/net/s1/Loose.cbz"))
    }

    /** The form editing "Share A". */
    private fun editForm(activity: ListActivity): AlertDialog {
        openSheet(activity)
        row("Share A").performLongClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).listView.performItemClick(null, 0, 0)
        idle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test
    fun aPasswordSavedForPlainHttpIsWarnedOfUntilCleared() {
        ShareStore(context).put(FakeRemoteFs.share().copy(path = DavUrl(false, "nas.local", 80, "dav")))
        val activity = launch()
        val dialog = editForm(activity)
        val pathLayout = dialog.findViewById<TextInputLayout>(R.id.share_path_layout)!!
        assertEquals(activity.getString(R.string.share_http_password_warning), pathLayout.helperText.toString())
        dialog.findViewById<View>(R.id.share_password_clear)!!.performClick()
        assertEquals(activity.getString(R.string.share_http_warning), pathLayout.helperText.toString())
        dialog.dismiss()
        idle()
    }

    @Test
    fun theFormOffersAlwaysEncryptOverSmbWithAUser() {
        val activity = launch()
        val dialog = editForm(activity)
        val encrypt = dialog.findViewById<android.widget.CompoundButton>(R.id.share_encrypt)!!
        val hint = dialog.findViewById<View>(R.id.share_encrypt_hint)!!
        assertEquals(listOf(View.VISIBLE, View.VISIBLE), listOf(encrypt.visibility, hint.visibility))
        assertFalse("off at first", encrypt.isChecked)
        dialog.findViewById<View>(R.id.share_kind_webdav)!!.performClick()
        assertEquals(listOf(View.GONE, View.GONE), listOf(encrypt.visibility, hint.visibility))
        dialog.findViewById<View>(R.id.share_kind_smb)!!.performClick()
        assertEquals(View.VISIBLE, encrypt.visibility)
        encrypt.isChecked = true
        dialog.findViewById<TextView>(R.id.share_user)!!.text = ""
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(activity.getString(R.string.share_problem_encrypt_user), dialog.findViewById<TextInputLayout>(R.id.share_user_layout)!!.error.toString())
        dialog.findViewById<TextView>(R.id.share_user)!!.text = "user"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the share stored") { !dialog.isShowing }
        idle()
        assertTrue(ShareStore(context, box).all().single().encrypt)
        assertTrue(editForm(activity).findViewById<android.widget.CompoundButton>(R.id.share_encrypt)!!.isChecked)
    }

    @Test
    fun theFormShowsTheMeasuredSpeedAndStoresAChoice() {
        var now = 0L
        ShareSpeeds.clock = { now }
        try {
            // Reads at 1.5 MB/s: Auto counts the share slow.
            repeat(SpeedMeter.MIN_SAMPLES) {
                val meter = ShareSpeeds.meter("s1")
                meter.bulkStarted()
                now += 1_000
                meter.bulkEnded(1_500_000)
            }
            val estimate = ShareSpeeds.estimate("s1")!!
            assertTrue(ShareSpeeds.slow("s1"))
            val activity = launch()
            openSheet(activity)
            row("Share A").performLongClick()
            idle()
            (ShadowDialog.getLatestDialog() as AlertDialog).listView.performItemClick(null, 0, 0)
            idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val measured = dialog.findViewById<TextView>(R.id.share_speed_measured)!!
            val shown = measured.text.toString()
            assertEquals(View.VISIBLE, measured.visibility)
            assertEquals(ShareDialog.measuredText(activity, estimate), shown)
            assertEquals(activity.getString(R.string.share_speed_measured_slow, activity.getString(R.string.share_speed_rate, "1.5 MB")), shown)
            assertEquals(R.id.share_speed_auto, dialog.findViewById<MaterialButtonToggleGroup>(R.id.share_speed)!!.checkedButtonId)
            val hint = dialog.findViewById<TextView>(R.id.share_speed_hint)!!
            assertEquals(activity.getString(R.string.share_speed_hint_auto), hint.text.toString())
            dialog.findViewById<MaterialButtonToggleGroup>(R.id.share_speed)!!.check(R.id.share_speed_slow)
            assertEquals(activity.getString(R.string.share_speed_hint_slow), hint.text.toString())
            dialog.findViewById<MaterialButtonToggleGroup>(R.id.share_speed)!!.check(R.id.share_speed_fast)
            assertEquals(activity.getString(R.string.share_speed_hint_fast), hint.text.toString())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idleUntil("the share stored") { !dialog.isShowing }
            idle()
            assertEquals(ShareSpeed.FAST, ShareStore(context, box).all().single().speed)
            assertFalse(ShareSpeeds.slow("s1"))
            assertEquals("what it measured stays", estimate, ShareSpeeds.estimate("s1"))
            assertEquals(activity.getString(R.string.share_speed_unmeasured), ShareDialog.measuredText(activity, null))
        } finally {
            ShareSpeeds.clock = { System.nanoTime() / 1_000_000 }
        }
    }

    @Test
    fun favoritesAndHistoryOnAShareShowWithoutTheNetwork() {
        val library = Library(context)
        library.toggleFavoriteFolder("/net/s1/Series")
        library.addHistory(minty.emanata.data.HistoryItem(loose.path, "Loose.cbz", 2, 10, 1000, loose.id))
        fake.offline = true
        Prefs(context).startupTab = Prefs.TAB_HISTORY
        val activity = launch()
        assertEquals(listOf("Loose.cbz"), rows(activity.findViewById(R.id.recycler)))
        assertEquals(0, fake.stats + fake.lists)
        assertNotNull(activity)
    }

    /** Listed before the share is asked, its books have no size yet: its answer brings it, and the order. */
    @Test
    fun historyOnAShareIsSortedBySizeOnceTheShareToldIt() {
        val library = Library(context)
        for ((i, book) in listOf("A small" to 10, "B large" to 1_000).withIndex()) {
            File(tmp.root, "share/Series/${book.first}.cbz").writeBytes(ByteArray(book.second))
            library.addHistory(minty.emanata.data.HistoryItem("/net/s1/Series/${book.first}.cbz", "${book.first}.cbz", 2, 10, 1000L + i, BookId(70L + i)))
        }
        Prefs(context).startupTab = Prefs.TAB_HISTORY
        Prefs(context).setSort(Prefs.TAB_HISTORY, TabSort(SortLevel(SortKey.SIZE)))
        val activity = launch()
        val entries = (activity.findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries()
        assertEquals(listOf("B large.cbz" to 1_000L, "A small.cbz" to 10L), entries.map { it.name to it.size })
    }

    /** As after a restart, the folder's listing kept on disk says the books are there, not how large they are. */
    @Test
    fun booksOfAShareFolderListedInAnEarlierRunAreSortedBySizeToo() {
        val library = Library(context)
        for ((i, book) in listOf("A small" to 10, "B large" to 1_000).withIndex()) {
            val (name, size) = book
            File(tmp.root, "share/Series/$name.cbz").writeBytes(ByteArray(size))
            val ref = BookRef(BookId(70L + i), "/net/s1/Series/$name.cbz")
            library.addHistory(HistoryItem(ref.path, "$name.cbz", 2, 10, 1000L + i, ref.id))
            library.addBookmark(Bookmark(ref.path, "$name.cbz", 1, "", 1000L + i, ref.id))
            library.toggleFavorite(ref)
        }
        AppDispatchers.io.asExecutor().let { io -> FutureTask { Remotes.list("/net/s1/Series") }.also(io::execute).get() }
        for (tab in listOf(Prefs.TAB_HISTORY, Prefs.TAB_FAVORITES, Prefs.TAB_BOOKMARKS)) {
            Remotes.init(context)
            assertEquals(setOf("001.cbz", "A small.cbz", "B large.cbz"), Remotes.cachedNames("/net/s1/Series"))
            assertNull(Remotes.cachedStat("/net/s1/Series/B large.cbz"))
            Prefs(context).startupTab = tab
            Prefs(context).setSort(tab, TabSort(SortLevel(SortKey.SIZE)))
            val entries = (launch().findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries()
            assertEquals("tab $tab", listOf("B large.cbz" to 1_000L, "A small.cbz" to 10L), entries.map { it.file.name to it.size })
        }
    }

    @Test
    fun aLostPasswordIsAskedForWithoutReplacingAFormBeingFilled() {
        ShareStore(context, box).remove("s1")
        ShareStore(context, box).put(FakeRemoteFs.share().copy(password = "", passwordLost = true))
        val activity = launch()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        val asked = ShareDialog.find(activity)
        assertNotNull("asked for", asked)
        asked!!.dismiss()
        idle()

        ShareDialog.show(activity, null)
        idle()
        val typing = ShareDialog.find(activity)!!
        (typing.dialog as AlertDialog).findViewById<TextView>(R.id.share_name)!!.text = "Half typed"
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertTrue("the form being filled stays", typing === ShareDialog.find(activity))
        assertEquals("Half typed", (typing.dialog as AlertDialog).findViewById<TextView>(R.id.share_name)!!.text.toString())
    }

    @Test
    fun aFolderRefusedIsListedOnceItsShareIsPutRight() {
        ShareStore(context, box).remove("s1")
        ShareStore(context, box).put(FakeRemoteFs.share().copy(password = "", passwordLost = true))
        fake.refuse = RemoteException.Reason.DENIED
        val activity = launch()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.empty_retry).visibility)
        val form = ShareDialog.find(activity)!!.dialog as AlertDialog
        form.findViewById<TextView>(R.id.share_password)!!.text = "secret"
        fake.refuse = null
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the form closed") { !form.isShowing }
        idle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.empty_view).visibility)
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())
    }

    @Test
    fun aBookInHistoryIsReachableOnceItsShareIsPutRight() {
        Library(context).addHistory(HistoryItem("/net/s1/Loose.cbz", "Loose.cbz", 2, 10, 1000, BookId(0xf1)))
        Prefs(context).startupTab = Prefs.TAB_HISTORY
        PresenceCheck.Memo.shared.clear()
        fake.offline = true
        val activity = launch()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        fun offline(): Int {
            assertEquals(listOf("Loose.cbz"), rows(recycler))
            return recycler.getChildAt(0).findViewById<View>(R.id.offline).visibility
        }
        assertEquals(View.VISIBLE, offline())
        fake.offline = false
        ShareStore(context).put(FakeRemoteFs.share().copy(password = "another"))
        activity.onSharesChanged()
        idle()
        assertEquals(View.GONE, offline())
    }

    /** The subtitle of the row titled [name]. */
    private fun subtitleOf(recycler: RecyclerView, name: String): String {
        rows(recycler)
        return (0 until recycler.childCount).map { recycler.getChildAt(it) }
            .first { (it.findViewById<View>(R.id.title) as? TitleView)?.text?.toString() == name }
            .findViewById<TextView>(R.id.subtitle).text.toString()
    }

    @Test
    fun aShareFolderShowsItsSubfoldersCountedThenAsKeptWhileUnreachable() {
        // Covers would list folders too.
        Prefs(context).thumbnails = false
        val activity = launch()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        assertEquals(listOf("Loose.cbz", "Series"), rows(recycler).sorted())
        // Counted from a listing of its own, made after the folder shows; one is singular.
        assertEquals("1 item", subtitleOf(recycler, "Series"))
        val lists = fake.lists

        // Back on the device, then the share again: shown as kept, the unchanged subfolder not listed again.
        openSheet(activity)
        row("Device").performClick()
        idle()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(listOf("Loose.cbz", "Series"), rows(recycler).sorted())
        assertEquals(lists + 1, fake.lists)

        // Unreachable: what was kept stays shown.
        fake.offline = true
        openSheet(activity)
        row("Device").performClick()
        idle()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        assertEquals(listOf("Loose.cbz", "Series"), rows(recycler).sorted())
        assertEquals(activity.resources.getQuantityString(R.plurals.books_count, 1, 1), subtitleOf(recycler, "Series"))
        // Saying so, with Retry.
        val note = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
        assertEquals(activity.getString(R.string.share_unreachable_named, "Share A"), note?.text?.toString())
        fake.offline = false
        File(tmp.root, "share/Added.cbz").writeBytes(ByteArray(10))
        activity.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
        idle()
        assertEquals(listOf("Added.cbz", "Loose.cbz", "Series"), rows(recycler).sorted())
    }

    /** Its kind, by which titles are shortened, goes by the listings its subfolders are counted from. */
    @Test
    fun aShareFolderOfASeriesListsItselfAndItsSubfoldersOnce() {
        Prefs(context).thumbnails = false
        for (i in 1..3) File(tmp.root, "share/Series/Saga $i/Saga $i.cbz").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(10))
        File(tmp.root, "share/Series/001.cbz").delete()
        val activity = launch()
        comeBack(activity)
        val listed = ArrayList<String>()
        fake.step = { what, done -> if (what.startsWith("list ") && !done) synchronized(listed) { listed += what } }
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        rows(recycler)
        (0 until recycler.childCount).map { recycler.getChildAt(it) }.first { (it.findViewById<View>(R.id.title) as? TitleView)?.text?.toString() == "Series" }.performClick()
        idle()
        assertEquals(listOf("Saga 1", "Saga 2", "Saga 3"), rows(recycler).sorted())
        assertEquals(listOf("list Series") + (1..3).map { "list Series/Saga $it" }, synchronized(listed) { listed.sorted() })
    }

    /** Goes to the device, then to the share, its folder listed anew. */
    private fun comeBack(activity: ListActivity) = listOf("Device", "Share A").forEach { name ->
        openSheet(activity)
        row(name).performClick()
        idle()
    }

    @Test
    fun booksOfAShareThatWentOutOfReachAreReadForTheirPagesOnceItIsBack() = assertPagesReadOnceBack { fake.offline = true }

    @Test
    fun booksABusyServerRefusedAreReadForTheirPagesOnceItAnswers() = assertPagesReadOnceBack { throw ServerFailure("HTTP 429") }

    /** Books that could not be read, as [fails] has it when one is opened, are read once their share answers again. */
    private fun assertPagesReadOnceBack(fails: () -> Unit) {
        BookIds.hasher = Xxh3Port
        try {
            for (name in listOf("One", "Two")) Fixtures.zip(File(tmp.root, "share/$name.cbz"), Fixtures.entry("1.jpg"), Fixtures.entry("2.jpg"))
            ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
            Remotes.init(context)
            Prefs(context).setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.LENGTH)))
            var failed = false
            fake.step = { what, _ ->
                if (what.startsWith("open ")) {
                    failed = true
                    fails()
                }
            }
            val activity = launch()
            comeBack(activity)
            assertTrue(failed)
            fun pages() = listOf("One", "Two").map { name -> BookIds.last("/net/s1/$name.cbz")?.let { BookFactsCache(context).get(it) }?.pages }
            assertEquals(listOf(null, null), pages())
            fake.step = { _, _ -> }
            fake.offline = false
            Remotes.retry("s1")
            comeBack(activity)
            assertEquals(listOf(2, 2), pages())
        } finally {
            fake.step = { _, _ -> }
            awaitLeftoverWork()
            BookIds.reset()
        }
    }

    @Test
    fun historyAsksASharesFolderOnceThenForEachBookNotListedThere() {
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        for (i in 1..30) File(tmp.root, "share/Series/$i.cbz").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(10))
        val library = Library(context)
        for (i in 1..40) library.addHistory(HistoryItem("/net/s1/Series/$i.cbz", "$i.cbz", 1, 9, i.toLong(), BookId(0x700L + i)))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also { shown = it }
        idle()
        val (lists, stats) = fake.lists to fake.stats
        activity.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs).getTabAt(2)!!.select()
        idle()
        assertEquals(1 to 10, fake.lists - lists to fake.stats - stats)
        val entries = (activity.findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries()
        assertEquals((31..40).map { "$it.cbz" }.toSet(), entries.filter { it.presence == Presence.MISSING }.map { it.name }.toSet())
        assertEquals(30, entries.count { it.presence == Presence.PRESENT })
    }

    /** Every return lists the tab again. */
    @Test
    fun returningToATabAsksItsSharesNothingWhileTheirAnswersStand() {
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        for (i in 1..5) File(tmp.root, "share/Set $i").mkdirs()
        for (i in 1..40) File(tmp.root, "share/Series/$i.cbz").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(10))
        val library = Library(context)
        for (i in 1..5) library.toggleFavoriteFolder("/net/s1/Set $i")
        for (i in 1..40) library.addHistory(HistoryItem("/net/s1/Series/$i.cbz", "$i.cbz", 1, 9, i.toLong(), BookId(0x700L + i)))
        Prefs(context).groupFavorites = true
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = controller.get().also { shown = it }
        idle()
        for (tab in listOf(1, 2)) {
            val (lists, stats) = fake.lists to fake.stats
            activity.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs).getTabAt(tab)!!.select()
            idle()
            if (tab == 2) assertEquals("one listing for the folder's books", 1 to 0, fake.lists - lists to fake.stats - stats)
            val tries = fake.tries
            controller.pause().stop().start().resume()
            idle()
            assertEquals("tab $tab", tries, fake.tries)
        }
        // Asked for by the user, they are looked into again.
        activity.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        idle()
        val tries = fake.tries
        shadowOf(activity).clickMenuItem(R.id.menu_refresh)
        idle()
        assertTrue(fake.tries > tries)
    }

    @Test
    fun aFolderCountedAsCleanUpOpensIsCountedAgain() {
        val book = File(tmp.root, "share/A large/Set/1.cbz").apply { parentFile!!.mkdirs() }.apply { writeBytes(ByteArray(1_000)) }
        File(tmp.root, "share/B small/1.cbz").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(100))
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        Prefs(context).similarShares = true
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = controller.get().also { shown = it }
        idle()
        openSheet(activity)
        row("Share A").performClick()
        idle()
        val counting = java.util.concurrent.CountDownLatch(1)
        val deleted = java.util.concurrent.CountDownLatch(1)
        // Only a count looks into the folder's own folders.
        fake.step = { what, done ->
            if (done && what == "list A large/Set" && counting.count > 0) {
                counting.countDown()
                deleted.await()
            }
        }
        Prefs(context).setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.SIZE).let { if (it.descending) it else it.flip() }))
        controller.pause().stop().start().resume()
        idleUntil("the folder being counted") { counting.count == 0L }
        val counted = activity.factsJob!!
        activity.invalidateOptionsMenu()
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(activity).clickMenuItem(R.id.menu_dupes)
        assertTrue(book.delete())
        deleted.countDown()
        idleUntil("the count over") { counted.isCompleted }
        controller.pause().stop().start().resume()
        idle()
        assertEquals(listOf("B small", "A large"), rows(activity.findViewById(R.id.recycler)).filter { it in setOf("A large", "B small") })
    }

    @Test
    fun foldersOfAShareThatWasOutOfReachAreSortedByTheirSizeOnceItIsBack() {
        for ((name, size) in listOf("A small" to 10, "B large" to 1_000)) File(tmp.root, "share/$name/1.cbz").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(size))
        ShareStore(context).put(FakeRemoteFs.share().copy(thumbnails = false))
        Remotes.init(context)
        val activity = launch()
        comeBack(activity)
        fun folders() = rows(activity.findViewById(R.id.recycler)).filter { it in setOf("A small", "B large") }
        assertEquals(listOf("A small", "B large"), folders())
        fake.offline = true
        Prefs(context).setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.SIZE).let { if (it.descending) it else it.flip() }))
        comeBack(activity)
        assertEquals(listOf("A small", "B large"), folders())
        fake.offline = false
        Remotes.retry("s1")
        comeBack(activity)
        assertEquals(listOf("B large", "A small"), folders())
    }
}
