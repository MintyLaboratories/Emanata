package minty.emanata.ui

import androidx.core.view.ViewCompat
import minty.emanata.testing.toggleFavorite
import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.FavoriteKind
import minty.emanata.data.FavoriteKindCache
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityFavoritesTest {

    private lateinit var context: Application
    private lateinit var root: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        root = Environment.getExternalStorageDirectory()
        root.mkdirs()
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    private fun folder(path: String, vararg files: String): File {
        val dir = File(root, path)
        dir.mkdirs()
        files.forEach { File(dir, it).createNewFile() }
        return dir
    }

    /** Text of every row the list shows, headers included. */
    private fun rows(recycler: RecyclerView): List<String> {
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 20000)
        return (0 until recycler.childCount).map { i ->
            when (val title = recycler.getChildAt(i).findViewById<View>(R.id.title)) {
                is TitleView -> title.text.toString()
                else -> (title as TextView).text.toString()
            }
        }
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun favoritesAreGroupedAndLabeled() {
        val library = Library(context)
        val series = folder("stacks/Comics", "Issue 1.cbz", "Issue 2.cbz")
        val pages = folder("books/Comics", *(1..6).map { "p$it.jpg" }.toTypedArray())
        val shelf = folder("Shelf")
        folder("Shelf/A", "a1.cbz")
        folder("Shelf/B", "b1.cbz")
        listOf(series, pages, shelf).forEach { library.toggleFavorite(it) }
        Prefs(context).lastPath = root.absolutePath

        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        activity.settle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        assertEquals(
            listOf("Libraries", "Shelf", "Sets", "stacks/Comics", "Comics", "books/Comics"),
            rows(recycler)
        )
    }

    @Test
    fun ungroupedFavoritesAreOneList() {
        val library = Library(context)
        library.toggleFavorite(folder("Solo", "x.cbz"))
        Prefs(context).groupFavorites = false
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        activity.settle()
        assertEquals(listOf("Solo"), rows(activity.findViewById(R.id.recycler)))
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp")
    fun gridRowsFitBetweenSectionHeaders() {
        val library = Library(context)
        library.toggleFavorite(folder("Solo", "x.cbz"))
        library.toggleFavorite(File(root, "a.cbz").apply { createNewFile() })
        val prefs = Prefs(context)
        prefs.setGridSize(Prefs.TAB_FAVORITES, 2, 2)
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        activity.settle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        // Sets header, Solo, Comics header, a.cbz: both rows and both headers on screen.
        assertEquals(4, recycler.childCount)
        val bottom = (0 until recycler.childCount).maxOf { recycler.getChildAt(it).bottom }
        assertTrue(bottom <= recycler.height - recycler.paddingBottom)
        assertTrue((recycler.adapter as BookAdapter).cellHeight > 0)
    }

    /** Favorites holding the Set "Solo" and the comic "Tale.cbz", in their sections. */
    private fun launchWithSections(): ListActivity {
        val library = Library(context)
        library.toggleFavorite(folder("Solo", "x.cbz"))
        library.toggleFavorite(File(root, "Tale.cbz").apply { createNewFile() })
        Prefs(context).startupTab = Prefs.TAB_FAVORITES
        return Robolectric.buildActivity(ListActivity::class.java).setup().get().also { it.settle() }
    }

    /** Taps the row titled [title]. */
    private fun ListActivity.tap(title: String) {
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        recycler.getChildAt(rows(recycler).indexOf(title)).performClick()
        settle()
    }

    @Test
    fun aSearchShowsWhatItFindsInACollapsedSection() {
        val activity = launchWithSections()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        assertEquals(listOf("Sets", "Solo", "Comics", "Tale.cbz"), rows(recycler))
        activity.tap("Comics")
        assertEquals(listOf("Sets", "Solo", "Comics"), rows(recycler))
        val search = activity.findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.menu_search)
        search.expandActionView()
        activity.settle()
        activity.searchView!!.setQuery("tale", false)
        activity.settle()
        assertEquals(listOf("Comics", "Tale.cbz"), rows(recycler))
        // Its header does not close it meanwhile, nor changes it for later.
        activity.tap("Comics")
        assertEquals(listOf("Comics", "Tale.cbz"), rows(recycler))
        search.collapseActionView()
        activity.settle()
        assertEquals(listOf("Sets", "Solo", "Comics"), rows(recycler))
    }

    /** No action takes what is out of view. */
    @Test
    fun collapsingASectionLetsGoOfWhatIsSelectedInIt() {
        val activity = launchWithSections()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        for (title in listOf("Solo", "Tale.cbz")) {
            recycler.getChildAt(rows(recycler).indexOf(title)).performLongClick()
            activity.settle()
        }
        assertEquals(setOf("Solo", "Tale.cbz"), activity.selection.entries.map { it.file.name }.toSet())
        activity.tap("Comics")
        assertEquals(listOf("Solo"), activity.selection.entries.map { it.file.name })
        activity.tap("Sets")
        assertFalse(activity.selection.active)
    }

    @Test
    fun ungroupedFavoritesAreClassifiedOnceGrouped() {
        val library = Library(context)
        val solo = folder("Solo", "x.cbz")
        library.toggleFavorite(solo)
        val prefs = Prefs(context)
        prefs.groupFavorites = false
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        activity.settle()
        assertNull(FavoriteKindCache(context).get(solo.absolutePath, solo.lastModified()))

        prefs.groupFavorites = true
        activity.settle()
        assertEquals(FavoriteKind.SET, FavoriteKindCache(context).get(solo.absolutePath, solo.lastModified()))
        assertEquals(listOf("Sets", "Solo"), rows(activity.findViewById(R.id.recycler)))
    }

    @Test
    fun aSectionSaysItsCountAndWhetherItIsFolded() {
        Library(context).toggleFavorite(folder("Solo", "x.cbz"))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        activity.settle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        fun section(): View {
            rows(recycler)
            return recycler.getChildAt(0)
        }
        assertEquals("Sets, 1", section().contentDescription)
        assertEquals("Expanded", ViewCompat.getStateDescription(section()))
        section().performClick()
        activity.settle()
        assertEquals("Collapsed", ViewCompat.getStateDescription(section()))
    }
}
