package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.DialogInterface
import android.os.Environment
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookEntry
import minty.emanata.data.Bookmark
import minty.emanata.data.DetailDisplay
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.LibraryFilter
import minty.emanata.data.MoreAction
import minty.emanata.data.PageCounts
import minty.emanata.data.Prefs
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import minty.emanata.data.TitleDisplay
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import minty.emanata.testing.withHeldWrite
import minty.emanata.testing.withIoBusy
import minty.emanata.util.AppDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch
import javax.crypto.spec.SecretKeySpec

/** Selection ⋮ Drop… and Undrop: what Drop does, how dropped books look and filter, and Undrop restoring what was kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityDropTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var shelf: File
    private lateinit var one: File
    private lateinit var two: File
    private lateinit var three: File
    private lateinit var tagged: File

    private val alpha = SearchSite("Alpha", "https://a.example/s?q={q}")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        shelf = File(Environment.getExternalStorageDirectory(), "shelf").apply {
            deleteRecursively()
            mkdirs()
        }
        val page = TestImages.png(4, 6)
        one = Fixtures.zip(File(shelf, "Zorp Tales 001 (2019) (Digital).cbz"), "01.png" to page, "02.png" to page)
        two = Fixtures.zip(File(shelf, "two.cbz"), "01.png" to TestImages.png(5, 6))
        three = Fixtures.zip(File(shelf, "three.cbz"), "01.png" to TestImages.png(6, 6))
        tagged = Fixtures.zip(
            File(shelf, "qc07.cbz"),
            "ComicInfo.xml" to "<ComicInfo><Series>Quux Chronicle</Series><Number>7</Number></ComicInfo>".toByteArray(),
            "01.png" to TestImages.png(7, 6)
        )
        library = Library(context)
        library.addHistory(HistoryItem(one.absolutePath, one.name, 1, 2, 5L, bookId(one)))
        library.addBookmark(Bookmark(one.absolutePath, one.name, 1, "here", 6L, bookId(one)))
        library.setRead(ref(two), true)
        prefs = Prefs(context)
        prefs.lastPath = shelf.absolutePath
        prefs.thumbnails = false
        prefs.searchSites = SearchSites(listOf(alpha))
        FileClipboard.clear()
        FileWork.reset()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @After
    fun tearDown() {
        settle()
        awaitLeftoverWork()
        launched.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private val launched = ArrayList<ActivityController<ListActivity>>()

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook, markJob).none { it?.isCompleted == false }

    private fun quiet() = launched.lastOrNull()?.get()?.quiet() != false

    private fun idle() = idleUntil("the library screen quiet") { quiet() }

    /** Waits until [done], no file work is left and the screen is quiet. */
    private fun settle(done: () -> Boolean = { true }) =
        idleUntil("done, no file work and the screen quiet") { done() && FileWork.operations.value.isEmpty() && quiet() }

    /** A library screen, the one before it closed (as after a restart). */
    private fun launch(): ListActivity {
        awaitLeftoverWork()
        launched.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        return Robolectric.buildActivity(ListActivity::class.java).also { launched += it }.setup().get().also { idle() }
    }

    private fun ListActivity.recycler(): RecyclerView = findViewById<RecyclerView>(R.id.recycler).apply {
        measure(0, 0)
        layout(0, 0, 1000, 20000)
    }

    private fun ListActivity.listed(): List<BookEntry> = (recycler().adapter as BookAdapter).entries()

    private fun ListActivity.entry(path: String): BookEntry = listed().single { it.path == path }

    /** Waits until the row of [path] is listed [dropped] or not, as the listing after a change shows it. */
    private fun ListActivity.awaitDropped(path: String, dropped: Boolean = true) =
        idleUntil("$path listed ${if (dropped) "dropped" else "not dropped"}") { listed().any { it.path == path && it.dropped == dropped } && quiet() }

    private fun ListActivity.holder(path: String): BookAdapter.BookHolder {
        val recycler = recycler()
        val position = (recycler.adapter as BookAdapter).positionOf(path)
        return recycler.findViewHolderForAdapterPosition(position) as BookAdapter.BookHolder
    }

    private fun ListActivity.select(vararg files: String) {
        for (path in files) {
            holder(path).itemView.performLongClick()
            idle()
        }
    }

    /** The ⋮ menu's items for what is selected. */
    private fun ListActivity.moreItems(): List<Any?> {
        findViewById<View>(R.id.selection_more).performClick()
        idle()
        val menu = moreMenu ?: return emptyList()
        return (0 until menu.childCount).map { menu.getChildAt(it).tag }
    }

    /** Taps ⋮ [action] for [files] selected. */
    private fun ListActivity.more(action: MoreAction, vararg files: String) {
        if (action == MoreAction.UNDROP) files.forEach { awaitDropped(it) }
        select(*files)
        assertTrue(action in moreItems())
        val menu = moreMenu!!
        (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == action }.performClick()
        idle()
    }

    /** Opens Drop… for [files]: its dialog. */
    private fun ListActivity.dropDialog(vararg files: String): AlertDialog {
        more(MoreAction.DROP, *files)
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.check(id: Int): CheckBox = findViewById(id)!!

    private fun AlertDialog.radio(id: Int): RadioButton = findViewById(id)!!

    private fun AlertDialog.drop() {
        getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle()
    }

    private fun stored(): String = library.exportAll().toString()

    @Test
    fun dropMarksTheBookAndItShowsTintedWithANote() {
        val activity = launch()
        val dialog = activity.dropDialog(one.absolutePath)
        assertEquals(activity.getString(R.string.drop_title_one, one.name), dialog.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        assertTrue(dialog.radio(R.id.drop_mark).isChecked)
        assertFalse(dialog.check(R.id.drop_search).isChecked)
        assertTrue(dialog.radio(R.id.drop_delete).isEnabled)
        val history = library.history()
        val marks = library.bookmarks()
        dialog.drop()
        assertTrue(library.isDropped(bookId(one)))
        assertFalse(activity.selection.active)
        assertTrue(one.exists())
        assertEquals(history, library.history())
        assertEquals(marks, library.bookmarks())
        activity.awaitDropped(one.absolutePath)
        val holder = activity.holder(one.absolutePath)
        assertNotNull(holder.thumb.colorFilter)
        val shown = holder.subtitle.text.toString() + " " + holder.title.detail
        assertTrue(shown, activity.getString(R.string.dropped_note) in shown)
        // Others keep their look.
        assertNull(activity.holder(two.absolutePath).thumb.colorFilter)
        // A dropped book offers Undrop, not Drop.
        activity.select(one.absolutePath)
        val items = activity.moreItems()
        assertTrue(MoreAction.UNDROP in items)
        assertFalse(MoreAction.DROP in items)
    }

    @Test
    fun withDetailsHiddenADroppedBookStillReadsDropped() {
        library.setDropped(listOf(ref(one)), true)
        prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.HIDDEN)
        val activity = launch()
        activity.awaitDropped(one.absolutePath)
        assertEquals(activity.getString(R.string.dropped_note), activity.holder(one.absolutePath).thumb.contentDescription?.toString())
        assertNull(activity.holder(two.absolutePath).thumb.contentDescription)
    }

    @Test
    fun undropRestoresExactlyWhatWasKept() {
        val before = stored()
        val activity = launch()
        activity.dropDialog(one.absolutePath).drop()
        assertTrue(library.isDropped(bookId(one)))
        activity.more(MoreAction.UNDROP, one.absolutePath)
        settle { !library.isDropped(bookId(one)) }
        assertEquals(before, stored())
        activity.awaitDropped(one.absolutePath, dropped = false)
        assertNull(activity.holder(one.absolutePath).thumb.colorFilter)
    }

    @Test
    fun severalDroppedTogetherUndropOneByOneBackToWhatWasKept() {
        val before = stored()
        val activity = launch()
        val dialog = activity.dropDialog(one.absolutePath, two.absolutePath, three.absolutePath)
        // Search is for one book at a time.
        assertFalse(dialog.check(R.id.drop_search).isEnabled)
        dialog.drop()
        assertTrue(listOf(one, two, three).all { library.isDropped(bookId(it)) })
        activity.more(MoreAction.UNDROP, two.absolutePath)
        settle { !library.isDropped(bookId(two)) }
        assertTrue(library.isDropped(bookId(one)) && library.isDropped(bookId(three)))
        assertTrue(library.isRead(bookId(two)))
        activity.more(MoreAction.UNDROP, one.absolutePath, three.absolutePath)
        settle { library.droppedSet().isEmpty() }
        assertEquals(before, stored())
    }

    @Test
    fun theFilterHidesDroppedBooksAndTheMarkHoldsAfterARestart() {
        launch().dropDialog(two.absolutePath).drop()
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(hideDropped = true))
        val activity = launch()
        val names = activity.listed().map { it.name }
        assertFalse(two.name in names)
        assertTrue(one.name in names)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.filter_chip).visibility)
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter.NONE)
        assertTrue(launch().entry(two.absolutePath).dropped)
    }

    @Test
    fun searchOpensTheSiteWithTheBooksQueryThenMarks() {
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        val activity = launch()
        val dialog = activity.dropDialog(tagged.absolutePath)
        assertTrue(dialog.check(R.id.drop_search).isChecked)
        dialog.drop()
        settle { library.isDropped(bookId(tagged)) && shadowOf(activity).peekNextStartedActivity() != null }
        val started = shadowOf(activity).nextStartedActivity
        assertEquals("https://a.example/s?q=Quux%20Chronicle%207", started.data.toString())
    }

    @Test
    fun searchOfABookWithoutComicInfoUsesItsCleanedName() {
        val activity = launch()
        val dialog = activity.dropDialog(one.absolutePath)
        dialog.check(R.id.drop_search).isChecked = true
        dialog.drop()
        settle { library.isDropped(bookId(one)) && shadowOf(activity).peekNextStartedActivity() != null }
        assertEquals("https://a.example/s?q=Zorp%20Tales%20001%20%282019%29", shadowOf(activity).nextStartedActivity.data.toString())
    }

    @Test
    fun aSiteThatListsSeriesOnlyIsSearchedWithoutTheNumber() {
        prefs.searchSites = SearchSites(listOf(alpha.copy(seriesOnly = true)))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        for ((file, query) in listOf(tagged to "Quux%20Chronicle", one to "Zorp%20Tales")) {
            val activity = launch()
            activity.dropDialog(file.absolutePath).drop()
            settle { library.isDropped(bookId(file)) && shadowOf(activity).peekNextStartedActivity() != null }
            assertEquals("https://a.example/s?q=$query", shadowOf(activity).nextStartedActivity.data.toString())
        }
    }

    @Test
    fun deleteAsksAsDeleteDoesAndLeavesNoMark() {
        prefs.dropChoice = DropChoice(DropDoes.DELETE)
        val activity = launch()
        val dialog = activity.dropDialog(three.absolutePath)
        assertTrue(dialog.radio(R.id.drop_delete).isChecked)
        dialog.drop()
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.delete_item_title, three.name), ask.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        assertTrue("nothing goes before it is confirmed", three.exists())
        val id = bookId(three)
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle { !three.exists() }
        assertFalse(library.isDropped(id))
        assertTrue(library.droppedSet().isEmpty())
    }

    @Test
    fun aFolderKeepsTheChoicesWhenTickedAndLetsGoWhenNot() {
        val activity = launch()
        val first = activity.dropDialog(one.absolutePath)
        assertFalse(first.check(R.id.drop_folder).isChecked)
        first.check(R.id.drop_search).isChecked = true
        first.check(R.id.drop_folder).isChecked = true
        first.drop()
        assertEquals(DropChoice(DropDoes.MARK, search = true, site = "Alpha"), library.folderDrop(shelf.absolutePath))
        assertEquals("Settings' choice stays", DropChoice.DEFAULT, prefs.dropChoice)
        val second = activity.dropDialog(two.absolutePath)
        assertTrue(second.check(R.id.drop_search).isChecked)
        assertTrue(second.check(R.id.drop_folder).isChecked)
        second.check(R.id.drop_folder).isChecked = false
        second.check(R.id.drop_search).isChecked = false
        second.drop()
        assertNull(library.folderDrop(shelf.absolutePath))
    }

    @Test
    fun aMissingBookInHistoryDropsAndUndropsByItsId() {
        val gone = Fixtures.zip(File(shelf, "gone.cbz"), "01.png" to TestImages.png(8, 6))
        val id = bookId(gone)
        library.addHistory(HistoryItem(gone.absolutePath, gone.name, 0, 1, 9L, id))
        gone.delete()
        val before = stored()
        prefs.startupTab = Prefs.TAB_HISTORY
        val activity = launch()
        val dialog = activity.dropDialog(gone.absolutePath)
        assertFalse("a missing file cannot be deleted", dialog.radio(R.id.drop_delete).isEnabled)
        dialog.drop()
        assertTrue(library.isDropped(id))
        activity.awaitDropped(gone.absolutePath)
        activity.more(MoreAction.UNDROP, gone.absolutePath)
        settle { !library.isDropped(id) }
        assertEquals(before, stored())
    }

    @Test
    fun aBookRenamedOutsideTheAppStaysDroppedAndUndrops() {
        launch().dropDialog(three.absolutePath).drop()
        val id = bookId(three)
        val renamed = File(shelf, "three renamed.cbz")
        assertTrue(three.renameTo(renamed))
        val activity = launch()
        idleUntil("its ID found") { activity.listed().single { it.name == renamed.name }.dropped }
        activity.more(MoreAction.UNDROP, renamed.absolutePath)
        settle { !library.isDropped(id) }
        assertNull("only dropping noted where it was seen", library.pathOf(id))
    }

    /** Closes the last library screen before anything it hands to the main thread later runs. */
    private fun close() {
        shadowOf(Looper.getMainLooper()).idle()
        launched.last().pause().stop().destroy()
    }

    @Test
    fun dropAndUndropAreMadeThoughTheLibraryClosesAtOnce() {
        val dialog = launch().dropDialog(one.absolutePath)
        withIoBusy {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            close()
        }
        awaitLeftoverWork()
        assertTrue(library.isDropped(bookId(one)))

        val activity = launch()
        activity.awaitDropped(one.absolutePath)
        activity.select(one.absolutePath)
        assertTrue(MoreAction.UNDROP in activity.moreItems())
        val menu = activity.moreMenu!!
        withIoBusy {
            (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == MoreAction.UNDROP }.performClick()
            close()
        }
        awaitLeftoverWork()
        assertFalse(library.isDropped(bookId(one)))
    }

    @Test
    fun aDropThatSearchesTooIsMadeThoughTheLibraryClosesAtOnce() {
        val dialog = launch().dropDialog(tagged.absolutePath)
        dialog.check(R.id.drop_search).isChecked = true
        withIoBusy {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            close()
        }
        awaitLeftoverWork()
        assertTrue(library.isDropped(bookId(tagged)))
    }

    @Test
    fun deleteWithSearchIsAskedOnTheScreenThatReplacesALibraryTurnedMeanwhile() {
        val dialog = launch().dropDialog(tagged.absolutePath)
        dialog.check(R.id.drop_search).isChecked = true
        dialog.radio(R.id.drop_delete).isChecked = true
        withIoBusy {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            launched.last().recreate()
        }
        idleUntil("the library asked to ask") { shadowOf(context).peekNextStartedActivity() != null }
        assertFalse("asked on the screen gone", askedToDelete(tagged.name))
        launched.last().newIntent(shadowOf(context).nextStartedActivity)
        idle()
        assertTrue(askedToDelete(tagged.name))
        assertTrue(tagged.exists())
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle { !tagged.exists() }
        val started = generateSequence { shadowOf(context).nextStartedActivity }.toList()
        assertTrue(started.toString(), started.any { it.data?.toString() == "https://a.example/s?q=Quux%20Chronicle%207" })
    }

    @Test
    fun deleteWithSearchWaitsForTheLibraryWhileAnotherBookIsOpen() {
        val dialog = launch().dropDialog(tagged.absolutePath)
        dialog.check(R.id.drop_search).isChecked = true
        dialog.radio(R.id.drop_delete).isChecked = true
        val left = launched.last()
        val open = android.content.Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, two.absolutePath)
        val reader = withIoBusy {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            left.pause()
            Robolectric.buildActivity(ViewerActivity::class.java, open).setup().also { left.stop().destroy() }
        }
        idleUntil("the library left done") { left.get().markJob!!.isCompleted }
        assertNull("the book open stays", shadowOf(context).nextStartedActivity)
        assertFalse(askedToDelete(tagged.name))
        reader.pause().stop().destroy()
        launch()
        assertTrue(askedToDelete(tagged.name))
        assertTrue(tagged.exists())
        ShadowDialog.getShownDialogs().forEach { it.dismiss() }
        ShadowDialog.reset()
        launch()
        assertFalse("asked once", askedToDelete(tagged.name))
    }

    @Test
    fun deleteWithSearchDeletesAndAsksNothingOnceTheLibraryIsLeft() {
        val dialog = launch().dropDialog(tagged.absolutePath)
        dialog.check(R.id.drop_search).isChecked = true
        dialog.radio(R.id.drop_delete).isChecked = true
        withIoBusy {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            close()
        }
        awaitLeftoverWork()
        assertFalse(askedToDelete(tagged.name))
        assertNull(shadowOf(context).nextStartedActivity)
        assertTrue(tagged.exists())
        assertFalse(library.isDropped(bookId(tagged)))
    }

    @Test
    fun aListShownAgainFollowsAMarkMadeOnceItShows() {
        val dialog = launch().dropDialog(one.absolutePath)
        withHeldWrite(AskedWrites.Kind.DROPPED, one.absolutePath) { release ->
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            // Turned before the mark is made.
            launched.last().recreate()
            idle()
            val activity = launched.last().get()
            assertFalse(activity.entry(one.absolutePath).dropped)
            release()
            activity.awaitDropped(one.absolutePath)
        }
    }

    @Test
    fun aTabShownAgainFollowsAMarkMadeMeanwhile() {
        prefs.startupTab = Prefs.TAB_HISTORY
        val activity = launch()
        launched.last().pause()
        // As the reader over it does.
        CoroutineScope(AppDispatchers.main).launch {
            AskedWrites.make(AskedWrites.Kind.DROPPED.at(listOf(one.path))) { library.setDropped(listOf(ref(one)), true) }
        }
        awaitLeftoverWork()
        launched.last().resume()
        activity.awaitDropped(one.absolutePath)
    }

    /** Opens the library at a share holding "far.cbz". */
    private fun share(): FakeRemoteFs {
        val shareDir = tmp.newFolder("share")
        Fixtures.zip(File(shareDir, "far.cbz"), "01.png" to TestImages.png(9, 6))
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        val fake = FakeRemoteFs(shareDir)
        Remotes.connector = { fake }
        prefs.lastPath = "/net/s1"
        return fake
    }

    @Test
    fun aBookOnASlowShareIsDroppedThoughTheLibraryClosesMeanwhile() {
        val fake = share()
        val dialog = launch().dropDialog("/net/s1/far.cbz")
        val slow = CountDownLatch(1)
        fake.slow = slow
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the share asked for the book's ID") { fake.held.get() > 0 }
        close()
        slow.countDown()
        awaitLeftoverWork()
        assertEquals("/net/s1/far.cbz", library.pathOf(library.droppedSet().single()))
    }

    @Test
    fun aBookOnAShareDropsAndUndropsAsKept() {
        share()
        val before = stored()
        val activity = launch()
        activity.dropDialog("/net/s1/far.cbz").drop()
        settle { library.droppedSet().size == 1 }
        val id = library.droppedSet().single()
        assertEquals("/net/s1/far.cbz", library.pathOf(id))
        activity.awaitDropped("/net/s1/far.cbz")
        activity.more(MoreAction.UNDROP, "/net/s1/far.cbz")
        settle { library.droppedSet().isEmpty() }
        assertEquals(before, stored())
    }

    @Test
    fun deleteWithSearchOnAShareAsksAtOnceAndSearchesByTheFileName() {
        val shareDir = tmp.newFolder("share")
        val far = Fixtures.zip(
            File(shareDir, "qc09.cbz"),
            "ComicInfo.xml" to "<ComicInfo><Series>Quux Chronicle</Series><Number>9</Number></ComicInfo>".toByteArray(),
            "01.png" to TestImages.png(9, 6)
        )
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        val fake = FakeRemoteFs(shareDir)
        Remotes.connector = { fake }
        prefs.lastPath = "/net/s1"
        prefs.dropChoice = DropChoice(DropDoes.DELETE, search = true, site = "Alpha")
        val activity = launch()
        activity.dropDialog("/net/s1/qc09.cbz").drop()
        // The query is made off the main thread before Delete asks.
        idleUntil("Delete asked") { askedToDelete(far.name) }
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle { !far.exists() }
        val started = generateSequence { shadowOf(activity).nextStartedActivity }.toList()
        assertTrue(started.toString(), started.any { it.data?.toString() == "https://a.example/s?q=qc09" })
    }

    /** A library screen started as the reader starts it after Drop with Delete, with [extra] in [ListActivity.EXTRA_DROP_DELETE]. */
    private fun launchDropDelete(extra: String): ListActivity {
        val intent = android.content.Intent(context, ListActivity::class.java).putExtra(ListActivity.EXTRA_DROP_DELETE, extra)
        return Robolectric.buildActivity(ListActivity::class.java, intent).also { launched += it }.setup().get().also { idle() }
    }

    /** True when Delete asked about [name]. */
    private fun askedToDelete(name: String): Boolean = ShadowDialog.getShownDialogs().any { dialog ->
        val title = (dialog as? AlertDialog)?.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()
        title == context.getString(R.string.delete_item_title, name)
    }

    @Test
    fun aBookTheReaderDroppedWithDeleteIsAskedAboutThenDeletedAndSearched() {
        val activity = launchDropDelete(ListActivity.handOffDropDelete(three.absolutePath, "Alpha", "three"))
        val ask = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.delete_item_title, three.name), ask.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        assertTrue(three.exists())
        ask.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        settle { !three.exists() }
        val started = generateSequence { shadowOf(activity).nextStartedActivity }.toList()
        assertTrue(started.toString(), started.any { it.data?.toString() == "https://a.example/s?q=three" })
        assertFalse(activity.intent.hasExtra(ListActivity.EXTRA_DROP_DELETE))
    }

    @Test
    fun aPathOrAStaleTokenFromAnyoneButTheReaderAsksNothing() {
        launchDropDelete(three.absolutePath)
        assertFalse("a path is no token", askedToDelete(three.name))
        assertEquals(context.getString(R.string.drop_delete_not_done), ShadowToast.getTextOfLatestToast())
        ShadowToast.reset()
        val token = ListActivity.handOffDropDelete(three.absolutePath, null, null)
        launchDropDelete(token)
        assertTrue(askedToDelete(three.name))
        assertNull(ShadowToast.getTextOfLatestToast())
        ShadowDialog.getShownDialogs().forEach { it.dismiss() }
        ShadowDialog.reset()
        launchDropDelete(token)
        assertFalse("a token acts once", askedToDelete(three.name))
        assertEquals("a stale token says nothing was deleted", context.getString(R.string.drop_delete_not_done), ShadowToast.getTextOfLatestToast())
        assertTrue(three.exists())
    }

    @Test
    fun aHandOffNamingNoBookFileTheLibraryMayDeleteAsksNothing() {
        val boxed = File(shelf, "boxed.cbz").apply { mkdirs() }
        File(boxed, "inner.png").writeBytes(TestImages.png(2, 2))
        val own = Fixtures.zip(File(context.filesDir, "own.cbz"), "01.png" to TestImages.png(3, 3))
        val prefsFile = File(context.applicationInfo.dataDir, "shared_prefs/library.xml")
        val storage = Environment.getExternalStorageDirectory()
        for (target in listOf(shelf, boxed, own, prefsFile, storage)) {
            launchDropDelete(ListActivity.handOffDropDelete(target.absolutePath, "Alpha", "q"))
            assertFalse(target.path, askedToDelete(target.name))
        }
        assertTrue(File(boxed, "inner.png").exists())
        assertTrue(own.exists())
    }

    @Test
    fun continueReadingPassesOverDroppedBooks() {
        // Unfinished and read last, then dropped; the first unread by name is dropped too.
        library.setDropped(listOf(ref(one), ref(tagged)), true)
        val activity = launch()
        shadowOf(activity).clickMenuItem(R.id.menu_continue)
        var started: android.content.Intent? = null
        idleUntil("the next book opened") {
            started = started ?: shadowOf(activity).nextStartedActivity
            started != null
        }
        assertEquals(three.absolutePath, started!!.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(0, started!!.getIntExtra(ViewerActivity.EXTRA_PAGE, -1))
    }

    /** Rolled on to as the one before it ended, a book is in the history at its first page. */
    @Test
    fun continueReadingOpensTheBookLeftOnItsFirstPage() {
        library.setRead(ref(one), true)
        library.addHistory(HistoryItem(tagged.absolutePath, tagged.name, 0, 9, 7L, bookId(tagged)))
        val activity = launch()
        shadowOf(activity).clickMenuItem(R.id.menu_continue)
        var started: android.content.Intent? = null
        idleUntil("the book opened") {
            started = started ?: shadowOf(activity).nextStartedActivity
            started != null
        }
        assertEquals(tagged.absolutePath to 0, started!!.getStringExtra(ViewerActivity.EXTRA_PATH) to started!!.getIntExtra(ViewerActivity.EXTRA_PAGE, -1))
    }

    @Test
    fun continueReadingOpensTheNextBookWhereItWasLeft() {
        library.setRead(ref(one), true)
        library.setDropped(listOf(ref(tagged)), true)
        library.addHistory(HistoryItem(three.absolutePath, three.name, 4, 9, 3L, bookId(three)))
        library.addHistory(HistoryItem(one.absolutePath, one.name, 1, 2, 5L, bookId(one)))
        val activity = launch()
        shadowOf(activity).clickMenuItem(R.id.menu_continue)
        var started: android.content.Intent? = null
        idleUntil("the next book opened") {
            started = started ?: shadowOf(activity).nextStartedActivity
            started != null
        }
        assertEquals(three.absolutePath, started!!.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(4, started!!.getIntExtra(ViewerActivity.EXTRA_PAGE, -1))
    }

    @Test
    fun continueReadingOpensACopyAtItsOwnPage() {
        // Read online at page 5 of 9; its file leaves out two pages before that.
        library.setRead(ref(one), true)
        library.setDropped(listOf(ref(tagged)), true)
        library.addHistory(HistoryItem(three.absolutePath, three.name, 4, 9, 3L, bookId(three)))
        library.setPageCounts(bookId(three), PageCounts(9, 7, setOf(0, 2)))
        library.addHistory(HistoryItem(one.absolutePath, one.name, 1, 2, 5L, bookId(one)))
        val activity = launch()
        shadowOf(activity).clickMenuItem(R.id.menu_continue)
        var started: android.content.Intent? = null
        idleUntil("the next book opened") {
            started = started ?: shadowOf(activity).nextStartedActivity
            started != null
        }
        assertEquals(three.absolutePath to 2, started!!.getStringExtra(ViewerActivity.EXTRA_PATH) to started!!.getIntExtra(ViewerActivity.EXTRA_PAGE, -1))
    }

    @Test
    fun continueReadingStartsBooksLeftAtTheirEndOver() {
        // Both finished, then marked unread; the one read last is passed over for the next.
        library.setDropped(listOf(ref(tagged)), true)
        library.addHistory(HistoryItem(three.absolutePath, three.name, 8, 9, 3L, bookId(three)))
        library.addHistory(HistoryItem(one.absolutePath, one.name, 1, 2, 5L, bookId(one)))
        val activity = launch()
        shadowOf(activity).clickMenuItem(R.id.menu_continue)
        var started: android.content.Intent? = null
        idleUntil("the next book opened") {
            started = started ?: shadowOf(activity).nextStartedActivity
            started != null
        }
        assertEquals(three.absolutePath, started!!.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(0, started!!.getIntExtra(ViewerActivity.EXTRA_PAGE, -1))
    }

    @Test
    fun theHistoryTabShowsDroppedBooksTooAndOldMenuOrdersGetTheItems() {
        // An order saved before Drop existed: Drop and Undrop come after Mark as unread.
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString("pref_more_actions", "mark_read,mark_unread,book_info").commit()
        library.setDropped(listOf(ref(one)), true)
        prefs.startupTab = Prefs.TAB_HISTORY
        val activity = launch()
        assertTrue(activity.entry(one.absolutePath).dropped)
        activity.select(one.absolutePath)
        assertEquals(listOf(MoreAction.MARK_READ, MoreAction.UNDROP), activity.moreItems().filterIsInstance<MoreAction>().take(2))
    }

    @Test
    fun aBookWithoutItsTitleShownIsStillNamed() {
        library.setDropped(listOf(ref(one)), true)
        prefs.titleDisplay = TitleDisplay.HIDDEN
        prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.HIDDEN)
        val activity = launch()
        activity.awaitDropped(one.absolutePath)
        assertEquals("two.cbz", activity.holder(two.absolutePath).thumb.contentDescription?.toString())
        assertEquals("${one.name}, ${activity.getString(R.string.dropped_note)}", activity.holder(one.absolutePath).thumb.contentDescription?.toString())
    }

    @Test
    fun aDroppedBookSaysSoOnceInEveryDetailMode() {
        library.setDropped(listOf(ref(one)), true)
        val note = context.getString(R.string.dropped_note)
        for (detail in DetailDisplay.entries) {
            prefs.setDetail(Prefs.TAB_BROWSE, detail)
            val activity = launch()
            activity.awaitDropped(one.absolutePath)
            val holder = activity.holder(one.absolutePath)
            val said = listOfNotNull(holder.thumb.contentDescription, holder.title.contentDescription, holder.subtitle.text.takeIf { holder.subtitle.visibility == View.VISIBLE }).joinToString("\n")
            assertEquals("$detail: $said", 1, said.split(note).size - 1)
        }
    }
}
