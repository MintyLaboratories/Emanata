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
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.core.view.children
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
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import kotlin.math.ceil

/**
 * Screens in the debug build's pseudo-locales, on a phone and a tablet: en-XA, whose texts are accented,
 * in brackets and longer, as a translation's may be, and ar-XB, whose texts and layouts run right to left.
 * No text of the app may be cut or leave its place, and none may be plain English: that one is not in the resources.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PseudoLocaleTest {
    private lateinit var context: Application
    private lateinit var prefs: Prefs

    private val sizes = mapOf("phone" to "w360dp-h780dp-port-xhdpi", "tablet" to "w924dp-h1480dp-port-mdpi")
    private val locales = mapOf("long" to "en-rXA", "mirrored" to "ar-rXB-ldrtl")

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

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Runs [look] in every pseudo-locale and size, and fails with all that it finds. */
    private fun everywhere(look: (found: MutableList<String>) -> Unit) {
        val found = ArrayList<String>()
        for ((language, locale) in locales) for ((size, qualifiers) in sizes) {
            RuntimeEnvironment.setQualifiers("$locale-$qualifiers")
            val here = ArrayList<String>()
            look(here)
            here.distinct().mapTo(found) { "$language, $size: $it" }
        }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    // ------------------------------------------------------------------ what counts as cut

    /** True for a text from the pseudo-locale's resources: in brackets, or with its words turned round. */
    private fun fromResources(text: CharSequence) = '[' in text || '\u202E' in text

    private fun named(view: View): String = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault(view.javaClass.simpleName)

    /** The app's texts under [root] that do not show whole, or lie outside it. */
    private fun cut(root: View): List<String> {
        val out = ArrayList<String>()
        fun visit(view: View, scrolls: Boolean) {
            if (view.visibility != View.VISIBLE) return
            if (view is TextView && view !is EditText && fromResources(view.text)) why(view)?.let { out += "${named(view)} $it: ${view.text}" }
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
        (view is TextView && fromResources(view.text) || view is ViewGroup && view.children.any(::holdsText))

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

    private fun layOut(view: View, width: Int) {
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, width, view.measuredHeight)
    }

    private fun <T : Activity> open(type: Class<T>, intent: Intent = Intent(context, type)): T = Robolectric.buildActivity(type, intent).setup().get().also { idle() }

    private fun dialogs(): List<Dialog> = ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun Dialog.look(what: String, found: MutableList<String>) {
        idle()
        cut(window!!.decorView).mapTo(found) { "$what: $it" }
        dismiss()
        idle()
    }

    // ------------------------------------------------------------------ layouts

    @Test
    fun everyLayoutsOwnTextsShowWhole() = everywhere { found ->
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
            cut(holder).mapTo(found) { "$name: $it" }
        }
        activity.finish()
    }

    // ------------------------------------------------------------------ screens

    @Test
    fun everySettingShowsWhole() = everywhere { found ->
        val activity = open(SettingsActivity::class.java)
        cut(activity.findViewById(R.id.settings_toolbar)).mapTo(found) { "toolbar: $it" }
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val list = fragment.listView
        val adapter = list.adapter as PreferenceGroupAdapter
        for (i in 0 until adapter.itemCount) {
            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(i))
            adapter.onBindViewHolder(holder, i)
            (fragment as SettingsFragment).showWhole(holder.itemView)
            layOut(holder.itemView, activity.resources.displayMetrics.widthPixels)
            val pref = adapter.getItem(i)!!
            cut(holder.itemView).mapTo(found) { "${pref.key}: $it" }
            // The mirrored one's letters are plain; the Language setting is named in each language.
            if ("[" !in activity.getString(R.string.settings)) continue
            for (text in listOfNotNull(pref.title.takeIf { pref.key != "pref_locale" }, pref.summary)) plain(text)?.let { found += "${pref.key}: \"$it\" is not from the resources" }
        }
        assertTrue(adapter.itemCount > 80)
        activity.finish()
    }

    /** The plain English in [text], a pseudo-locale's; null for none. Names, and the words en-XA adds for length, may be plain. */
    private fun plain(text: CharSequence?): String? =
        text?.let { WORD.findAll(it).map { w -> w.value }.filterNot { w -> w in ADDED || w in NAMES }.joinToString(" ").ifEmpty { null } }

    @Test
    fun settingsDialogsShowWhole() = everywhere { found ->
        val activity = open(SettingsActivity::class.java)
        val tab = Prefs.TAB_BROWSE
        SortDialog.create(activity, prefs, tab).apply { show() }.look("sort", found)
        FilterDialog.create(activity, prefs, tab).apply { show() }.look("filter", found)
        SortFilterDialog.create(activity, prefs, tab, SortFilterDialog.SORT, {}, {}).apply { show() }.look("sort and filter", found)
        TabViewDialogs.showTabView(activity, prefs, tab).look("view", found)
        TabViewDialogs.showDetail(activity, prefs, tab).look("details", found)
        TabViewDialogs.showGridSize(activity, prefs, tab).look("grid size", found)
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
    fun otherScreensShowWhole() = everywhere { found ->
        for (type in listOf(AboutActivity::class.java, ThemeActivity::class.java, ModelsActivity::class.java, CleanupActivity::class.java, MissingBooksActivity::class.java)) {
            val activity = open(type)
            cut(activity.window.decorView).mapTo(found) { "${type.simpleName}: $it" }
            activity.finish()
            idle()
        }
    }

    @Test
    fun theCalibrationScreenShowsWhole() = everywhere { found ->
        prefs.onboarded = true
        val fake = FakeCalibration(calibrated = true)
        CalibrationScreenActivity.control = fake
        val activity = open(CalibrationScreenActivity::class.java)
        fake.move(CalibrationProgress())
        idle()
        cut(activity.window.decorView).mapTo(found) { "running: $it" }
        activity.finish()
        idle()
    }

    @Test
    @Config(sdk = [29])
    fun theLibraryShowsWhole() {
        shadowOf(context).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        val dir = File(Environment.getExternalStorageDirectory(), "Comics").apply { mkdirs() }
        for (i in 1..4) File(dir, "Harbor $i.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
        everywhere { found ->
            val activity = open(ListActivity::class.java)
            idleUntil("the library listed") { activity.listJob?.isCompleted == true }
            idle()
            cut(activity.window.decorView).mapTo(found) { "library: $it" }
            val list = activity.findViewById<RecyclerView>(R.id.recycler)
            list.children.first { list.getChildViewHolder(it) is BookAdapter.BookHolder }.performLongClick()
            idle()
            cut(activity.window.decorView).mapTo(found) { "selection: $it" }
            awaitLeftoverWork()
            activity.finish()
            idle()
        }
    }

    @Test
    fun theReaderAndItsSheetShowWhole() {
        val shelf = File(context.cacheDir, "shelf").apply { mkdirs() }
        val book = Fixtures.zip(File(shelf, "Book 01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
        everywhere { found ->
            val viewer = open(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath))
            val progress = viewer.findViewById<View>(R.id.viewer_progress)
            idleUntil("the book open") { progress.visibility != View.VISIBLE }
            cut(viewer.window.decorView).mapTo(found) { "reader: $it" }
            // The pages do not decode: each shows the card that says so.
            idleUntil("a page's failure") { card(viewer.window.decorView) != null }
            val (title, _, reason) = card(viewer.window.decorView)!!.layouts
            for (text in listOf(title, reason)) {
                if (!fromResources(text.text)) found += "card: \"${text.text}\" is not from the resources"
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

    // ------------------------------------------------------------------ right to left

    @Test
    fun aRightToLeftLanguageMirrorsTheScreen() {
        RuntimeEnvironment.setQualifiers("ar-rXB-ldrtl-" + sizes.getValue("phone"))
        val activity = open(AboutActivity::class.java)
        assertEquals(View.LAYOUT_DIRECTION_RTL, activity.window.decorView.layoutDirection)
        val row = activity.findViewById<ViewGroup>(R.id.about_links).getChildAt(0)
        val title = row.findViewById<TextView>(R.id.title)
        assertEquals(android.view.Gravity.RIGHT, android.view.Gravity.getAbsoluteGravity(title.gravity, title.layoutDirection) and android.view.Gravity.HORIZONTAL_GRAVITY_MASK)
        assertTrue(activity.getDrawable(R.drawable.ic_back)!!.isAutoMirrored)
    }

    private companion object {
        const val DIALOG_MARGINS_DP = 48
        const val DIALOG_DP = 560

        /** A word of plain letters, four or more: shorter ones are units and names' ends. */
        val WORD = Regex("[A-Za-z]{4,}")

        /** What en-XA adds to make a text longer. */
        val ADDED = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fiveteen sixteen seventeen nineteen twenty".split(' ').toSet()

        /** Names, the same in every language: search sites, models, the version's build type. */
        val NAMES = setOf("League", "Comic", "Geeks", "ComicVine", "Grand", "Comics", "Database", "MangaUpdates", "AniList", "Goodreads", "waifu", "debug")
    }
}
