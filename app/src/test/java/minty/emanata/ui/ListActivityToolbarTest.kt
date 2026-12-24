package minty.emanata.ui

import minty.emanata.testing.bookId
import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.Menu
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ToolbarButton
import minty.emanata.data.ToolbarButtons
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File

/** Sort, Filter, Favorite and Search sit on the library toolbar in the order the setting gives; Search without its button is the ⋮ menu's first item. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w924dp-h1480dp")
class ListActivityToolbarTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File

    private val barIds = listOf(R.id.menu_bar_sort, R.id.menu_bar_filter, R.id.menu_bar_favorite, R.id.menu_search)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        File(dir, "one.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also { it.settle() }

    private fun ListActivity.menu(): Menu = findViewById<MaterialToolbar>(R.id.toolbar).menu

    /** The toolbar buttons shown, in menu order. */
    private fun ListActivity.buttons(): List<Int> {
        val menu = menu()
        return (0 until menu.size()).map { menu.getItem(it) as MenuItemImpl }
            .filter { it.itemId in barIds && it.isVisible && !it.requiresOverflow() }.map { it.itemId }
    }

    private fun ListActivity.listed(): List<String> =
        (findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries().map { it.name }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun defaultButtonsAreSortFilterFavoriteSearch() {
        val activity = launch()
        assertEquals(barIds, activity.buttons())
        // The menu leaves out what the toolbar shows.
        assertFalse(activity.menu().findItem(R.id.menu_sort).isVisible)
        assertFalse(activity.menu().findItem(R.id.menu_add_favorite).isVisible)
    }

    @Test
    fun favoriteButtonStarsTheFolderAndSaysSo() {
        val activity = launch()
        val star = activity.menu().findItem(R.id.menu_bar_favorite)
        assertEquals(context.getString(R.string.menu_add_favorite), star.title)
        activity.onOptionsItemSelected(star)
        activity.settle()
        assertTrue(Library(context).isFavoriteFolder(dir.absolutePath))
        assertEquals("Folder added to favorites", ShadowToast.getTextOfLatestToast())
        val starred = activity.menu().findItem(R.id.menu_bar_favorite)
        assertEquals(context.getString(R.string.menu_remove_favorite), starred.title)
        activity.onOptionsItemSelected(starred)
        activity.settle()
        assertEquals("Folder removed from favorites", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun searchingHidesTheOtherButtons() {
        val activity = launch()
        val search = activity.menu().findItem(R.id.menu_search)
        search.expandActionView()
        activity.settle()
        assertEquals(listOf(R.id.menu_search), activity.buttons())
        search.collapseActionView()
        activity.settle()
        assertEquals(barIds, activity.buttons())
    }

    @Test
    fun theSettingOrdersAndHidesButtonsLive() {
        val activity = launch()
        prefs.toolbarButtons = ToolbarButtons(
            listOf(ToolbarButton.SEARCH, ToolbarButton.FAVORITE, ToolbarButton.SORT, ToolbarButton.FILTER),
            setOf(ToolbarButton.SEARCH, ToolbarButton.FAVORITE, ToolbarButton.FILTER)
        )
        activity.settle()
        assertEquals(listOf(R.id.menu_search, R.id.menu_bar_favorite, R.id.menu_bar_filter), activity.buttons())
        // A hidden button stays reachable from the menu.
        assertTrue(activity.menu().findItem(R.id.menu_sort).isVisible)
    }

    /** The ⋮ menu's items shown, in order (the toolbar's buttons left out). */
    private fun ListActivity.overflow(): List<Int> {
        val menu = menu()
        return (0 until menu.size()).map { menu.getItem(it) as MenuItemImpl }.filter { it.isVisible && it.requiresOverflow() }.map { it.itemId }
    }

    @Test
    fun searchShownOnTheToolbarIsNotInTheMenu() {
        val activity = launch()
        assertFalse(R.id.menu_search in activity.overflow())
    }

    @Test
    fun withoutItsButtonSearchIsTheMenusFirstItemAndOpensTheSameField() {
        File(dir, "two.cbz").createNewFile()
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, false)
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = screen.get().also { it.settle() }
        assertEquals(listOf(R.id.menu_bar_sort, R.id.menu_bar_filter, R.id.menu_bar_favorite), activity.buttons())
        assertEquals(R.id.menu_search, activity.overflow().first())
        val search = activity.menu().findItem(R.id.menu_search)
        assertEquals("Search", search.title.toString())
        assertTrue(search.isEnabled)

        // Chosen from the menu, it opens the search field in the toolbar; the buttons and the entry step aside.
        assertTrue(activity.menu().performIdentifierAction(R.id.menu_search, 0))
        activity.settle()
        assertTrue(search.isActionViewExpanded)
        val toolbar = activity.findViewById<MaterialToolbar>(R.id.toolbar)
        assertTrue(activity.searchView!!.parent === toolbar)
        assertTrue(activity.searchView!!.isShown)
        assertEquals(emptyList<Int>(), activity.buttons())
        assertFalse(R.id.menu_search in activity.overflow())
        activity.searchView!!.setQuery("two", false)
        activity.settle()
        assertEquals(listOf("two.cbz"), activity.listed())

        // A recreate keeps it open with its text.
        screen.recreate()
        val again = screen.get().also { it.settle() }
        assertTrue(again.menu().findItem(R.id.menu_search).isActionViewExpanded)
        assertEquals("two", again.searchView!!.query.toString())
        assertEquals(listOf("two.cbz"), again.listed())

        // Closed, the buttons and the entry come back.
        again.menu().findItem(R.id.menu_search).collapseActionView()
        again.settle()
        assertEquals(listOf(R.id.menu_bar_sort, R.id.menu_bar_filter, R.id.menu_bar_favorite), again.buttons())
        assertEquals(R.id.menu_search, again.overflow().first())
        assertEquals(listOf("one.cbz", "two.cbz"), again.listed().sorted())
    }

    @Test
    fun hidingTheSearchButtonLiveMovesSearchToTheMenu() {
        val activity = launch()
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, false)
        activity.settle()
        assertEquals(R.id.menu_search, activity.overflow().first())
        prefs.toolbarButtons = ToolbarButtons.DEFAULT
        activity.settle()
        assertEquals(barIds, activity.buttons())
        assertFalse(R.id.menu_search in activity.overflow())
    }

    @Test
    fun dialogCheckboxesShowAndHideButtons() {
        val activity = launch()
        val dialog: AlertDialog = ToolbarButtonsDialog.show(activity, prefs)
        activity.settle()
        val list = dialog.findViewById<RecyclerView>(R.id.toolbar_buttons_list)!!
        list.measure(0, 0)
        list.layout(0, 0, 800, 1200)
        list.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<CheckBox>(R.id.toolbar_button_shown).performClick()
        assertEquals(setOf(ToolbarButton.SORT, ToolbarButton.FAVORITE, ToolbarButton.SEARCH), prefs.toolbarButtons.shown)
        assertEquals("Sort, Favorite, Search", ToolbarButtonsDialog.summary(activity, prefs))
    }
}
