package minty.emanata.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.MenuPopupHelper
import androidx.core.view.children
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import minty.emanata.R
import minty.emanata.data.SearchSites
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** With the titles and buttons of every dialog, the lists of the settings and the menus, in languages the app has. */
abstract class EveryDialogCase : WholeTextsCase() {

    protected fun look(tag: String, screen: String, scale: Float) =
        Look("$tag, ${if (screen == PHONE) "phone" else "tablet"} at $scale", "${if (tag == "en-Qaaa") "b+en+Qaaa" else tag.replace("-", "-r")}-$screen", scale)

    /** Book names and addresses are the user's. */
    override fun fromApp(text: CharSequence) = text.isNotBlank() && "://" !in text && "Harbor" !in text && "Book 01" !in text && "external-cache" !in text && SearchSites.PRESETS.all.none { it.name in text }

    // ------------------------------------------------------------------ dialogs

    /** The names of the texts [call]s in the code are given. */
    protected fun given(call: String): List<String> {
        val use = Regex("""(?:$call)\(\s*(?:if \([^\n]*\) )?(?:[\w.]*(?:getString|getQuantityString)\()?R\.(?:string|plurals)\.(\w+)""")
        return File("src/main/java").walk().filter { it.extension == "kt" }.flatMap { use.findAll(it.readText()) }.map { it.groupValues[1] }.distinct().sorted().toList()
    }

    /** The text [name], its placeholders filled with a short name and a number. */
    protected fun sample(context: Context, name: String): String {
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

    // ------------------------------------------------------------------ menus

    /** The rows [menu] opens with, all its items visible and no wider than a menu gets. Phones and tablets have different ones. */
    protected fun rows(activity: Activity, menu: MenuBuilder): List<View> {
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
            for (each in listOf(menu) + menu.children.mapNotNull { it.subMenu as MenuBuilder? }) rows(activity, each).flatMap(::faults).mapTo(found) { "menu: $it" }
        }
        activity.finish()
    }

    protected companion object {
        /** The largest text size Android's settings offer. */
        const val LARGEST = 2f

        const val NAME = "Comics 1"
        const val COUNT = 12
        val PLACEHOLDER = Regex("%\\d\\$[ds]|\\^\\d")
    }
}
