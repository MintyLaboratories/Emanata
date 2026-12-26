package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.radiobutton.MaterialRadioButton
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.PageTimes
import minty.emanata.data.Prefs
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.util.Languages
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

/**
 * The popups that set a tab's sort, filter and view, in every language, from a phone of 320 dp to a
 * tablet, upright and on its side, at text sizes up to the largest: no line ends inside a word, and none is cut.
 * So are the Theme and Models screens, the Convert sheets, the reader sheet and the model pickers from 360 dp on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WholeWordsFitTest {
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Shows what [popup] makes in every language, on every screen and at every text size, and fails with each word broken and each text cut there. */
    private fun everywhere(popup: (AppCompatActivity) -> AlertDialog) {
        var texts = 0
        inEveryLanguage(SCREENS) { found ->
            val activity = open(AboutActivity::class.java)
            val dialog = popup(activity).apply { if (!isShowing) show() }
            idle()
            val root = dialog.window!!.decorView as ViewGroup
            texts += root.descendants.count { it is TextView && it.layout != null }
            found += root.brokenWords() + root.cutTexts()
            dialog.dismiss()
            activity.finish()
        }
        assertTrue("$texts texts", texts > 1000)
    }

    /** Runs [look] in every language, on each of [screens] and at every text size, and fails with all it finds. */
    private fun inEveryLanguage(screens: List<String>, look: (found: MutableList<String>) -> Unit) {
        val found = ArrayList<String>()
        for (language in Languages.shipped) for (screen in screens) for (scale in listOf(1f, 1.3f, 2f)) {
            val tag = if (language.tag == "en-Qaaa") "b+en+Qaaa" else language.tag.replace("-", "-r")
            RuntimeEnvironment.setQualifiers("$tag-$screen-mdpi")
            RuntimeEnvironment.setFontScale(scale)
            val here = ArrayList<String>()
            look(here)
            here.distinct().mapTo(found) { "${language.tag}, $screen at $scale: $it" }
            idle()
            ShadowDialog.reset()
        }
        assertEquals(found.joinToString("\n"), 0, found.size)
    }

    private fun <T : Activity> open(type: Class<T>): T = Robolectric.buildActivity(type).setup().get().also { idle() }

    private fun layOut(view: View, width: Int) {
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, width, view.measuredHeight)
    }

    private fun sort(sort: TabSort) {
        prefs.setSort(Prefs.TAB_BROWSE, sort)
        everywhere { SortDialog.create(it, prefs, Prefs.TAB_BROWSE) }
    }

    @Test
    fun sortedByReadingDirectionNoWordIsBroken() = sort(TabSort(SortLevel(SortKey.DIRECTION, flipped = true), SortLevel(SortKey.TYPE, flipped = true)))

    @Test
    fun thenByReadingDirectionNoWordIsBroken() = sort(TabSort(SortLevel(SortKey.TYPE), SortLevel(SortKey.DIRECTION)))

    /** The popup of both, that the shared toolbar button opens. */
    @Test
    fun besideTheFilterNoWordOfTheSortIsBroken() {
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.TYPE, flipped = true), SortLevel(SortKey.DIRECTION, flipped = true)))
        everywhere { SortFilterDialog.create(it, prefs, Prefs.TAB_BROWSE, SortFilterDialog.SORT, {}, {}) }
    }

    @Test
    fun noWordOfTheFilterIsBroken() = everywhere { FilterDialog.create(it, prefs, Prefs.TAB_BROWSE) }

    @Test
    fun noWordOfATabsViewIsBroken() = everywhere { TabViewDialogs.showTabView(it, prefs, Prefs.TAB_BROWSE) }

    @Test
    fun noWordOfTheThemesIsBroken() = inEveryLanguage(PHONE_AND_TABLET) { found ->
        val activity = open(ThemeActivity::class.java)
        found += activity.window.decorView.brokenWords()
        activity.finish()
    }

    /** With what a tap on each model shows. */
    @Test
    fun noWordOfTheModelsIsBroken() {
        prefs.keepSimple = false
        inEveryLanguage(PHONE_AND_TABLET) { found ->
            val activity = open(ModelsActivity::class.java)
            val rows = activity.findViewById<ViewGroup>(R.id.models_list).descendants.filter { it.id == R.id.card_rows }.flatMap { (it as ViewGroup).children }.toList()
            check(rows.size > 10)
            rows.forEach { it.performClick() }
            idle()
            found += activity.findViewById<View>(R.id.models_list).brokenWords()
            activity.finish()
        }
    }

    @Test
    fun noWordOfTheConvertSheetsIsBroken() = inEveryLanguage(PHONE_AND_TABLET) { found ->
        val activity = open(AboutActivity::class.java)
        for (sheet in listOf(FileActions.compactOptions(activity, prefs, skipHidden = true), activity.layoutInflater.inflate(R.layout.dialog_upscale, null))) {
            val dialog = AlertDialog.Builder(activity).setView(sheet).show()
            idle()
            found += sheet.brokenWords()
            dialog.dismiss()
        }
        activity.finish()
    }

    /** With the Settings row of the same Screen brightness. */
    @Test
    fun noWordOfTheReaderSheetIsBroken() = inEveryLanguage(PHONE_AND_TABLET) { found ->
        val activity = open(AboutActivity::class.java)
        val holder = FrameLayout(activity)
        activity.layoutInflater.cloneInContext(ContextThemeWrapper(activity, R.style.Theme_Emanata_Viewer)).inflate(R.layout.sheet_reader, holder)
        activity.layoutInflater.inflate(R.layout.preference_screen_brightness, holder)
        holder.getChildAt(1).findViewById<TextView>(android.R.id.title).setText(R.string.screen_brightness)
        layOut(holder, activity.resources.displayMetrics.widthPixels)
        found += holder.brokenWords()
        activity.finish()
    }

    /** With every model's info open. */
    @Test
    fun noWordOfAModelPickerIsBroken() = inEveryLanguage(PHONE_AND_TABLET) { found ->
        val activity = open(AboutActivity::class.java)
        for (step in AiStep.entries) {
            val rows = PickerRows.of(step, false, null, activity.getString(R.string.ai_none))
            val picker = ModelPicker(activity, step, rows, PageTimes.of(activity)::estimate, null, rows.map { it.key }) { _, _ -> }
            val dialog = AlertDialog.Builder(activity).setView(picker.view).show()
            idle()
            found += picker.view.brokenWords()
            dialog.dismiss()
        }
        activity.finish()
    }

    /** The Settings rows [keys], laid out [width] px wide. */
    private fun rows(activity: SettingsActivity, width: Int, vararg keys: String): List<TextView> {
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        val adapter = fragment.listView.adapter as PreferenceGroupAdapter
        return keys.map { key ->
            val i = (0 until adapter.itemCount).first { adapter.getItem(it)?.key == key }
            val row = adapter.onCreateViewHolder(fragment.listView, adapter.getItemViewType(i)).also { adapter.onBindViewHolder(it, i) }.itemView
            fragment.showWhole(row)
            layOut(row, width)
            row.findViewById(android.R.id.summary)
        }
    }

    @Test
    fun anAmountInASettingStaysOnOneLineAndANoteTakesTheRowsWidth() {
        prefs.keepSimple = false
        prefs.collapsedSettings = emptySet()
        for (language in Languages.shipped) {
            RuntimeEnvironment.setQualifiers("${if (language.tag == "en-Qaaa") "b+en+Qaaa" else language.tag.replace("-", "-r")}-${SCREENS[1]}-mdpi")
            RuntimeEnvironment.setFontScale(1f)
            val activity = open(SettingsActivity::class.java)
            for (width in 300..1000 step 9) {
                val (time, note) = rows(activity, width, "pref_recalibrate", LanguageDialog.KEY)
                val ends = (0 until time.lineCount - 1).map { time.text.substring(0, time.layout.getLineEnd(it)).trimEnd().last() }
                assertTrue("${language.tag} in $width: ${time.text}", ends.none(Char::isDigit))
                assertEquals("${language.tag} in $width", (note.parent as View).width, note.width)
                assertEquals("${language.tag} in $width: ${note.text}", note.text.lines().size, note.lineCount)
            }
            activity.finish()
            idle()
        }
    }

    /** A view beside a text goes under it, at the end, just where a word would break. */
    @Test
    fun whatStandsBesideATextGoesUnderItBeforeAWordBreaks() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        val activity = open(AboutActivity::class.java)
        val text = TextView(activity).apply { text = "Few Incomprehensibilities" }
        val button = View(activity).apply { minimumWidth = 80; minimumHeight = 40 }
        val row = SideRow(activity).apply {
            addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(button, LinearLayout.LayoutParams(80, 40))
        }
        val word = WholeWords.widest(text)
        for (width in listOf(word + 80, word + 79, word, word + 200)) {
            layOut(row, width)
            assertEquals("$width", width < word + 80, row.orientation == LinearLayout.VERTICAL)
            assertEquals("$width: at the end", width, button.right)
            assertEquals("$width", null, text.brokenWord())
        }
        activity.finish()
    }

    @Test
    fun aTextShrinksToItsWidestWordAndGrowsBack() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        RuntimeEnvironment.setFontScale(2f)
        val activity = open(AboutActivity::class.java)
        for (view in listOf(WholeWordsText(activity), WholeWordsChoice(activity), WholeWordsButton(activity))) {
            view.text = "Few Incomprehensibilities"
            val size = view.textSize
            val word = WholeWords.widest(view)
            val padding = view.compoundPaddingLeft + view.compoundPaddingRight
            for (width in listOf(word, word * 2 / 3, word * 3 / 5, word * 3)) {
                layOut(view, width + padding)
                assertEquals("$width", null, view.brokenWord())
                assertEquals("$width", width >= word, view.textSize == size)
                assertTrue("$width: no smaller than it must be", view.textSize >= size * minOf(1f, width.toFloat() / word) * 0.95f)
            }
            layOut(view, word * 2 / 3 + padding)
            view.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
            assertEquals("free to be as wide as it likes", size, view.textSize, 0f)
            view.textSize = 30f
            layOut(view, 2000)
            assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 30f, activity.resources.displayMetrics), view.textSize, 0f)
        }
        activity.finish()
    }

    /** Also where the new text is as high as the last, for which a text view asks for no new measuring. */
    @Test
    fun aNewTextIsFittedAnew() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        RuntimeEnvironment.setFontScale(2f)
        val activity = open(AboutActivity::class.java)
        for (view in listOf(WholeWordsText(activity), WholeWordsChoice(activity), WholeWordsButton(activity))) {
            view.text = "Incomprehensibilities"
            val width = WholeWords.widest(view) * 2 / 3 + view.compoundPaddingLeft + view.compoundPaddingRight
            view.layoutParams = ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            val size = view.textSize
            view.text = "a b"
            layOut(view, width)
            for ((text, whole) in listOf("Incomprehensibilities" to false, "a b" to true, "Few Incomprehensibilities" to false, "Incomprehensibilities Few" to false, "a" to true)) {
                view.text = text
                layOut(view, width)
                assertEquals(text, null, view.brokenWord())
                assertEquals(text, whole, view.textSize == size)
            }
        }
        activity.finish()
    }

    /** Neither at normal text size nor for a word too long at that size too, as a file name is; the words beside such a name stay whole. */
    @Test
    fun aTextShrinksToItsNormalSizeAtMost() {
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-port-mdpi")
        val name = "a".repeat(200)
        for (scale in listOf(0.85f, 1f, 1.3f, 2f)) {
            RuntimeEnvironment.setFontScale(scale)
            val activity = open(AboutActivity::class.java)
            val normal = 14 * activity.resources.displayMetrics.density
            val view = WholeWordsText(activity).apply { layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
            view.textSize = 14f
            val size = view.textSize
            val word = WholeWords.widest(view, "Incomprehensibilities")
            view.text = "$name Incomprehensibilities"
            for (width in word / 3..word step 7) {
                layOut(view, width)
                assertTrue("$width at $scale", view.textSize == size || scale > 1f && view.textSize >= normal * 0.93f)
                if (width > word * normal / size + 2) assertEquals("$width at $scale", null, view.brokenWords().firstOrNull { "Incomp" in it.substringBefore(" in ") })
            }
            view.text = name
            layOut(view, word)
            assertEquals("a name alone at $scale", size, view.textSize, 0f)
            activity.finish()
            idle()
        }
    }

    /** With every text the two buttons under Clean up and Missing books have. */
    @Test
    fun noWordOfTheButtonsUnderAListIsBroken() = inEveryLanguage(PHONE_AND_TABLET) { found ->
        val activity = open(AboutActivity::class.java)
        val screen = activity.layoutInflater.inflate(R.layout.activity_cleanup, FrameLayout(activity), false)
        val left = screen.findViewById<TextView>(R.id.cleanup_select)
        val right = screen.findViewById<TextView>(R.id.cleanup_delete)
        val pairs = listOf(R.string.select_extras to R.string.delete_selected, R.string.missing_select_all to R.string.missing_forget, R.string.missing_select_none to R.string.missing_forget)
            .map { (l, r) -> activity.getString(l) to activity.getString(r) } +
            (activity.getString(R.string.select_extras) to activity.getString(R.string.delete_selected_n, 128, "1.02 GB")) +
            (activity.getString(R.string.missing_select_none) to activity.getString(R.string.missing_forget_n, 128))
        val width = activity.resources.displayMetrics.widthPixels
        // Each name after each other: one no higher than the last is measured too.
        for ((l, r) in pairs + pairs.reversed() + pairs.flatMap { listOf(it, pairs[3]) }) {
            left.text = l
            right.text = r
            layOut(screen, width)
            val row = left.parent as View
            found += row.brokenWords() + row.cutTexts()
            val room = width - row.paddingLeft - row.paddingRight
            val share = if (right.top >= left.bottom) room else room / 2
            if (listOf(left, right).any { it.width !in share..share + 1 }) found += "$l is ${left.width} wide, $r ${right.width}, of $room"
        }
        activity.finish()
    }

    /** As in a window that takes its content's width. */
    @Test
    fun radioButtonsLeftToChooseTheirWidthShowWhole() {
        RuntimeEnvironment.setQualifiers("w1480dp-h924dp-land-mdpi")
        val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
        for (room in 200..700 step 20) {
            val row = RadioRow(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                for (text in listOf("Few", "Incomprehensibilities", "Few")) addView(MaterialRadioButton(activity).also { it.text = text }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            column.measure(MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            column.layout(0, 0, column.measuredWidth, column.measuredHeight)
            assertEquals("in $room", emptyList<String>(), column.brokenWords() + column.cutTexts())
        }
    }

    private companion object {
        val PHONE_AND_TABLET = listOf("w360dp-h780dp-port", "w411dp-h914dp-port", "w924dp-h1480dp-port")

        val SCREENS = listOf(
            "w320dp-h640dp-port", "w360dp-h780dp-port", "w411dp-h914dp-port", "w600dp-h960dp-port", "w720dp-h910dp-port", "w924dp-h1480dp-port",
            "w640dp-h320dp-land", "w914dp-h411dp-land", "w960dp-h600dp-land", "w1480dp-h924dp-land"
        )
    }
}
