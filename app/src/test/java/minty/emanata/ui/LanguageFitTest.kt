package minty.emanata.ui

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.MenuPopupHelper
import androidx.core.graphics.Insets
import androidx.core.view.children
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.RingOption
import minty.emanata.data.RingOptions
import minty.emanata.data.SearchSites
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TitleDisplay
import minty.emanata.testing.FakeCalibration
import minty.emanata.util.Languages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * The languages shipped, on a phone and a tablet, at normal and at the largest text size. In every test run each
 * place is laid out in the languages longest there; with ALL_LANGUAGES set in the environment, in all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LanguageFitTest : WholeTextsCase() {
    private val all = System.getenv("ALL_LANGUAGES") != null

    override fun looks(place: Place): List<Look> =
        if (all) Languages.shipped.flatMap { language -> listOf(PHONE, TABLET).flatMap { screen -> listOf(1f, LARGEST).map { look(language.tag, screen, it) } } }
        else LONGEST.getValue(place).flatMap { tag -> (if (place == Place.RING) listOf(1f, LARGEST) else listOf(LARGEST)).map { look(tag, PHONE, it) } }

    private fun look(tag: String, screen: String, scale: Float) =
        Look("$tag, ${if (screen == PHONE) "phone" else "tablet"} at $scale", "${if (tag == "en-Qaaa") "b+en+Qaaa" else tag.replace("-", "-r")}-$screen", scale)

    /** Book names and addresses are the user's. */
    override fun fromApp(text: CharSequence) = text.isNotBlank() && "://" !in text && "Harbor" !in text && "Book 01" !in text && "external-cache" !in text && SearchSites.PRESETS.all.none { it.name in text }

    /** The bar leaves its names out where one is too long, which none should be; a name on two lines breaks between words or at a hyphen. */
    override fun wrongInSelection(list: Activity): List<String> {
        val names = list.findViewById<ViewGroup>(R.id.selection_actions).children.map { it.findViewById<TextView>(R.id.bar_action_label) }.toList()
        if (names.any { !it.isShown }) return listOf("no names: ${names.joinToString { it.text }}")
        return names.filter { name ->
            val end = name.layout.getLineEnd(0)
            name.layout.lineCount > 1 && name.text[end - 1].let { it != ' ' && it != '\u00AD' && it.code < 0x2E80 }
        }.map { "\"${it.text}\" breaks inside a word" }
    }

    // ------------------------------------------------------------------ dialogs

    /** The names of the texts [call]s in the code are given. */
    private fun given(call: String): List<String> {
        val use = Regex("""(?:$call)\(\s*(?:if \([^\n]*\) )?(?:[\w.]*(?:getString|getQuantityString)\()?R\.(?:string|plurals)\.(\w+)""")
        return File("src/main/java").walk().filter { it.extension == "kt" }.flatMap { use.findAll(it.readText()) }.map { it.groupValues[1] }.distinct().sorted().toList()
    }

    /** The text [name], its placeholders filled with a short name and a number. */
    private fun sample(context: Context, name: String): String {
        val text = context.resources.getIdentifier(name, "string", context.packageName)
        val plural = context.resources.getIdentifier(name, "plurals", context.packageName)
        val raw = if (text != 0) context.getText(text).toString() else context.resources.getQuantityText(plural, COUNT).toString()
        return PLACEHOLDER.replace(raw) { if (it.value.endsWith("s")) NAME else "$COUNT" }.replace("%%", "%")
    }

    @Test
    fun everyDialogsTitleAndButtonsShowWhole() {
        val titles = given("[sS]etTitle") + R.string::class.java.fields.map { it.name }.filter { it.endsWith("_title") || it.endsWith("_title_one") }
        val buttons = given("set(?:Positive|Negative|Neutral)Button")
        check(titles.size > 60 && buttons.size > 25) { "${titles.size} titles, ${buttons.size} buttons" }
        everywhere(Place.DIALOGS) { found ->
            val activity = open(AboutActivity::class.java)
            fun dialog(title: String, button: String) =
                AlertDialog.Builder(activity).setTitle(title).setMessage(R.string.about_tagline).setPositiveButton(button, null).setNegativeButton(R.string.cancel, null).show().also { idle() }
            // One line of a title or button is as wide as half the message's room at most: those need no look.
            val short = dialog("x", "x")
            val title = short.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.paint
            val button = short.getButton(AlertDialog.BUTTON_POSITIVE).paint
            val room = short.findViewById<TextView>(android.R.id.message)!!.width / 2f
            for (name in titles.distinct()) sample(activity, name).takeIf { title.measureText(it) > room }?.let { dialog(it, "x").look("title $name", found) }
            for (name in buttons) sample(activity, name).takeIf { button.measureText(it) > room }?.let { dialog("x", it).look("button $name", found) }
            activity.finish()
        }
    }

    @Test
    fun everyListSettingsDialogShowsWhole() = everywhere(Place.DIALOGS) { found ->
        val activity = open(SettingsActivity::class.java)
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        val screen = fragment.preferenceScreen
        val lists = (0 until screen.preferenceCount).map(screen::getPreference).filterIsInstance<androidx.preference.PreferenceGroup>()
            .flatMap { group -> (0 until group.preferenceCount).map(group::getPreference) }.filterIsInstance<ListPreference>()
        check(lists.size > 30) { lists.size }
        for (list in lists) {
            fragment.onDisplayPreferenceDialog(list)
            idle()
            for (dialog in dialogs()) dialog.look(list.key, found)
        }
        activity.finish()
    }

    @Test
    fun whatCannotBeStoredOrCheckedShowsWhole() = everywhere(Place.DIALOGS) { found ->
        val activity = open(SettingsActivity::class.java)
        for (text in listOf(R.string.share_not_stored, R.string.share_save_failed)) {
            ShareDialog.show(activity, null)
            idle()
            for (dialog in dialogs()) {
                dialog.findViewById<TextInputLayout>(R.id.share_password_layout).error = activity.getString(text)
                dialog.look("share not saved", found)
            }
        }
        for (warning in listOf(R.string.carry_over_still_there, R.string.carry_over_cannot_check)) {
            val message = sample(activity, "carry_over_msg") + "\n\n" + activity.getString(warning)
            AlertDialog.Builder(activity).setTitle(R.string.carry_over_title).setMessage(message).setPositiveButton(R.string.carry_over, null).setNegativeButton(R.string.carry_over_no, null)
                .show().look("carry over", found)
        }
        activity.finish()
    }

    /** In every language shipped, at normal text size: a toast has two lines at most. */
    @Test
    fun whatABackupLacksFitsAToast() {
        val cut = Languages.shipped.flatMap { language ->
            val look = look(language.tag, PHONE, 1f)
            RuntimeEnvironment.setQualifiers(look.qualifiers)
            RuntimeEnvironment.setFontScale(look.scale)
            listOf(R.string.backup_partly, R.string.restore_partly).map { "${look.name}: ${context.getString(it)}" to FileActions.fitsToast(context, context.getString(it)) }
        }
        assertEquals(2 * Languages.shipped.size, cut.distinct().size)
        assertEquals(emptyList<String>(), cut.filterNot { it.second }.map { it.first })
    }

    // ------------------------------------------------------------------ menus

    /** The rows [menu] opens with, all its items visible and no wider than a menu gets. Phones and tablets have different ones. */
    private fun rows(activity: Activity, menu: MenuBuilder): List<View> {
        for (item in menu.children) item.isVisible = true
        val popup = MenuPopupHelper(activity, menu, activity.findViewById(android.R.id.content))
        popup.show()
        val list = popup.listView
        val widest = maxOf(activity.resources.displayMetrics.widthPixels / 2, activity.resources.getDimensionPixelSize(androidx.appcompat.R.dimen.abc_config_prefDialogWidth))
        val rows = (0 until list.adapter.count).map { list.adapter.getView(it, null, list) }
        for (row in rows) {
            row.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            layOut(row, minOf(row.measuredWidth, widest))
        }
        popup.dismiss()
        assertEquals(menu.size(), rows.size)
        return rows
    }

    /** The menus behind ⋮ and their submenus. */
    @Test
    fun everyMenuItemShowsWhole() = everywhere(Place.DIALOGS) { found ->
        val activity = open(AboutActivity::class.java)
        for (id in listOf(R.menu.menu_list, R.menu.menu_viewer, R.menu.menu_settings, R.menu.menu_catalog)) {
            val menu = MenuBuilder(activity).also { activity.menuInflater.inflate(id, it) }
            for (each in listOf(menu) + menu.children.mapNotNull { it.subMenu as MenuBuilder? }) rows(activity, each).flatMap(::cut).mapTo(found) { "menu: $it" }
        }
        activity.finish()
    }

    /** Plain, ticked and with a submenu, on a phone and a tablet. */
    @Test
    fun aLongMenuItemTakesMoreLines() {
        val long = "Clear the bookmarks of books missing now"
        for (screen in listOf(PHONE, TABLET)) {
            RuntimeEnvironment.setQualifiers(screen)
            RuntimeEnvironment.setFontScale(LARGEST)
            val activity = open(AboutActivity::class.java)
            val menu = MenuBuilder(activity).apply {
                add(long)
                add(long).setCheckable(true).isChecked = true
                addSubMenu(long).add(long)
            }
            for (row in rows(activity, menu)) {
                assertEquals(screen, emptyList<String>(), cut(row))
                assertTrue(screen, row.findViewById<TextView>(androidx.appcompat.R.id.title).lineCount > 1)
            }
            activity.finish()
            idle()
        }
    }

    // ------------------------------------------------------------------ first launch

    @Test
    fun theOnboardingShowsWhole() = everywhere(Place.SCREENS) { found ->
        prefs.onboarded = false
        CalibrationScreenActivity.control = FakeCalibration(calibrated = false)
        val activity = open(CalibrationScreenActivity::class.java)
        cut(activity.window.decorView).mapTo(found) { "onboarding: $it" }
        activity.finish()
        idle()
    }

    // ------------------------------------------------------------------ the view ring

    @Test
    @Config(sdk = [29])
    fun theViewRingShowsWhole() {
        shelf()
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        prefs.setDensity(Prefs.TAB_BROWSE, ListDensity.EXTRA_LARGE)
        prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.COMFORTABLE)
        prefs.ringOptions = RingOptions.DEFAULT.with(RingOption.SECTIONS, false).with(RingOption.TITLE_LINES, true)
        everywhere(Place.RING) { found ->
            for ((i, key) in SortKey.entries.withIndex()) {
                prefs.setSort(Prefs.TAB_BROWSE, prefs.sort(Prefs.TAB_BROWSE).copy(by = SortLevel(key)))
                prefs.titleDisplay = TitleDisplay.entries[i % TitleDisplay.entries.size]
                val list = open(ListActivity::class.java)
                ring(list).mapTo(found) { "ring by $key: $it" }
                list.finish()
                idle()
            }
        }
    }

    /** What is wrong with the hints of [list]'s ring, each shown by a finger on its section: cut, too tall, or off the screen. */
    private fun ring(list: ListActivity): List<String> {
        val density = list.resources.displayMetrics.density
        val bars = Insets.of((24 * density).toInt(), (32 * density).toInt(), (24 * density).toInt(), 0)
        list.viewRing.barInsets = { bars }
        list.findViewById<FloatingActionButton>(R.id.fab).performLongClick()
        settle()
        val out = ArrayList<String>()
        val screen = box(list.window.decorView).let { RingBox(it.left + bars.left, it.top + bars.top, it.right - bars.right, it.bottom - bars.bottom) }
        val plan = list.viewRing.plan()!!
        for (option in ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)) {
            finger(list, MotionEvent.ACTION_DOWN, option)
            val hint = list.viewRing.hint()!!
            val words = hint.shown
            if (words == null) out += "$option shows no hint" else {
                val text = "\"${hint.text}\""
                for (l in listOf(words.name, words.value)) if ((0 until l.lineCount).any { l.getEllipsisCount(it) > 0 }) out += "$text ends in …"
                if (words.value.lineCount > 3) out += "$text has ${words.value.lineCount} lines"
                if (words.height > plan.hint.box.height + 1) out += "$text is taller than the hint"
                if (!box(hint).within(screen)) out += "$text leaves the screen"
            }
            finger(list, MotionEvent.ACTION_CANCEL, option)
        }
        list.viewRing.close(animate = false)
        return out
    }

    private fun finger(list: ListActivity, action: Int, option: RingOption) {
        val ring = list.viewRing.ring()!!
        val (x, y) = list.viewRing.plan()!!.shape.center(list.viewRing.section(option))
        val t = SystemClock.uptimeMillis()
        MotionEvent.obtain(t, t, action, ring.width / 2f + x, ring.height / 2f + y, 0).let {
            ring.dispatchTouchEvent(it)
            it.recycle()
        }
    }

    private fun settle() = repeat(3) {
        idle()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    }

    private fun box(v: View): RingBox {
        val at = IntArray(2).also { v.getLocationInWindow(it) }
        return RingBox(at[0].toFloat(), at[1].toFloat(), (at[0] + v.width).toFloat(), (at[1] + v.height).toFloat())
    }

    private companion object {
        /** The languages with the longest texts in each place. */
        val LONGEST = mapOf(
            Place.LAYOUTS to listOf("uk", "ja"), Place.SETTINGS to listOf("uk", "fr"), Place.DIALOGS to listOf("fr", "ja"), Place.SCREENS to listOf("de", "ja"),
            Place.LIBRARY to listOf("de", "uk"), Place.RING to listOf("es", "pl"), Place.READER to listOf("fr", "uk")
        )

        /** The largest text size Android's settings offer. */
        const val LARGEST = 2f

        const val NAME = "Comics 1"
        const val COUNT = 12
        val PLACEHOLDER = Regex("%\\d\\$[ds]|\\^\\d")
    }
}
