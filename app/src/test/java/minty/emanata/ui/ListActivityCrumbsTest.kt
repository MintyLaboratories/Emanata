package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoot
import minty.emanata.data.StorageRoots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityCrumbsTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        root = Environment.getExternalStorageDirectory()
        File(root, "attic/Comics").mkdirs()
        Prefs(context).lastPath = File(root, "attic/Comics").absolutePath
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet: the startup location is worked out, and folders listed, on the IO pool. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    private fun CrumbBar.row(): LinearLayout = children.filterIsInstance<HorizontalScrollView>().single().getChildAt(0) as LinearLayout

    /** Taps the app icon crumb, then the location named [name] in the picker it opens. */
    private fun pickLocation(activity: ListActivity, name: String) {
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        bar.locationsButton.performClick()
        activity.settle()
        assertTrue(activity.locations?.isShowing == true)
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        val row = (0 until list.childCount).map { list.getChildAt(it) }
            .first { it.findViewById<TextView>(R.id.location_name).text == name }
        row.performClick()
        activity.settle()
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun crumbsNameTheRootAndNavigate() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        assertEquals(listOf("Device", "attic", "Comics"), bar.crumbs.map { it.label })

        // Separator, "Device", separator, "attic", separator, "Comics".
        val parent = bar.row().getChildAt(3) as TextView
        assertEquals("attic", parent.text)
        parent.performClick()
        activity.settle()
        // The folder left stays as a forward crumb.
        assertEquals(listOf("Device", "attic", "Comics"), bar.crumbs.map { it.label })
        assertEquals(1, bar.currentIndex)

        pickLocation(activity, "Device")
        assertEquals(root.absolutePath, bar.crumbs[bar.currentIndex].path)
        assertEquals(0, bar.currentIndex)
    }

    private fun titles(activity: ListActivity): List<String> {
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 20000)
        return (0 until recycler.childCount).mapNotNull { recycler.getChildAt(it).findViewById<TitleView>(R.id.title)?.text?.toString() }
    }

    /** The folder for converted books: another name on screen, the place of its own, and only that one folder. */
    @Test
    fun theConvertedFolderIsShownAsConvertedWhereItsNameSorts() {
        val shelf = File(root, "attic/Comics")
        listOf("!Converted/!Converted", "Alpha", "Zulu").forEach { File(shelf, it).mkdirs() }
        val context = ApplicationProvider.getApplicationContext<Application>()
        Prefs(context).outputLocation = shelf.absolutePath
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(listOf("Converted", "Alpha", "Zulu"), titles(activity))
        activity.findViewById<RecyclerView>(R.id.recycler).getChildAt(0).performClick()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        assertEquals(listOf("Device", "attic", "Comics", "Converted"), bar.crumbs.map { it.label })
        assertEquals("Converted", activity.supportActionBar?.title.toString())
        assertEquals(listOf("!Converted"), titles(activity))
        // Another output location: the folder has its own name again, at once.
        Prefs(context).outputLocation = null
        bar.onCrumbClick?.invoke(bar.crumbs[2])
        activity.settle()
        activity.refreshRoots()
        activity.settle()
        assertEquals(listOf("!Converted", "Alpha", "Zulu"), titles(activity))
    }

    @Test
    fun rootCrumbNavigatesToTheRoot() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        val rootCrumb = bar.row().getChildAt(1) as TextView
        assertEquals("Device", rootCrumb.text.toString())
        rootCrumb.performClick()
        activity.settle()
        assertEquals(0, bar.currentIndex)
        assertEquals(root.absolutePath, bar.crumbs[0].path)
        assertTrue(activity.locations?.isShowing != true)
    }

    @Test
    fun appIconCrumbOpensTheLocationPicker() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val icon = activity.findViewById<CrumbBar>(R.id.pathbar).locationsButton
        assertNotNull(icon.drawable)
        assertEquals(activity.getString(R.string.choose_root), icon.contentDescription)
        icon.performClick()
        activity.settle()
        assertEquals(listOf("Device"), activity.locations?.shownRoots?.map { it.name })
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        // The current location is highlighted.
        assertTrue(list.getChildAt(0).isActivated)
    }

    @Test
    fun locationPickerSurvivesRotation() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        controller.get().findViewById<CrumbBar>(R.id.pathbar).locationsButton.performClick()
        controller.get().settle()
        controller.recreate()
        controller.get().settle()
        val sheet = controller.get().locations
        assertTrue(sheet?.isShowing == true)
        assertEquals(listOf("Device"), sheet?.shownRoots?.map { it.name })
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        // Still highlighted, and picking from the rebuilt sheet reaches the new activity.
        assertTrue(list.getChildAt(0).isActivated)
        list.getChildAt(0).performClick()
        controller.get().settle()
        assertEquals(root.absolutePath, controller.get().findViewById<CrumbBar>(R.id.pathbar).let { it.crumbs[it.currentIndex].path })
    }

    /** The current folder, and a little of what is past it, in view of a path wider than its bar, either way the language runs. */
    private fun currentCrumbInView() {
        val deep = File(root, (1..20).joinToString("/") { "Shelf $it" }).apply { mkdirs() }
        Prefs(ApplicationProvider.getApplicationContext()).lastPath = deep.absolutePath
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        fun check(what: String) {
            val scroll = bar.row().parent as HorizontalScrollView
            idleUntil("the crumbs laid out") { bar.row().width > scroll.width && scroll.width > 0 }
            val current = bar.row().children.first { (it as TextView).text == bar.crumbs[bar.currentIndex].label }
            val left = current.left - scroll.scrollX
            assertTrue("$what at $left, ${current.width} of ${scroll.width}", left >= 0 && left + current.width <= scroll.width)
        }
        check("the last")
        bar.onCrumbClick!!(bar.crumbs[8])
        activity.settle()
        assertEquals(8, bar.currentIndex)
        check("one in the middle")
    }

    @Test
    @Config(qualifiers = "w600dp-h960dp")
    fun theCurrentFolderShowsInALongPath() = currentCrumbInView()

    @Test
    @Config(qualifiers = "ar-ldrtl-w600dp-h960dp")
    fun theCurrentFolderShowsInALongPathRightToLeft() = currentCrumbInView()

    /** A tap on "…" in a narrow window shows the path from its start, either way the language runs. */
    private fun startInViewOnceAsked() {
        val deep = File(root, (1..20).joinToString("/") { "Shelf $it" }).apply { mkdirs() }
        Prefs(ApplicationProvider.getApplicationContext()).lastPath = deep.absolutePath
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        val scroll = bar.row().parent as HorizontalScrollView
        val more = bar.findViewById<View>(R.id.crumbs_more)
        idleUntil("crumbs left out") { more.isShown && scroll.width > 0 }
        more.performClick()
        idleUntil("the whole path laid out") { bar.row().width > scroll.width }
        shadowOf(Looper.getMainLooper()).idle()
        fun inView(at: Int): Boolean {
            val crumb = bar.row().children.first { (it as TextView).text == bar.crumbs[at].label }
            return crumb.left >= scroll.scrollX && crumb.right <= scroll.scrollX + scroll.width
        }
        assertTrue("at ${scroll.scrollX}", inView(0))
        assertFalse(inView(bar.currentIndex))
        // Scrolled on, it stays there when laid out again.
        val middle = (bar.row().width - scroll.width) / 2
        scroll.scrollTo(middle, 0)
        scroll.requestLayout()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(middle, scroll.scrollX)
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp")
    fun theCrumbsLeftOutShowFromTheStart() = startInViewOnceAsked()

    @Test
    @Config(qualifiers = "ar-ldrtl-w360dp-h780dp")
    fun theCrumbsLeftOutShowFromTheStartRightToLeft() = startInViewOnceAsked()

    @Test
    fun forwardCrumbsReopenAndDropOnAnotherFolder() {
        File(root, "attic/Other").mkdirs()
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        pickLocation(activity, "Device")
        assertEquals(listOf("Device", "attic", "Comics"), bar.crumbs.map { it.label })

        // Separator, "Device", separator, "attic", separator, gray "Comics".
        (bar.row().getChildAt(5) as TextView).performClick()
        activity.settle()
        assertEquals(2, bar.currentIndex)

        (bar.row().getChildAt(3) as TextView).performClick()
        activity.settle()
        assertEquals(1, bar.currentIndex)
        // Opening a folder off the trail drops it.
        val crumbClick = bar.onCrumbClick!!
        crumbClick(minty.emanata.data.Crumb("Other", File(root, "attic/Other").absolutePath, false))
        activity.settle()
        assertEquals(listOf("Device", "attic", "Other"), bar.crumbs.map { it.label })
        assertEquals(2, bar.currentIndex)
    }

    @Test
    fun aForwardCrumbToAFolderNowGoneOpensItsNearestParentAndDropsThePastCrumbs() {
        File(root, "attic/Comics/Series/Volume").mkdirs()
        Prefs(ApplicationProvider.getApplicationContext()).lastPath = File(root, "attic/Comics/Series/Volume").absolutePath
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        pickLocation(activity, "Device")
        assertEquals(listOf("Device", "attic", "Comics", "Series", "Volume"), bar.crumbs.map { it.label })

        File(root, "attic/Comics/Series").deleteRecursively()
        // Separator, "Device", separator, "attic", separator, "Comics", separator, gray "Series".
        (bar.row().getChildAt(7) as TextView).performClick()
        activity.settle()
        assertEquals(listOf("Device", "attic", "Comics"), bar.crumbs.map { it.label })
        assertEquals(2, bar.currentIndex)
        assertEquals(activity.getString(R.string.folder_gone), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aStartupFolderNowGoneOpensItsNearestParent() {
        Prefs(ApplicationProvider.getApplicationContext()).lastPath = File(root, "attic/Comics/Gone/Deeper").absolutePath
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        assertEquals(listOf("Device", "attic", "Comics"), bar.crumbs.map { it.label })
        assertEquals(2, bar.currentIndex)
        assertEquals(activity.getString(R.string.folder_gone), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aDrivePluggedInOpensTheLocationPickerWithItHighlighted() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        val activity = controller.get()
        val roots = StorageRoots.list(activity)
        val usb = StorageRoot(File(root.parentFile, "1A2B-3C4D").absolutePath, "Drive A", StorageRoot.Kind.USB)
        activity.refreshRoots(roots + usb)
        activity.settle()
        assertEquals(listOf("Device", "Drive A"), activity.locations?.shownRoots?.map { it.name })
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        assertFalse(list.getChildAt(0).isActivated)
        assertTrue(list.getChildAt(1).isActivated)
        // Said by screen readers.
        assertFalse(list.getChildAt(0).isSelected)
        assertTrue(list.getChildAt(1).isSelected)
    }

    @Test
    @Config(qualifiers = "w780dp-h360dp-land-xhdpi")
    fun moreLocationsThanFitScroll() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        val activity = controller.get()
        val drives = (1..5).map { StorageRoot(File(root.parentFile, "1A2B-000$it").absolutePath, "Drive $it", StorageRoot.Kind.USB) }
        activity.refreshRoots(StorageRoots.list(activity) + drives)
        activity.settle()
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        val scroll = list.parent as View
        idleUntil("the sheet laid out") { scroll.height > 0 }
        // Each drive and "Add location…" at its full height, reached by scrolling.
        val rows = (0 until list.childCount).map { list.getChildAt(it) }
        assertEquals(7, rows.size)
        assertTrue(rows.map { it.height }.toString(), rows.all { it.height >= it.minimumHeight && it.height > 0 })
        assertTrue(scroll.canScrollVertically(1))
        scroll.scrollBy(0, list.height)
        assertTrue(list.height - scroll.scrollY <= scroll.height)
    }

    @Test
    fun aDrivePluggedInWhileAwayOpensTheLocationPickerOnReturn() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        val activity = controller.get()
        val usb = StorageRoot(File(root.parentFile, "1A2B-3C4D").absolutePath, "Drive A", StorageRoot.Kind.USB)
        val mounted = StorageRoots.list(activity) + usb
        activity.listRoots = { mounted }
        controller.pause().stop()
        activity.refreshRoots()
        activity.settle()
        assertTrue(activity.locations?.isShowing != true)
        controller.start().resume()
        activity.settle()
        assertTrue(activity.locations?.isShowing == true)
        val list = ShadowDialog.getLatestDialog().findViewById<LinearLayout>(R.id.locations_list)
        assertTrue(list.getChildAt(1).isActivated)
    }

    /** Tells the app that a volume was mounted or pulled out, as the system does. */
    private fun volumesChange(activity: ListActivity) {
        activity.sendBroadcast(Intent(Intent.ACTION_MEDIA_MOUNTED, Uri.parse("file:///storage/5E6F-7A8B")))
        activity.settle()
    }

    @Test
    fun aPulledDriveIsToldOnceByTheLibraryAndAPickerOverItAndAgainNextTime() {
        val scans = File(root.parentFile, "5E6F-7A8B/Scans").apply { mkdirs() }
        val usb = StorageRoot(scans.parentFile!!.absolutePath, "Drive B", StorageRoot.Kind.USB)
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val device = StorageRoots.list(activity)
        var mounted = device + usb
        activity.listRoots = { mounted }
        volumesChange(activity)
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        fun browseDrive() {
            bar.onCrumbClick!!(minty.emanata.data.Crumb("Scans", scans.absolutePath, false))
            activity.settle()
            assertEquals(listOf("Drive B", "Scans"), bar.crumbs.map { it.label })
        }
        browseDrive()
        val picker = FolderPicker(activity, activity.lifecycleScope, listRoots = { mounted }) {}
        picker.browseFrom(scans.absolutePath)
        idleUntil("the picker on the drive") { picker.browser!!.shown?.name == "Scans" }

        ShadowToast.reset()
        mounted = device
        volumesChange(activity)
        idleUntil("the picker at Storage") { picker.browser!!.shown?.absolutePath == root.absolutePath }
        assertEquals("Drive B was removed", ShadowToast.getTextOfLatestToast())
        assertEquals("told once", 1, ShadowToast.shownToastCount())
        picker.browser!!.close()

        mounted = device + usb
        volumesChange(activity)
        browseDrive()
        mounted = device
        volumesChange(activity)
        assertEquals("told again after it was back", 2, ShadowToast.shownToastCount())
        assertEquals("Drive B was removed", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aDrivePulledOutBeforeTheReturnOpensNothing() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        val activity = controller.get()
        val usb = StorageRoot(File(root.parentFile, "1A2B-3C4D").absolutePath, "Drive A", StorageRoot.Kind.USB)
        controller.pause().stop()
        activity.refreshRoots(StorageRoots.list(activity) + usb)
        activity.refreshRoots(StorageRoots.list(activity))
        controller.start().resume()
        activity.settle()
        assertTrue(activity.locations?.isShowing != true)
    }

    @Test
    fun backStopsAtTheRoot() {
        Prefs(ApplicationProvider.getApplicationContext()).lastPath = root.absolutePath
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        @Suppress("DEPRECATION")
        controller.get().onBackPressed()
        controller.get().settle()
        assertTrue(controller.get().isFinishing)
        assertEquals(listOf("Device"), controller.get().findViewById<CrumbBar>(R.id.pathbar).crumbs.map { it.label })
    }
}
