package minty.emanata.ui

import android.app.Application
import android.os.Looper
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.descendants
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.radiobutton.MaterialRadioButton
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
        val found = ArrayList<String>()
        var texts = 0
        for (language in Languages.shipped) for (screen in SCREENS) for (scale in listOf(1f, 1.3f, 2f)) {
            val tag = if (language.tag == "en-Qaaa") "b+en+Qaaa" else language.tag.replace("-", "-r")
            RuntimeEnvironment.setQualifiers("$tag-$screen-mdpi")
            RuntimeEnvironment.setFontScale(scale)
            val activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
            val dialog = popup(activity).apply { if (!isShowing) show() }
            idle()
            val root = dialog.window!!.decorView as ViewGroup
            texts += root.descendants.count { it is TextView && it.layout != null }
            (root.brokenWords() + root.cutTexts()).mapTo(found) { "${language.tag}, $screen at $scale: $it" }
            dialog.dismiss()
            activity.finish()
            idle()
            ShadowDialog.reset()
        }
        assertTrue("$texts texts", texts > 1000)
        assertEquals(found.joinToString("\n"), 0, found.size)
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
        val SCREENS = listOf(
            "w320dp-h640dp-port", "w360dp-h780dp-port", "w411dp-h914dp-port", "w600dp-h960dp-port", "w720dp-h910dp-port", "w924dp-h1480dp-port",
            "w640dp-h320dp-land", "w914dp-h411dp-land", "w960dp-h600dp-land", "w1480dp-h924dp-land"
        )
    }
}
