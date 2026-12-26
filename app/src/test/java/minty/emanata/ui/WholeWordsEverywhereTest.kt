package minty.emanata.ui

import android.view.View
import android.widget.CheckedTextView
import android.widget.ListAdapter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.core.view.children
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.net.NetSkip
import minty.emanata.util.Languages
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * No line ends inside a word at the largest text size on a 360 dp phone, in any language: on the
 * app's screens and in its layouts, dialogs, lists and menus. Nor would one in a title,
 * button, list or menu yet to come: each holds the longest words of the app's texts.
 * Lists of choices are as high as their rows, at normal text size too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WholeWordsEverywhereTest : EveryDialogCase() {

    override fun looks(place: Place): List<Look> =
        Languages.shipped.flatMap { language -> (if (place == Place.LISTS) listOf(1f, LARGEST) else listOf(LARGEST)).map { look(language.tag, PHONE, it) } }

    override fun faults(root: View): List<String> = root.brokenWords().filter(::fromApp)

    /** The app's longest words in the language shown, as [view] writes them. */
    private fun longestWords(view: TextView): List<String> =
        R.string::class.java.fields.asSequence().map { view.context.getText(it.getInt(null)) }.filter { "://" !in it }
            .flatMap { text -> WORD.findAll(text).map { it.value } }.distinct().sortedByDescending { view.paint.measureText(it) }.take(WORDS).toList()

    /** Each row of [list], laid out in the width of [dialog]'s list. */
    private fun rows(dialog: AlertDialog, list: ListAdapter = dialog.listView.adapter): List<View> =
        (0 until list.count).map { i -> list.getView(i, null, dialog.listView).also { layOut(it, dialog.listView.width) } }

    @Test
    fun theLongestWordsStayWholeInTitlesButtonsListsAndMenus() = everywhere(Place.DIALOGS) { found ->
        val activity = open(AboutActivity::class.java)
        fun builder() = AlertDialog.Builder(activity).setTitle("x")
        val dialog = builder().setMessage(R.string.about_tagline).setPositiveButton("x", null).setNegativeButton(R.string.cancel, null).show()
        idle()
        val title = dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val words = longestWords(title)
        assertTrue("$words", words.size == WORDS && words[0].length > 8)
        for (word in words) {
            dialog.setTitle(word)
            button.text = word
            idle()
            assertTrue(word, listOf(title, button).all { "${it.layout.text}" == word })
            faults(title).mapTo(found) { "title: $it" }
            faults(button).mapTo(found) { "button: $it" }
        }
        dialog.dismiss()
        val texts = words.toTypedArray<CharSequence>()
        val lists = listOf(
            "actions" to builder().setItems(texts) { _, _ -> }, "one choice" to builder().setSingleChoiceItems(texts, 0) { _, _ -> },
            "several choices" to builder().setMultiChoiceItems(texts, null) { _, _, _ -> }
        )
        for ((name, list) in lists) {
            val shown = list.show()
            idle()
            val rows = rows(shown)
            assertTrue(name, rows.size == WORDS && rows.all { it is TextView && (name == "actions" || it is CheckedTextView) })
            rows.flatMap(::faults).mapTo(found) { "$name: $it" }
            shown.dismiss()
        }
        val menu = MenuBuilder(activity)
        for ((i, word) in words.withIndex()) if (i % 3 == 2) menu.addSubMenu(word).add(word) else menu.add(word).isCheckable = i % 3 == 1
        rows(activity, menu).flatMap(::faults).mapTo(found) { "menu: $it" }
        activity.finish()
    }

    @Test
    fun noWordOfADialogsMessageIsBroken() {
        val messages = given("[sS]etMessage|\\bmessage =|\\bmsg =") + R.string::class.java.fields.map { it.name }.filter { it.endsWith("_msg") || it.endsWith("_text") }
        check(messages.size > 50) { messages.size }
        everywhere(Place.DIALOGS) { found ->
            val activity = open(AboutActivity::class.java)
            AlertDialog.Builder(activity).setMessage(messages.distinct().joinToString("\n") { sample(activity, it) }).show().look("message", found)
            activity.finish()
        }
    }

    /** Those that no setting's own list shows. */
    @Test
    fun theOtherChoicesShowWhole() = everywhere(Place.LISTS) { found ->
        val activity = open(AboutActivity::class.java)
        for (kind in NetSkipDialog.Kind.entries) NetSkipDialog.show(activity, kind, setOf(NetSkip.COVERS)) {}.look("$kind", found)
        val charsets = NameCharsetDialog.builder(activity, Library(activity), null, prefs.charset) {}.show()
        idle()
        rows(charsets).flatMap(::faults).mapTo(found) { "charsets: $it" }
        charsets.look("charsets", found)
        BackupDialogs.askExport(activity, saved = true, sealable = true) { _, _ -> }.look("backup", found)
        activity.finish()
    }

    /** Actions, one choice and several choices, each on more than one line. */
    @Test
    fun aListOfAnyKindIsAsHighAsItsRows() = everywhere(Place.LISTS) { found ->
        val activity = open(AboutActivity::class.java)
        val texts = Array<CharSequence>(3) { activity.getString(R.string.about_tagline).let { "$it $it $it $it" } }
        fun builder() = AlertDialog.Builder(activity).setTitle("x")
        val lists = listOf(
            "actions" to builder().setItems(texts) { _, _ -> }, "one choice" to builder().setSingleChoiceItems(texts, 1) { _, _ -> },
            "several choices" to builder().setMultiChoiceItems(texts, null) { _, _, _ -> }
        )
        for ((name, list) in lists) {
            val dialog = list.show()
            idle()
            assertTrue(name, dialog.listView.children.all { (it as TextView).lineCount > 1 })
            dialog.look(name, found)
        }
        activity.finish()
    }

    private companion object {
        const val WORDS = 30

        /** A word, with those a hyphen joins to it; Japanese, Chinese and Korean break anywhere. */
        val WORD = Regex("[\\p{L}\\p{N}&&[^\\u2E80-\\uFFFF]]+(?:-[\\p{L}\\p{N}&&[^\\u2E80-\\uFFFF]]+)*")
    }
}
