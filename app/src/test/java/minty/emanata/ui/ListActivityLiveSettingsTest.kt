package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.children
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.slider.Slider
import minty.emanata.data.CoverShape
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.TitleDisplay
import minty.emanata.testing.muteSettingsFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
// Before API 30 storage access is a runtime permission, which the test can grant.
@Config(sdk = [29])
class ListActivityLiveSettingsTest {

    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
    }

    private fun launch(): ActivityController<ListActivity> =
        Robolectric.buildActivity(ListActivity::class.java).setup()

    private fun ActivityController<ListActivity>.recycler(): RecyclerView =
        get().findViewById(R.id.recycler)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun gridAppliesWhileVisible() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        val list = launch()
        assertFalse(list.recycler().layoutManager is GridLayoutManager)
        prefs.setGrid(Prefs.TAB_BROWSE, true)
        idle()
        assertTrue(list.recycler().layoutManager is GridLayoutManager)
    }

    @Test
    fun gridChangedElsewhereAppliesOnReturn() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        val list = launch()
        list.pause().stop()
        // As if changed in the settings screen on top of the list.
        prefs.setGrid(Prefs.TAB_BROWSE, true)
        prefs.setGridColumns(Prefs.TAB_BROWSE, 5)
        list.start().resume()
        idle()
        val lm = list.recycler().layoutManager
        assertTrue(lm is GridLayoutManager)
        assertEquals(5, (lm as GridLayoutManager).spanCount)
    }

    @Test
    fun columnsApplyLive() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 3)
        val list = launch()
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        idle()
        assertEquals(4, (list.recycler().layoutManager as GridLayoutManager).spanCount)
    }

    @Test
    fun cellsTakeColumnWidth() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        val list = launch()
        idle()
        val recycler = list.recycler()
        val adapter = recycler.adapter as BookAdapter
        assertTrue(recycler.width > 0)
        assertEquals((recycler.width - recycler.paddingLeft - recycler.paddingRight) / 4, adapter.cellWidth)
        prefs.setGridColumns(Prefs.TAB_BROWSE, 2)
        idle()
        assertEquals((recycler.width - recycler.paddingLeft - recycler.paddingRight) / 2, adapter.cellWidth)
    }

    @Test
    fun backToListApplies() {
        val list = launch()
        list.pause().stop()
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        list.start().resume()
        idle()
        assertFalse(list.recycler().layoutManager is GridLayoutManager)
    }

    @Test
    fun gridColumnsAreInTheMenuAndApplyLive() {
        val list = launch()
        val activity = list.get()
        activity.invalidateOptionsMenu()
        idle()
        val item = activity.findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.menu_grid_columns)
        assertTrue(item.isVisible)
        activity.onOptionsItemSelected(item)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val choices = dialog.findViewById<SegmentGroup>(R.id.grid_columns)!!.children.map { it as MaterialButton }.toList()
        assertEquals(listOf("Auto", "1", "2", "3", "4", "5", "6"), choices.map { it.text.toString() })
        assertEquals(listOf("Auto", "1 column", "2 columns"), choices.take(3).map { it.contentDescription.toString() })
        assertEquals(listOf("Auto"), choices.filter { it.isChecked }.map { it.text.toString() })
        for (columns in listOf(4, 2, 0)) {
            choices[columns].performClick()
            idle()
            assertEquals(columns, prefs.view(Prefs.TAB_BROWSE).columns)
            if (columns > 0) assertEquals(columns, (list.recycler().layoutManager as GridLayoutManager).spanCount)
            assertEquals(listOf(choices[columns]), choices.filter { it.isChecked })
            assertTrue(dialog.isShowing)
        }
    }

    @Test
    fun densitySliderAppliesLive() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        val list = launch()
        val activity = list.get()
        activity.invalidateOptionsMenu()
        idle()
        val item = activity.findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.menu_density)
        assertTrue(item.isVisible)
        activity.onOptionsItemSelected(item)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val slider = dialog.findViewById<Slider>(R.id.density_slider)!!
        assertEquals(ListDensity.NORMAL.step.toFloat(), slider.value)
        slider.value = ListDensity.HUGE.step.toFloat()
        idle()
        assertEquals(ListDensity.HUGE, prefs.view(Prefs.TAB_BROWSE).density)
        assertEquals(ListDensity.HUGE, (list.recycler().adapter as BookAdapter).options.density)
        assertEquals(activity.getString(R.string.density_huge), dialog.findViewById<TextView>(R.id.density_value)!!.text.toString())
        // Still open: the next step applies as well.
        assertTrue(dialog.isShowing)
    }

    @Test
    fun coverSpacingAppliesLive() {
        val list = launch()
        prefs.coverSpacing = 16
        idle()
        assertEquals(16, (list.recycler().adapter as BookAdapter).options.spacing)
    }

    @Test
    fun coverShapeAndTitlesApplyWhileVisible() {
        val list = launch()
        val adapter = list.recycler().adapter as BookAdapter
        prefs.coverShape = CoverShape.DIGITAL
        prefs.titleDisplay = TitleDisplay.HIDDEN
        idle()
        assertEquals(CoverShape.DIGITAL, adapter.options.shape)
        assertEquals(TitleDisplay.HIDDEN, adapter.options.title)
    }

    @Test
    fun coverShapeChangedInSettingsAppliesOnReturn() {
        val list = launch()
        val adapter = list.recycler().adapter as BookAdapter
        list.pause().stop()
        prefs.coverShape = CoverShape.DIGITAL
        list.start().resume()
        idle()
        assertEquals(CoverShape.DIGITAL, adapter.options.shape)
    }

    @Test
    fun aChangeTheSettingsFeedMissedShowsOnReturn() {
        val list = launch()
        val fab = list.get().findViewById<FloatingActionButton>(R.id.fab)
        fun side() = (fab.layoutParams as CoordinatorLayout.LayoutParams).gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK
        assertEquals(Gravity.RIGHT, side())
        muteSettingsFeed(ApplicationProvider.getApplicationContext())
        list.pause().stop()
        // Applied only from what changed, never by checking the screen.
        prefs.leftHanded = true
        list.start().resume()
        idle()
        assertEquals(Gravity.LEFT, side())
    }

    @Test
    fun theButtonAndCrumbsFollowTheirSettingsOnReturn() {
        val list = launch()
        val fab = list.get().findViewById<FloatingActionButton>(R.id.fab)
        val crumbs = list.get().findViewById<android.view.View>(R.id.pathbar)
        assertEquals(android.view.View.VISIBLE, fab.visibility)
        assertEquals(android.view.View.VISIBLE, crumbs.visibility)
        list.pause().stop()
        prefs.listQuickFab = false
        prefs.listPathView = false
        list.start().resume()
        idle()
        assertEquals(android.view.View.GONE, fab.visibility)
        assertEquals(android.view.View.GONE, crumbs.visibility)
    }

    @Test
    fun eachTabKeepsItsOwnView() {
        val list = launch()
        idle()
        assertTrue(list.recycler().layoutManager is GridLayoutManager)
        list.get().findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs).getTabAt(2)!!.select()
        idle()
        // History starts as a list; the menu's grid toggle changes only History.
        assertFalse(list.recycler().layoutManager is GridLayoutManager)
        list.get().findViewById<FloatingActionButton>(R.id.fab).performClick()
        idle()
        assertTrue(prefs.view(Prefs.TAB_HISTORY).grid)
        assertTrue(prefs.view(Prefs.TAB_BROWSE).grid)
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        idle()
        assertTrue(list.recycler().layoutManager is GridLayoutManager)
    }
}
