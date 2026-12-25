package minty.emanata.ui

import minty.emanata.testing.toggleFavorite
import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.BookId
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.LibraryData
import minty.emanata.data.Prefs
import minty.emanata.data.StartupLocation
import minty.emanata.files.BookUris
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityStartupTest {

    private lateinit var prefs: Prefs
    private lateinit var root: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        root = Environment.getExternalStorageDirectory()
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    private fun ListActivity.tab() = findViewById<TabLayout>(R.id.tabs).selectedTabPosition

    private fun ListActivity.crumbPaths() = findViewById<CrumbBar>(R.id.pathbar).crumbs.map { it.path }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun android10AsksToChangeFilesToo() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        val both = listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        assertEquals(both, shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())
        // One the manifest leaves out for this version is refused unasked.
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains(Regex("""WRITE_EXTERNAL_STORAGE"\s+android:maxSdkVersion="29"""")))
    }

    /** The library started without storage access, its first request answered with a refusal. */
    private fun refused(): ListActivity {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        return Robolectric.buildActivity(ListActivity::class.java).setup().get().also { it.answer(PackageManager.PERMISSION_DENIED) }
    }

    /** Answers the permission request under way, ended first as Android does: it takes one at a time. */
    private fun ListActivity.answer(result: Int) {
        val asked = shadowOf(this).lastRequestedPermission
        ReflectionHelpers.setField(Activity::class.java, this, "mHasCurrentPermissionsRequest", false)
        onRequestPermissionsResult(asked.requestCode, asked.requestedPermissions, IntArray(asked.requestedPermissions.size) { result })
    }

    /** The screens opened since asked last, Android's own permission dialog aside. */
    private fun ListActivity.opened(): List<Intent> =
        generateSequence { shadowOf(this).nextStartedActivity }.filter { it.action != "android.content.pm.action.REQUEST_PERMISSIONS" }.toList()

    private fun ListActivity.assertNoAccessShown() {
        assertEquals(View.VISIBLE, findViewById<View>(R.id.empty_view).visibility)
        assertEquals(getString(R.string.no_file_access), findViewById<TextView>(R.id.empty_text).text.toString())
        val button = findViewById<TextView>(R.id.empty_retry)
        assertEquals(View.VISIBLE, button.visibility)
        assertEquals(getString(R.string.grant_access), button.text.toString())
    }

    private fun mayAskAgain(may: Boolean) =
        shadowOf(ApplicationProvider.getApplicationContext<Application>().packageManager)
            .setShouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE, may)

    @Test
    fun refusedStorageAccessIsToldAndAskedForAgain() {
        val activity = refused()
        activity.assertNoAccessShown()
        val tabs = activity.findViewById<TabLayout>(R.id.tabs)
        tabs.getTabAt(1)!!.select()
        activity.settle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.empty_retry).visibility)
        tabs.getTabAt(0)!!.select()
        activity.settle()
        activity.assertNoAccessShown()

        mayAskAgain(true)
        val first = shadowOf(activity).lastRequestedPermission
        activity.findViewById<View>(R.id.empty_retry).performClick()
        assertTrue(shadowOf(activity).lastRequestedPermission !== first)
        activity.answer(PackageManager.PERMISSION_DENIED)
        assertEquals(emptyList<Intent>(), activity.opened())
        activity.assertNoAccessShown()

        File(root, "Comics").mkdirs()
        activity.findViewById<View>(R.id.empty_retry).performClick()
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        activity.answer(PackageManager.PERMISSION_GRANTED)
        idleUntil("the library listed") { activity.findViewById<View>(R.id.empty_view).visibility == View.GONE }
        activity.settle()
        val adapter = activity.findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter
        assertTrue(adapter.positionOf(File(root, "Comics").absolutePath) >= 0)
    }

    /** A tap on a book in a list asks for the access: the list is still there once it is given, Browse behind it as it was. */
    @Test
    fun theTabPickedStaysOnceAccessIsGiven() {
        val kept = File(root, "Kept").apply { mkdirs() }
        prefs.lastPath = kept.absolutePath
        val first = again(null)
        first.get().settle()
        val state = first.saved()
        Library(first.get()).addHistory(HistoryItem(File(root, "unseen.cbz").absolutePath, "unseen.cbz", 1, 10, 1L, BookId(1)))
        prefs.lastPath = File(root, "Other").apply { mkdirs() }.absolutePath
        for (byAnswer in listOf(true, false)) {
            access(false)
            val controller = again(state)
            val activity = controller.get()
            activity.answer(PackageManager.PERMISSION_DENIED)
            activity.findViewById<TabLayout>(R.id.tabs).getTabAt(2)!!.select()
            activity.settle()
            val before = shadowOf(activity).lastRequestedPermission
            val list = activity.findViewById<RecyclerView>(R.id.recycler)
            list.measure(0, 0)
            list.layout(0, 0, 1000, 4000)
            list.findViewHolderForAdapterPosition((list.adapter as BookAdapter).positionOf(File(root, "unseen.cbz").absolutePath))!!.itemView.performClick()
            assertTrue("asked", shadowOf(activity).lastRequestedPermission !== before)
            controller.pause()
            access(true)
            if (byAnswer) activity.answer(PackageManager.PERMISSION_GRANTED)
            controller.resume()
            activity.settle()
            assertEquals("answered $byAnswer", 2, activity.tab())
            activity.findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
            activity.settle()
            assertEquals(kept.absolutePath, activity.crumbPaths().last())
        }
    }

    @Test
    fun accessAndroidNoLongerAsksForOpensTheAppsSettings() {
        mayAskAgain(false)
        val activity = refused()
        assertEquals("not at the start", emptyList<Intent>(), activity.opened())
        activity.findViewById<View>(R.id.empty_retry).performClick()
        activity.answer(PackageManager.PERMISSION_DENIED)
        val opened = activity.opened().single()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package:${activity.packageName}", opened.dataString)
    }

    @Test
    fun opensOnBrowseByDefault() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(0, activity.tab())
    }

    @Test
    fun opensOnTheStartupTabWithBrowseBehindIt() {
        val dir = File(root, "Comics").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        prefs.startupTab = Prefs.TAB_HISTORY
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(2, activity.tab())
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
        activity.settle()
        assertEquals(dir.absolutePath, activity.crumbPaths().last())
    }

    @Test
    fun browseRefreshesOnResumeAfterStartingOnAnotherTab() {
        val dir = File(root, "Comics").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        prefs.startupTab = Prefs.TAB_HISTORY
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        controller.get().findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
        controller.get().settle()
        File(dir, "new.cbz").createNewFile()
        controller.pause().stop().restart().start().resume()
        controller.get().settle()
        val adapter = controller.get().findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter
        assertTrue(adapter.positionOf(File(dir, "new.cbz").absolutePath) >= 0)
    }

    @Test
    fun theLastFolderStaysForgottenAsTheLibraryShowsAgain() {
        val dir = File(root, "Comics").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        controller.pause().stop()
        val app = ApplicationProvider.getApplicationContext<Application>()
        LibraryData.clear(app, Library(app))
        File(dir, "new.cbz").createNewFile()
        controller.restart().start().resume()
        controller.get().settle()
        val adapter = controller.get().findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter
        assertTrue("listed again", adapter.positionOf(File(dir, "new.cbz").absolutePath) >= 0)
        assertNull(prefs.lastPath)
    }

    /** The library at a folder on Browse, its data cleared once [before] ran. */
    private fun clearedAtAFolder(before: (ListActivity) -> Unit = {}): ActivityController<ListActivity> {
        val dir = File(root, "Comics").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        assertEquals(dir.absolutePath, controller.get().crumbPaths().last())
        before(controller.get())
        controller.get().settle()
        val app = ApplicationProvider.getApplicationContext<Application>()
        LibraryData.clear(app, Library(app))
        return controller
    }

    @Test
    fun theLastFolderStaysForgottenAsTheLibraryIsMadeAnew() {
        val controller = clearedAtAFolder()
        repeat(2) {
            controller.recreate()
            controller.get().settle()
            assertEquals(File(root, "Comics").absolutePath, controller.get().crumbPaths().last())
            assertNull(prefs.lastPath)
        }
    }

    @Test
    fun theLastFolderStaysForgottenAsAnotherTabGoesBackToIt() {
        val activity = clearedAtAFolder { it.findViewById<TabLayout>(R.id.tabs).getTabAt(2)!!.select() }.get()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
        activity.settle()
        assertEquals(File(root, "Comics").absolutePath, activity.crumbPaths().last())
        assertNull(prefs.lastPath)
    }

    @Test
    fun theStartupFolderBehindAnotherTabIsTheLastFolderOnceBrowsed() {
        val custom = File(root, "Custom").apply { mkdirs() }
        prefs.setStartupFolder(custom.absolutePath)
        prefs.startupTab = Prefs.TAB_FAVORITES
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertNull(prefs.lastPath)
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
        activity.settle()
        assertEquals(custom.absolutePath, prefs.lastPath)
    }

    @Test
    fun browseOpensAtTheDevicesLocationByDefault() {
        val last = File(root, "Last").apply { mkdirs() }
        prefs.lastPath = last.absolutePath
        // As the settings screen stores its default.
        prefs.startupLocation = StartupLocation.DEVICE
        fun opened(): String {
            val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
            activity.settle()
            return activity.crumbPaths().last()
        }
        assertEquals("no Location set yet", last.absolutePath, opened())
        val comics = File(root, "Comics").apply { mkdirs() }
        prefs.setLocationStart(root.absolutePath, comics.absolutePath)
        assertEquals(comics.absolutePath, opened())
        // A Location gone opens its nearest parent.
        prefs.setLocationStart(root.absolutePath, File(comics, "gone/deeper").absolutePath)
        assertEquals(comics.absolutePath, opened())
    }

    @Test
    fun browseOpensAtTheCustomLocation() {
        prefs.lastPath = File(root, "Last").apply { mkdirs() }.absolutePath
        val custom = File(root, "Custom").apply { mkdirs() }
        prefs.setStartupFolder(custom.absolutePath)
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(custom.absolutePath, activity.crumbPaths().last())
    }

    @Test
    fun browseOpensAtTheFirstFavoriteFolder() {
        prefs.lastPath = File(root, "Last").apply { mkdirs() }.absolutePath
        val library = Library(ApplicationProvider.getApplicationContext())
        val book = File(root, "a.cbz").apply { createNewFile() }
        val beta = File(root, "Beta").apply { mkdirs() }
        val alpha = File(root, "Alpha").apply { mkdirs() }
        listOf(book, beta, alpha).forEach { library.toggleFavorite(it) }
        prefs.groupFavorites = false
        prefs.startupLocation = StartupLocation.FIRST_FAVORITE
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        // Favorites sort by name, folders first.
        assertEquals(alpha.absolutePath, activity.crumbPaths().last())
    }

    private fun viewIntent(path: String) =
        Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("file").path(path).build())

    @Test
    fun aFolderFromAnotherAppWinsOverTheStartupLocation() {
        prefs.setStartupFolder(File(root, "Custom").apply { mkdirs() }.absolutePath)
        prefs.startupTab = Prefs.TAB_FAVORITES
        val incoming = File(root, "Incoming").apply { mkdirs() }
        val activity = Robolectric.buildActivity(ListActivity::class.java, viewIntent(incoming.absolutePath)).setup().get()
        activity.settle()
        assertEquals(0, activity.tab())
        assertEquals(incoming.absolutePath, activity.crumbPaths().last())
    }

    @Test
    fun aFolderFromAnotherAppOpensByItsCanonicalPath() {
        val incoming = File(root, "Incoming").apply { mkdirs() }
        File(root, "Other").mkdirs()
        val path = File(root, "Other/../Incoming").path
        val activity = Robolectric.buildActivity(ListActivity::class.java, viewIntent(path)).setup().get()
        activity.settle()
        assertEquals(listOf(root.absolutePath, incoming.absolutePath), activity.crumbPaths())
    }

    @Test
    fun aBookFromAnotherAppOpensOnceAcrossARecreate() {
        val book = File(root, "a.cbz").apply { createNewFile() }
        val first = Robolectric.buildActivity(ListActivity::class.java, viewIntent(book.absolutePath)).setup()
        first.get().settle()
        assertEquals(ViewerActivity::class.java.name, shadowOf(first.get()).nextStartedActivity?.component?.className)
        val state = Bundle()
        first.saveInstanceState(state)
        val second = Robolectric.buildActivity(ListActivity::class.java, viewIntent(book.absolutePath)).setup(state)
        second.get().settle()
        assertNull(shadowOf(second.get()).nextStartedActivity)
    }

    @Test
    fun aBookThisAppSharedOpensWhereItIsAndOnlyFromStorage() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val book = File(root, "b.cbz").apply { writeBytes(ByteArray(10)) }
        val own = Intent(Intent.ACTION_VIEW, BookUris.of(context, book.absolutePath))
        val activity = Robolectric.buildActivity(ListActivity::class.java, own).setup().get()
        activity.settle()
        assertEquals(ViewerActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
        // Never copied in, as other apps' content is.
        assertFalse(File(context.cacheDir, "incoming").exists())

        val private = File(context.filesDir, "c.cbz").apply { writeBytes(ByteArray(10)) }
        val issued = Intent(Intent.ACTION_VIEW, BookUris.of(context, private.absolutePath))
        val other = Robolectric.buildActivity(ListActivity::class.java, issued).setup().get()
        other.settle()
        assertNull(shadowOf(other).nextStartedActivity)

        // A URI of ours this app never issued opens nothing, even for a book in storage.
        val made = android.net.Uri.parse("content://${BookUris.authority(context.packageName)}/AAAAAAAAAAAAAAAAAAAAAA/b.cbz")
        val third = Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, made)).setup().get()
        third.settle()
        assertNull(shadowOf(third).nextStartedActivity)
        assertFalse(File(context.cacheDir, "incoming").exists())
    }

    @Test
    fun aRecreateKeepsTheTabAndFolder() {
        val dir = File(root, "Kept").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        prefs.startupTab = Prefs.TAB_FAVORITES
        val first = Robolectric.buildActivity(ListActivity::class.java).setup()
        first.get().settle()
        first.get().findViewById<TabLayout>(R.id.tabs).getTabAt(3)!!.select()
        first.get().settle()
        val state = Bundle()
        first.saveInstanceState(state)
        val second = Robolectric.buildActivity(ListActivity::class.java).setup(state)
        second.get().settle()
        assertEquals(3, second.get().tab())
    }

    private fun access(given: Boolean) {
        val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        if (given) app.grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE) else app.denyPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** The library made anew from [state], as after a rotation or once Android stopped the app. */
    private fun again(state: Bundle?, intent: Intent = Intent()): ActivityController<ListActivity> =
        Robolectric.buildActivity(ListActivity::class.java, intent).let { if (state == null) it.setup() else it.setup(state) }

    private fun ActivityController<ListActivity>.saved() = Bundle().also { saveInstanceState(it) }

    /** Android's own screen for all files access is often left turned, which makes the library anew before it has access. */
    @Test
    fun whatWaitsForAccessSurvivesARotation() {
        val kept = File(root, "Kept").apply { mkdirs() }
        prefs.lastPath = kept.absolutePath
        val first = again(null)
        first.get().settle()
        first.get().findViewById<TabLayout>(R.id.tabs).getTabAt(3)!!.select()
        first.get().settle()
        val state = first.saved()

        prefs.lastPath = File(root, "Other").apply { mkdirs() }.absolutePath
        access(false)
        val waiting = again(state)
        waiting.get().answer(PackageManager.PERMISSION_DENIED)
        waiting.get().assertNoAccessShown()
        val turned = waiting.saved()
        access(true)
        val back = again(turned).get()
        back.settle()
        assertEquals(3, back.tab())
        back.findViewById<TabLayout>(R.id.tabs).getTabAt(0)!!.select()
        back.settle()
        assertEquals(kept.absolutePath, back.crumbPaths().last())
    }

    @Test
    fun theStartupTabStillOpensWhenTurnedBeforeAccess() {
        prefs.startupTab = Prefs.TAB_FAVORITES
        access(false)
        val turned = again(null).saved()
        access(true)
        val activity = again(turned).get()
        activity.settle()
        assertEquals(1, activity.tab())
    }

    /** Without access Android shows no file: a book or folder handed in is looked at once it is given. */
    @Test
    fun whatAnotherAppHandsInByPathOpensOnceAccessIsGiven() {
        val folder = File(root, "Incoming")
        val book = File(root, "a.cbz")
        access(false)
        val books = again(null, viewIntent(book.absolutePath))
        val turned = again(books.saved(), viewIntent(book.absolutePath))
        val folders = again(null, viewIntent(folder.absolutePath))
        folder.mkdirs()
        book.createNewFile()
        access(true)
        turned.pause().resume()
        turned.get().settle()
        assertEquals(book.canonicalPath, turned.get().opened().single().getStringExtra(ViewerActivity.EXTRA_PATH))
        folders.pause().resume()
        folders.get().settle()
        assertEquals(0, folders.get().tab())
        assertEquals(folder.absolutePath, folders.get().crumbPaths().last())
    }

    @Test
    fun aBookHandedInWhileAccessIsAwaitedOpensOnceGiven() {
        val book = File(root, "a.cbz")
        access(false)
        val library = again(null)
        library.newIntent(viewIntent(book.absolutePath))
        book.createNewFile()
        access(true)
        library.pause().resume()
        library.get().settle()
        assertEquals(book.canonicalPath, library.get().opened().single().getStringExtra(ViewerActivity.EXTRA_PATH))
        library.pause().resume()
        library.get().settle()
        assertEquals("once", emptyList<Intent>(), library.get().opened())
    }

    /** As from the launcher, or the theme's image to be adjusted. */
    @Test
    fun aBookThatWaitsForAccessOpensThoughTheLibraryIsBroughtForwardMeanwhile() {
        val book = File(root, "a.cbz")
        access(false)
        val library = again(null, viewIntent(book.absolutePath))
        library.newIntent(Intent(Intent.ACTION_MAIN))
        val turned = again(library.saved(), Intent(Intent.ACTION_MAIN))
        book.createNewFile()
        access(true)
        for (screen in listOf(library, turned)) {
            screen.pause().resume()
            screen.get().settle()
            assertEquals(book.canonicalPath, screen.get().opened().single().getStringExtra(ViewerActivity.EXTRA_PATH))
        }
    }

    @Test
    fun aBookThisAppSharedOpensOnceAccessIsGiven() {
        val book = File(root, "b.cbz")
        val own = BookUris.of(ApplicationProvider.getApplicationContext(), book.absolutePath)
        access(false)
        val library = again(null, Intent(Intent.ACTION_VIEW, own))
        assertEquals(emptyList<Intent>(), library.get().opened())
        book.createNewFile()
        access(true)
        library.pause().resume()
        library.get().settle()
        assertEquals(book.canonicalPath, library.get().opened().single().getStringExtra(ViewerActivity.EXTRA_PATH))
    }

    /** The copy being made of a book handed in as content; null once it is opened. */
    private fun ListActivity.copying() = ViewModelProvider(this)[IncomingCopy::class.java].copy

    @Test
    fun aBookHandedInAsContentTakesThePlaceOfOneThatWaitsAndOpensOnce() {
        val uri = Uri.parse("content://elsewhere.documents/document/b.cbz")
        shadowOf(ApplicationProvider.getApplicationContext<Application>().contentResolver).registerInputStreamSupplier(uri) { ByteArray(10).inputStream() }
        val waits = File(root, "a.cbz")
        access(false)
        val library = again(null, viewIntent(waits.absolutePath))
        library.newIntent(Intent(Intent.ACTION_VIEW, uri))
        idleUntil("the copy opened") { library.get().copying() == null }
        assertEquals(ViewerActivity::class.java.name, library.get().opened().single().component?.className)
        waits.createNewFile()
        access(true)
        library.pause().resume()
        library.get().settle()
        idleUntil("no copy being made") { library.get().copying() == null }
        assertEquals("once", emptyList<Intent>(), library.get().opened())
    }
}
