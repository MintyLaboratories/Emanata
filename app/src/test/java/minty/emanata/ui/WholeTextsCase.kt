package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.Looper
import android.text.Layout
import android.view.ContextThemeWrapper
import android.view.InflateException
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.children
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.BookFactsCache
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.CalibrationProgress
import minty.emanata.reader.Calibrator
import minty.emanata.reader.Fixtures
import minty.emanata.testing.FakeCalibration
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import kotlin.math.ceil

/**
 * The app's screens and dialogs, laid out in each of a test's [looks]: a language, a screen size and
 * a text size. No text of the app may be cut or leave its place, or what else a test looks for ([faults]).
 */
@Config(sdk = [34])
abstract class WholeTextsCase {
    /** A language and a screen as resource [qualifiers], at a font [scale]. */
    protected data class Look(val name: String, val qualifiers: String, val scale: Float = 1f)

    /** What a test looks at, as each may have looks of its own. */
    protected enum class Place { LAYOUTS, SETTINGS, DIALOGS, LISTS, SCREENS, LIBRARY, RING, READER }

    protected abstract fun looks(place: Place): List<Look>

    /** True for a text of the app: names, addresses and what else is the user's may be cut. */
    protected abstract fun fromApp(text: CharSequence): Boolean

    /** What is wrong with the texts under [root]: those that do not show whole. */
    protected open fun faults(root: View): List<String> = cut(root)

    /** What else is wrong with the texts of [pref]. */
    protected open fun wrong(pref: Preference): List<String> = emptyList()

    /** What else is wrong with the bar of [list], in which a book is selected. */
    protected open fun wrongInSelection(list: Activity): List<String> = emptyList()

    protected lateinit var context: Application
    protected lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BookFactsCache.reset()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        prefs.keepSimple = false
        prefs.collapsedSettings = emptySet()
        prefs.resumeMode = ResumeMode.NO
    }

    @After
    fun awaitLeftovers() {
        CalibrationScreenActivity.control = Calibrator
        awaitLeftoverWork()
    }

    protected fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Runs [look] in every look of [place], and fails with all that it finds. */
    protected fun everywhere(place: Place, look: (found: MutableList<String>) -> Unit) {
        val found = ArrayList<String>()
        for (at in looks(place)) {
            RuntimeEnvironment.setQualifiers(at.qualifiers)
            RuntimeEnvironment.setFontScale(at.scale)
            val here = ArrayList<String>()
            look(here)
            // Dialogs shown are kept, with their screens.
            ShadowDialog.reset()
            here.distinct().mapTo(found) { "${at.name}: $it" }
        }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    // ------------------------------------------------------------------ what counts as cut

    private fun named(view: View): String = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault(view.javaClass.simpleName)

    /** The app's texts ([fromApp]) under [root] that do not show whole, or lie outside it. */
    protected fun cut(root: View): List<String> {
        val out = ArrayList<String>()
        fun visit(view: View, scrolls: Boolean) {
            if (view.visibility != View.VISIBLE) return
            if (view is TextView && view !is EditText && fromApp(view.text)) why(view)?.let { out += "${named(view)} $it: ${view.text}" }
            if (view !is ViewGroup) return
            for (child in view.children) {
                if (child.visibility != View.VISIBLE) continue
                val sideways = scrolls || view is HorizontalScrollView || view is RecyclerView
                val outside = child.left < -1 || child.right > view.width + 1
                if (!sideways && outside && holdsText(child)) out += "${named(child)} at ${child.left}..${child.right} of ${view.width} in ${named(view)}"
                visit(child, sideways)
            }
        }
        visit(root, false)
        return out
    }

    private fun holdsText(view: View): Boolean = view.visibility == View.VISIBLE &&
        (view is TextView && fromApp(view.text) || view is ViewGroup && view.children.any(::holdsText))

    /** How [view]'s text is cut; null when all of it shows. */
    private fun why(view: TextView): String? {
        val layout = view.layout ?: return null
        val lines = minOf(layout.lineCount, view.maxLines)
        val wanted = ceil(Layout.getDesiredWidth(view.text, view.paint))
        val room = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
        val high = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
        return when {
            // A text just as wide as its room may be told to end early, by a rounding.
            (0 until lines).any { layout.getEllipsisCount(it) > 0 } && !(lines == 1 && wanted <= room + 1) -> "ends in … ($wanted of $room)"
            layout.lineCount > view.maxLines -> "has ${layout.lineCount} lines, ${view.maxLines} show"
            layout.getLineBottom(lines - 1) > high + 1 -> "is ${layout.getLineBottom(lines - 1)} high, $high show"
            (0 until lines).any { layout.getLineMax(it) > room + 1 } -> "is wider than $room"
            else -> null
        }
    }

    protected fun layOut(view: View, width: Int) {
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, width, view.measuredHeight)
    }

    protected fun <T : Activity> open(type: Class<T>, intent: Intent = Intent(context, type)): T = Robolectric.buildActivity(type, intent).setup().get().also { idle() }

    protected fun dialogs(): List<Dialog> = ShadowDialog.getShownDialogs().filter { it.isShowing }

    protected fun Dialog.look(what: String, found: MutableList<String>) {
        idle()
        (faults(window!!.decorView) + listOfNotNull(lowList(this))).mapTo(found) { "$what: $it" }
        dismiss()
        idle()
    }

    /** That the list [dialog] was built with scrolls although its window could be higher; null when it does not. */
    private fun lowList(dialog: Dialog): String? {
        val list = (dialog as? AlertDialog)?.listView ?: return null
        val window = dialog.window!!.decorView.height
        val screen = list.resources.displayMetrics.heightPixels
        return "the list scrolls in ${list.height}, the window is $window of $screen high".takeIf { window < screen && (list.canScrollVertically(-1) || list.canScrollVertically(1)) }
    }

    // ------------------------------------------------------------------ layouts

    @Test
    fun everyLayoutsOwnTextsShowWhole() = everywhere(Place.LAYOUTS) { found ->
        val activity = open(AboutActivity::class.java)
        val dark = ContextThemeWrapper(activity, R.style.Theme_Emanata_Viewer)
        for (field in R.layout::class.java.fields) {
            val name = field.name
            val holder = FrameLayout(activity)
            val made = listOf<Context>(activity, dark).any { on ->
                holder.removeAllViews()
                try {
                    (if (on === activity) activity.layoutInflater else LayoutInflater.from(activity).cloneInContext(on)).inflate(field.getInt(null), holder, true)
                    true
                } catch (_: InflateException) {
                    false
                }
            }
            if (!made) {
                found += "$name: not inflated"
                continue
            }
            val screen = activity.resources.configuration.screenWidthDp
            val dp = if (name.startsWith("dialog_")) minOf(screen - DIALOG_MARGINS_DP, DIALOG_DP) else screen
            layOut(holder, (dp * activity.resources.displayMetrics.density).toInt())
            faults(holder).mapTo(found) { "$name: $it" }
        }
        activity.finish()
    }

    // ------------------------------------------------------------------ screens

    @Test
    fun everySettingShowsWhole() = everywhere(Place.SETTINGS) { found ->
        val activity = open(SettingsActivity::class.java)
        faults(activity.findViewById(R.id.settings_toolbar)).mapTo(found) { "toolbar: $it" }
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val list = fragment.listView
        val adapter = list.adapter as PreferenceGroupAdapter
        for (i in 0 until adapter.itemCount) {
            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(i))
            adapter.onBindViewHolder(holder, i)
            (fragment as SettingsFragment).showWhole(holder.itemView)
            layOut(holder.itemView, activity.resources.displayMetrics.widthPixels)
            val pref = adapter.getItem(i)!!
            faults(holder.itemView).mapTo(found) { "${pref.key}: $it" }
            wrong(pref).mapTo(found) { "${pref.key}: $it" }
        }
        assertTrue(adapter.itemCount > 80)
        activity.finish()
    }

    @Test
    fun settingsDialogsShowWhole() = everywhere(Place.DIALOGS) { found ->
        val activity = open(SettingsActivity::class.java)
        val tab = Prefs.TAB_BROWSE
        SortDialog.create(activity, prefs, tab).apply { show() }.look("sort", found)
        FilterDialog.create(activity, prefs, tab).apply { show() }.look("filter", found)
        SortFilterDialog.create(activity, prefs, tab, SortFilterDialog.SORT, {}, {}).apply { show() }.look("sort and filter", found)
        TabViewDialogs.showTabView(activity, prefs, tab).look("view", found)
        TabViewDialogs.showDetail(activity, prefs, tab).look("details", found)
        TabViewDialogs.showColumns(activity, prefs, tab).look("grid columns", found)
        TabViewDialogs.showDensity(activity, prefs, tab).look("density", found)
        ToolbarButtonsDialog.show(activity, prefs).look("toolbar buttons", found)
        MoreActionsDialog.show(activity, prefs).look("more actions", found)
        PageActionsDialog.show(activity, prefs).look("page actions", found)
        RingOptionsDialog.show(activity, prefs).look("ring options", found)
        SearchSitesDialog.show(activity, prefs).look("search sites", found)
        SearchSitesDialog.editor(activity, prefs, null) {}.look("search site", found)
        DropDialog.showDefault(activity, prefs).look("drop", found)
        ShareDialog.show(activity, null)
        idle()
        for (dialog in dialogs()) dialog.look("share", found)
        activity.finish()
    }

    @Test
    fun otherScreensShowWhole() = everywhere(Place.SCREENS) { found ->
        for (type in listOf(AboutActivity::class.java, ThemeActivity::class.java, ModelsActivity::class.java, CleanupActivity::class.java, MissingBooksActivity::class.java)) {
            val activity = open(type)
            faults(activity.window.decorView).mapTo(found) { "${type.simpleName}: $it" }
            activity.finish()
            idle()
        }
    }

    @Test
    fun theCalibrationScreenShowsWhole() = everywhere(Place.SCREENS) { found ->
        prefs.onboarded = true
        val fake = FakeCalibration(calibrated = true)
        CalibrationScreenActivity.control = fake
        val activity = open(CalibrationScreenActivity::class.java)
        fake.move(CalibrationProgress())
        idle()
        faults(activity.window.decorView).mapTo(found) { "running: $it" }
        activity.finish()
        idle()
    }

    /** Four books in the folder the library opens at. */
    protected fun shelf() {
        shadowOf(context).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        val dir = File(Environment.getExternalStorageDirectory(), "Comics").apply { mkdirs() }
        for (i in 1..4) File(dir, "Harbor $i.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
    }

    @Test
    @Config(sdk = [29])
    fun theLibraryShowsWhole() {
        shelf()
        everywhere(Place.LIBRARY) { found ->
            val activity = open(ListActivity::class.java)
            idleUntil("the library listed") { activity.listJob?.isCompleted == true }
            idle()
            faults(activity.window.decorView).mapTo(found) { "library: $it" }
            val list = activity.findViewById<RecyclerView>(R.id.recycler)
            list.children.first { list.getChildViewHolder(it) is BookAdapter.BookHolder }.performLongClick()
            idle()
            faults(activity.window.decorView).mapTo(found) { "selection: $it" }
            wrongInSelection(activity).mapTo(found) { "selection: $it" }
            awaitLeftoverWork()
            activity.finish()
            idle()
        }
    }

    @Test
    fun theReaderAndItsSheetShowWhole() {
        val shelf = File(context.cacheDir, "shelf").apply { mkdirs() }
        val book = Fixtures.zip(File(shelf, "Book 01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
        everywhere(Place.READER) { found ->
            val viewer = open(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath))
            val progress = viewer.findViewById<View>(R.id.viewer_progress)
            idleUntil("the book open") { progress.visibility != View.VISIBLE }
            // With auto-scroll's chip.
            shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
            idleUntil("the bars gone") { viewer.findViewById<View>(R.id.viewer_bottom).visibility != View.VISIBLE }
            viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            val chip = viewer.findViewById<View>(R.id.auto_chip)
            idleUntil("the chip laid out") { chip.height > 0 && !chip.isLayoutRequested }
            faults(viewer.window.decorView).mapTo(found) { "reader: $it" }
            // The pages do not decode: each shows the card that says so.
            idleUntil("a page's failure") { card(viewer.window.decorView) != null }
            val (title, _, reason) = card(viewer.window.decorView)!!.layouts
            for (text in listOf(title, reason)) {
                if (!fromApp(text.text)) found += "card: \"${text.text}\" is not the app's"
                if ((0 until text.lineCount).any { text.getEllipsisCount(it) > 0 }) found += "card: ends in …: ${text.text}"
            }
            ReaderSheet(viewer).dialog.look("sheet", found)
            viewer.finish()
            idle()
        }
    }

    /** The first failed page's card under [view]; null for none. */
    private fun card(view: View): ErrorPageDrawable? =
        (view as? ZoomImageView)?.drawable as? ErrorPageDrawable ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::card)

    protected companion object {
        const val PHONE = "w360dp-h780dp-port-xhdpi"
        const val TABLET = "w924dp-h1480dp-port-mdpi"
        const val DIALOG_MARGINS_DP = 48
        const val DIALOG_DP = 560
    }
}
