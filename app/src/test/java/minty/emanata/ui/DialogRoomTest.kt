package minty.emanata.ui

import android.app.Application
import android.graphics.Rect
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import minty.emanata.files.FileWork
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** Dialogs with a message and a view of their own keep their buttons whole on tablets and phones, at any text size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DialogRoomTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs

    /** The file operations of the screen open. */
    private lateinit var actions: FileActions

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        FileWork.reset()
        prefs = Prefs(context)
    }

    /** How much of the height of [view] shows within [root], in pixels. */
    private fun shown(view: View, root: View): Int {
        val rect = Rect(0, 0, view.width, view.height)
        var v = view
        while (v !== root) {
            val parent = v.parent as ViewGroup
            rect.offset(v.left - parent.scrollX, v.top - parent.scrollY)
            if (!rect.intersect(0, 0, parent.width, parent.height)) return 0
            v = parent
        }
        return rect.height()
    }

    /**
     * The dialog [open] shows on each screen and text size: fails with those whose first button is
     * not whole, or whose view [reach] can't be scrolled to whole, at a finger's height.
     */
    private fun <A : AppCompatActivity> everywhere(screen: Class<A>, reach: Int? = null, open: (A) -> Unit) {
        val cut = ArrayList<String>()
        for (size in SIZES) for (scale in SCALES) {
            RuntimeEnvironment.setQualifiers(size)
            RuntimeEnvironment.setFontScale(scale)
            val controller = Robolectric.buildActivity(screen).create()
            val activity = controller.get()
            actions = FileActions(activity, Library(context), prefs, { "Device" }, {}, {})
            controller.start().postCreate(null).resume().visible()
            val before = ShadowDialog.getLatestDialog()
            open(activity)
            idleUntil("the dialog shown") { ShadowDialog.getLatestDialog().let { it !== before && it?.isShowing == true } }
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val root = dialog.window!!.decorView
            val screenSize = activity.resources.displayMetrics
            root.measure(MeasureSpec.makeMeasureSpec(screenSize.widthPixels, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(screenSize.heightPixels, MeasureSpec.AT_MOST))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val visible = shown(button, root)
            if (button.height == 0 || visible < button.height) cut += "$size, text $scale: $visible of ${button.height} px"
            if (reach != null) {
                val view = dialog.findViewById<View>(reach)!!
                view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
                val least = (48 * screenSize.density).toInt()
                val there = shown(view, root)
                if (view.height < least || there < view.height) cut += "$size, text $scale: scrolled to $there of ${view.height} px, at least $least"
            }
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
        assertEquals(cut.joinToString("\n"), 0, cut.size)
    }

    private val book by lazy { File(tmp.root, "Book.cbz").apply { writeBytes(Fixtures.zipBytes(Fixtures.entry("01.jpg", ByteArray(500) { 1 }))) } }

    @Test
    fun upscale() {
        for (simple in listOf(true, false)) {
            prefs.keepSimple = simple
            everywhere(AboutActivity::class.java) { actions.upscale(listOf(book.absolutePath), emptyList()) }
        }
    }

    @Test
    fun compactMakeCompatibleAndRepack() {
        for (how in listOf(FileJobs.Rebuild.COMPACT, FileJobs.Rebuild.COMPATIBLE, FileJobs.Rebuild.REPACK)) {
            everywhere(AboutActivity::class.java) { actions.rebuild(listOf(book.absolutePath), how) }
        }
    }

    @Test
    fun pack() {
        val folder = tmp.newFolder("Pages").apply { File(this, "01.jpg").writeBytes(ByteArray(500)) }
        everywhere(AboutActivity::class.java) { actions.pack(listOf(folder), compacted = true) }
    }

    @Test
    fun searchSites() {
        prefs.searchSites = SearchSites((1..12).map { SearchSite("Site $it", "https://site$it.example/{q}") })
        everywhere(AboutActivity::class.java) { SearchSitesDialog.show(it, prefs) }
    }

    @Test
    fun searchSiteForm() = everywhere(AboutActivity::class.java, reach = R.id.search_site_series_only) { SearchSitesDialog.editor(it, prefs, 0) {} }

    @Test
    fun viewRingOptions() = everywhere(AboutActivity::class.java) { RingOptionsDialog.show(it, prefs) }

    @Test
    fun clearLibraryData() = everywhere(SettingsActivity::class.java) { activity ->
        idleUntil("the settings listed") { activity.supportFragmentManager.findFragmentById(R.id.settings_container) != null }
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        fragment.findPreference<androidx.preference.Preference>("pref_clear_library")!!.let { it.onPreferenceClickListener!!.onPreferenceClick(it) }
    }

    private companion object {
        /** A tablet on its side, phones upright and on their side, and a small phone. */
        val SIZES = listOf("w1280dp-h800dp-land-xhdpi", "w411dp-h891dp-port-420dpi", "w891dp-h411dp-land-420dpi", "w360dp-h640dp-port-xhdpi")
        val SCALES = listOf(1f, 1.3f, 2f)
    }
}
