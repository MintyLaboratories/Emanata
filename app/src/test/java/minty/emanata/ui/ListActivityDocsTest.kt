package minty.emanata.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Environment
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.snackbar.Snackbar
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.StorageRoot
import minty.emanata.net.AesGcmBox
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.DocTree
import minty.emanata.net.FolderDocsProvider
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.ShareKind
import minty.emanata.net.ShareSpeed
import minty.emanata.net.ShareStore
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/** Folders other apps serve, added from the location picker through the system's folder picker and browsed as shares. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityDocsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var provider: FolderDocsProvider

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        val device = Environment.getExternalStorageDirectory()
        File(device, "attic").mkdirs()
        Prefs(context).lastPath = File(device, "attic").absolutePath
        val dir = tmp.newFolder("Comics")
        File(dir, "Series").mkdirs()
        File(dir, "Series/001.cbz").writeBytes(ByteArray(10))
        File(dir, "Loose.cbz").writeBytes(ByteArray(10))
        provider = FolderDocsProvider.serve(dir)
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        Remotes.init(context)
        Remotes.connector = Remotes::connect
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private lateinit var shown: ListActivity

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false } &&
            locations?.spaceJobs?.none { !it.isCompleted } != false &&
            (findViewById<RecyclerView>(R.id.recycler).adapter as? BookAdapter)?.coversBusy != true

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also {
        shown = it
        idle()
    }

    private fun idle() = idleUntil("the library screen quiet") { shown.quiet() }

    private fun sheetList(): LinearLayout =
        ShadowDialog.getShownDialogs().last { it.isShowing && it.findViewById<View>(R.id.locations_list) != null }.findViewById(R.id.locations_list)

    private fun openSheet(activity: ListActivity) {
        activity.findViewById<CrumbBar>(R.id.pathbar).locationsButton.performClick()
        idle()
    }

    private fun row(name: String): View {
        val list = sheetList()
        return (0 until list.childCount).map { list.getChildAt(it) }
            .first { it.findViewById<TextView>(R.id.location_name).text == name }
    }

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

    /** Taps "Add location…" and picks [kind] from what it offers. */
    private fun addLocation(kind: Int) {
        sheetList().findViewById<View>(R.id.location_add).performClick()
        idle()
        val offer = ShadowDialog.getLatestDialog() as AlertDialog
        val labels = (0 until offer.listView.adapter.count).map { offer.listView.adapter.getItem(it).toString() }
        // The Internet Archive is offered while it is not there.
        val archive = listOf("Internet Archive").filter { ShareStore(context).get(ArchiveAddress.ID) == null }
        assertEquals(listOf("Network share…", "From another app…") + archive + "OPDS catalog…", labels)
        val at = labels.indexOf(context.getString(kind))
        offer.listView.performItemClick(null, at, at.toLong())
        idle()
    }

    /** Adds a folder from another app and answers the system's folder picker with the provider's folder. */
    private fun addFromAnotherApp(activity: ListActivity) {
        openSheet(activity)
        addLocation(R.string.docs_add)
        idle()
        val asked = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, asked.intent.action)
        shadowOf(activity).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(provider.treeUri()))
    }

    private fun held(): List<String> = context.contentResolver.persistedUriPermissions.map { it.uri.toString() }

    /** Long-presses the row [name] and picks [label] from its menu. */
    private fun menuPick(name: String, label: Int) {
        row(name).performLongClick()
        idle()
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        val labels = (0 until menu.listView.adapter.count).map { menu.listView.adapter.getItem(it).toString() }
        val at = labels.indexOf(shown.getString(label))
        menu.listView.performItemClick(null, at, at.toLong())
        idle()
    }

    @Test
    fun aFolderPickedInTheSystemPickerIsALocationBrowsedLikeAShare() {
        val activity = launch()
        addFromAnotherApp(activity)
        idleUntil("the folder added") { activity.locations?.shownRoots?.any { it.name == "Comics" } == true }
        idle()
        val share = ShareStore(context).all().single()
        assertEquals(ShareKind.DOCUMENTS, share.kind)
        assertEquals(DocTree(provider.treeUri().toString()), share.path)
        assertEquals("the access is kept across restarts", listOf(provider.treeUri().toString()), held())
        assertEquals(
            R.drawable.ic_apps,
            shadowOf((row("Comics").findViewById<ImageView>(R.id.location_icon)).drawable).createdFromResId
        )

        row("Comics").performClick()
        idle()
        val bar = activity.findViewById<CrumbBar>(R.id.pathbar)
        assertEquals(listOf("Comics"), bar.crumbs.map { it.label })
        assertEquals(listOf("Loose.cbz", "Series"), rows(activity.findViewById(R.id.recycler)).sorted())

        // Picking the same folder again adds no second location.
        addFromAnotherApp(activity)
        idleUntil("the picker answered") { activity.locations?.shownRoots?.count { it.name == "Comics" } == 1 }
        idle()
        assertEquals(1, ShareStore(context).all().size)
    }

    @Test
    fun theInternetArchiveIsAddedOnceAndCanOnlyBeRemoved() {
        val asked = AtomicInteger()
        Remotes.connector = { asked.incrementAndGet(); throw RemoteException(RemoteException.Reason.UNREACHABLE) }
        val activity = launch()
        openSheet(activity)
        addLocation(R.string.catalog_archive)
        idleUntil("the Internet Archive added") { activity.locations?.shownRoots?.any { it.kind == StorageRoot.Kind.CATALOG } == true }
        idle()
        assertEquals(Share(ArchiveAddress.ID, "Internet Archive", ArchiveAddress, "", "", speed = ShareSpeed.FAST), ShareStore(context).all().single())
        val row = row("Internet Archive")
        assertEquals(R.drawable.ic_archive_org, shadowOf(row.findViewById<ImageView>(R.id.location_icon).drawable).createdFromResId)
        assertEquals("no free space is asked", View.GONE, row.findViewById<View>(R.id.location_detail).visibility)
        assertEquals("nothing is asked of it until it is opened", 0, asked.get())

        // Offered no more, and opened on its own screen, the library staying where it was.
        addLocationOffers(listOf("Network share…", "From another app…", "OPDS catalog…"))
        val last = Prefs(context).lastPath
        row("Internet Archive").performClick()
        idle()
        assertEquals(CatalogActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        assertEquals(last, Prefs(context).lastPath)

        openSheet(activity)
        row("Internet Archive").performLongClick()
        idle()
        val menu = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(listOf("Remove"), (0 until menu.listView.adapter.count).map { menu.listView.adapter.getItem(it).toString() })
        menu.listView.performItemClick(null, 0, 0)
        idle()
        val sure = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Remove online catalog?", sure.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        sure.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("it removed") { ShareStore(context).all().isEmpty() }
        idle()
    }

    @Test
    fun anOpdsCatalogIsAddedEditedAndRemoved() {
        val asked = AtomicInteger()
        Remotes.connector = { asked.incrementAndGet(); throw RemoteException(RemoteException.Reason.UNREACHABLE) }
        val activity = launch()
        openSheet(activity)
        addLocation(R.string.opds_add)
        val form = CatalogDialog.find(activity)!!.dialog as AlertDialog
        form.findViewById<TextView>(R.id.catalog_address)!!.text = "https://books.example/opds/v1.2/catalog?key=abcd1234"
        form.findViewById<TextView>(R.id.catalog_user)!!.text = "ann"
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the catalog added") { activity.locations?.shownRoots?.any { it.kind == StorageRoot.Kind.CATALOG } == true }
        idle()
        val share = ShareStore(context).all().single()
        assertEquals(Triple("books.example", ShareKind.OPDS, ShareSpeed.FAST), Triple(share.name, share.kind, share.speed))
        assertEquals("ann" to "/opds/v1.2/catalog?key=abcd1234", share.user to (share.path as OpdsAddress).feed)
        assertEquals("nothing is asked of it until it is opened", 0, asked.get())
        val row = row("books.example")
        assertEquals(R.drawable.ic_public, shadowOf(row.findViewById<ImageView>(R.id.location_icon).drawable).createdFromResId)
        assertEquals(View.GONE, row.findViewById<View>(R.id.location_detail).visibility)
        menuPick("books.example", R.string.share_edit)
        assertEquals("ann", (CatalogDialog.find(activity)!!.dialog as AlertDialog).findViewById<TextView>(R.id.catalog_user)!!.text.toString())
        CatalogDialog.find(activity)!!.dismiss()
        idle()
        // As after a restore on another device.
        ShareStore(context).remove(share.id)
        ShareStore(context).put(share.copy(path = share.path.copy(feed = null)))
        activity.onSharesChanged()
        idle()
        assertEquals("Address to be entered again", row("books.example").findViewById<TextView>(R.id.location_detail).takeIf { it.visibility == View.VISIBLE }?.text)
        menuPick("books.example", R.string.share_remove)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("it removed") { ShareStore(context).all().isEmpty() }
        idle()
    }

    /** Opens "Add location…" and closes it: it offers [labels]. */
    private fun addLocationOffers(labels: List<String>) {
        sheetList().findViewById<View>(R.id.location_add).performClick()
        idle()
        val offer = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(labels, (0 until offer.listView.adapter.count).map { offer.listView.adapter.getItem(it).toString() })
        offer.dismiss()
    }

    @Test
    fun anEditRenamesItAndKeepsItsFolder() {
        val activity = launch()
        addFromAnotherApp(activity)
        idleUntil("the folder added") { activity.locations?.shownRoots?.any { it.name == "Comics" } == true }
        idle()
        menuPick("Comics", R.string.share_edit)
        val edit = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.docs_edit_title), edit.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        for (id in listOf(R.id.share_kind, R.id.share_path_layout, R.id.share_user_layout, R.id.share_password_layout)) {
            assertEquals(View.GONE, edit.findViewById<View>(id)!!.visibility)
        }
        edit.findViewById<TextView>(R.id.share_name)!!.text = "Reading"
        edit.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the edit stored") { !edit.isShowing }
        idle()
        val share = ShareStore(context).all().single()
        assertEquals("Reading", share.name)
        assertEquals(DocTree(provider.treeUri().toString()), share.path)

        // A cleared name keeps the one it had.
        if (ShadowDialog.getShownDialogs().none { it.isShowing && it.findViewById<View>(R.id.locations_list) != null }) openSheet(activity)
        menuPick("Reading", R.string.share_edit)
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        again.findViewById<TextView>(R.id.share_name)!!.text = ""
        again.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the edit stored") { !again.isShowing }
        idle()
        assertEquals("Reading", ShareStore(context).all().single().name)
        assertTrue(activity.locations!!.shownRoots.none { it.name.isBlank() })
    }

    @Test
    fun removingItGivesUpTheAccess() {
        val activity = launch()
        addFromAnotherApp(activity)
        idleUntil("the folder added") { activity.locations?.shownRoots?.any { it.name == "Comics" } == true }
        idle()
        menuPick("Comics", R.string.share_remove)
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(R.string.docs_remove_title), confirm.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the folder removed") { activity.locations?.shownRoots?.none { it.name == "Comics" } == true }
        idle()
        assertEquals(emptyList<String>(), ShareStore(context).all().map { it.name })
        assertEquals(emptyList<String>(), held())
    }

    @Test
    fun accessTakenBackSaysToAddItAgain() {
        val activity = launch()
        addFromAnotherApp(activity)
        idleUntil("the folder added") { activity.locations?.shownRoots?.any { it.name == "Comics" } == true }
        idle()
        provider.deny = true
        val expected = activity.getString(R.string.docs_denied_named, "Comics")
        row("Comics").performClick()
        idleUntil("the refusal said") {
            findSnackbarText(activity) == expected || activity.findViewById<TextView>(R.id.empty_text).text.toString() == expected
        }
        idle()
    }

    @Test
    fun aFolderItsAppRefusesDoesNotSayToAddTheLocationAgain() {
        val activity = launch()
        addFromAnotherApp(activity)
        idleUntil("the folder added") { activity.locations?.shownRoots?.any { it.name == "Comics" } == true }
        idle()
        row("Comics").performClick()
        idle()
        provider.refused["Series"] = { SecurityException("Not this one") }
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        assertTrue("Series" in rows(recycler))
        (0 until recycler.childCount).map(recycler::getChildAt)
            .first { row -> row.findViewById<View>(R.id.title).let { (it as? TitleView)?.text ?: (it as? TextView)?.text }?.toString() == "Series" }.performClick()
        val expected = "No access: the app it comes from refused it"
        // A note while what was listed of it before stays shown.
        idleUntil("the refusal said") {
            findSnackbarText(activity) == expected || activity.findViewById<TextView>(R.id.empty_text).text.toString() == expected
        }
        idle()
        val share = ShareStore(context).all().single()
        for ((lasting, texts) in listOf(true to (R.string.docs_denied to R.string.docs_denied_named), false to (R.string.docs_refused to R.string.docs_refused))) {
            val error = RemoteException(RemoteException.Reason.DENIED, lasting = lasting)
            assertEquals(texts, LocationSheet.failureText(error, share) to LocationSheet.failureTextNamed(error, share))
        }
    }

    @Test
    fun withNoSystemPickerItSaysSo() {
        val activity = launch()
        openSheet(activity)
        shadowOf(context).checkActivities(true)
        addLocation(R.string.docs_add)
        idle()
        assertEquals(activity.getString(R.string.docs_no_picker), ShadowToast.getTextOfLatestToast())
        assertTrue(ShareStore(context).all().isEmpty())
    }

    /** The text of the note showing over [activity], if one is. */
    private fun findSnackbarText(activity: ListActivity): String? {
        val root = activity.window.decorView
        val bars = ArrayList<Snackbar.SnackbarLayout>()
        fun walk(v: View) {
            if (v is Snackbar.SnackbarLayout) bars += v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return bars.lastOrNull()?.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()
    }
}
