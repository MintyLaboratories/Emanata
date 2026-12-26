package minty.emanata.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.CoverShape
import minty.emanata.data.DetailDisplay
import minty.emanata.data.EntryType
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.LibraryFilter
import minty.emanata.data.Prefs
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.TabView
import minty.emanata.data.TitleDisplay
import minty.emanata.data.ToolbarButton
import minty.emanata.data.ToolbarButtons
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.testing.toggleFavorite
import minty.emanata.theme.UiFont
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** The library on phones: everything shows whole, clear of the floating button; a tablet keeps its layout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListActivityNarrowTest {
    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File

    private val phones = listOf("w360dp-h780dp-port-xhdpi", "w411dp-h914dp-port-xhdpi")
    private val land = "w914dp-h411dp-land-xhdpi"
    private val tablet = "w924dp-h1480dp-port-mdpi"

    @Before
    fun setUp() {
        BookFactsCache.reset()
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "Download/Comics/Adventures of the Lighthouse").apply { mkdirs() }
        for (n in listOf("Annual2013", "Extraordinary Transformations 003 (2014)") + (1..16).map { "Harbor $it" }) File(dir, "$n.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
    }

    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    private fun ListActivity.settle() {
        idleUntil("the library screen quiet") { quiet() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun screen(qualifiers: String, fontScale: Float = 1f): ActivityController<ListActivity> {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        return Robolectric.buildActivity(ListActivity::class.java).setup().also { it.get().settle() }
    }

    private fun library(qualifiers: String, fontScale: Float = 1f): ListActivity = screen(qualifiers, fontScale).get()

    private fun ListActivity.toolbar() = findViewById<MaterialToolbar>(R.id.toolbar)

    private fun ListActivity.buttons(): List<Int> =
        toolbar().menu.children.map { it as MenuItemImpl }.filter { it.isVisible && !it.requiresOverflow() }.map { it.itemId }.toList()

    private fun View.onScreen(): Rect = IntArray(2).let { getLocationInWindow(it); Rect(it[0], it[1], it[0] + width, it[1] + height) }

    private fun ListActivity.cells(): List<BookAdapter.BookHolder> = findViewById<RecyclerView>(R.id.recycler)
        .let { list -> list.children.map { list.getChildViewHolder(it) }.filterIsInstance<BookAdapter.BookHolder>().toList() }

    /** True when all of [view]'s text shows, on the lines it has. */
    private fun whole(view: TextView): Boolean = view.layout.let { l -> (0 until l.lineCount).all { l.getEllipsisCount(it) == 0 } && l.getLineEnd(l.lineCount - 1) == view.text.length }

    // ------------------------------------------------------------------ Sort & filter

    @Test
    fun aPhonesToolbarSharesSortAndFilter() {
        for (phone in phones) assertEquals(phone, listOf(R.id.menu_bar_sort_filter, R.id.menu_bar_favorite, R.id.menu_search), library(phone).buttons())
        // Its menu leaves out what the shared button opens.
        val menu = library(phones[0]).toolbar().menu
        assertFalse(menu.findItem(R.id.menu_sort).isVisible)
        assertFalse(menu.findItem(R.id.menu_filter).isVisible)
        assertEquals("Sort & filter", menu.findItem(R.id.menu_bar_sort_filter).title.toString())
    }

    @Test
    fun theNarrowFontLeavesRoomForTheTwoSooner() {
        for ((font, first) in listOf(UiFont.SYSTEM to R.id.menu_bar_sort_filter, UiFont.NARROW to R.id.menu_bar_sort)) {
            prefs.uiFont = font
            assertEquals(font.key, first, library("w425dp-h940dp-port-xhdpi").buttons().first())
        }
    }

    @Test
    fun wideScreensKeepTheTwoButtons() {
        val all = listOf(R.id.menu_bar_sort, R.id.menu_bar_filter, R.id.menu_bar_favorite, R.id.menu_search)
        assertEquals(all, library(land).buttons())
        for (scale in listOf(1f, 2f)) assertEquals(all, library(tablet, scale).buttons())
    }

    @Test
    fun theSharedButtonTakesTheFirstOnesPlaceAndStepsAsideForSearch() {
        prefs.toolbarButtons = ToolbarButtons(listOf(ToolbarButton.SEARCH, ToolbarButton.FILTER, ToolbarButton.FAVORITE, ToolbarButton.SORT), ToolbarButton.entries.toSet())
        val activity = library(phones[0])
        assertEquals(listOf(R.id.menu_search, R.id.menu_bar_sort_filter, R.id.menu_bar_favorite), activity.buttons())
        activity.toolbar().menu.findItem(R.id.menu_search).expandActionView()
        activity.settle()
        assertEquals(listOf(R.id.menu_search), activity.buttons())
        activity.toolbar().menu.findItem(R.id.menu_search).collapseActionView()
        activity.settle()
        assertEquals(listOf(R.id.menu_search, R.id.menu_bar_sort_filter, R.id.menu_bar_favorite), activity.buttons())
    }

    @Test
    fun oneOfTheTwoAloneKeepsItsOwnButton() {
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.FILTER, false)
        val activity = library(phones[0])
        assertEquals(listOf(R.id.menu_bar_sort, R.id.menu_bar_favorite, R.id.menu_search), activity.buttons())
        assertTrue(activity.toolbar().menu.findItem(R.id.menu_filter).isVisible)
    }

    private fun ListActivity.popup() = supportFragmentManager.fragments.filterIsInstance<TabDialogFragment>().single().dialog!!

    /** The popup's pages shown, by their number. */
    private fun ListActivity.pagesShown(): List<Int> =
        popup().findViewById<ViewGroup>(R.id.sort_filter_pages).children.toList().withIndex().filter { it.value.visibility == View.VISIBLE }.map { it.index }

    @Test
    fun theSharedPopupSortsFiltersAndKeepsItsPageThroughARotation() {
        val controller = screen(phones[0])
        controller.get().toolbar().menu.performIdentifierAction(R.id.menu_bar_sort_filter, 0)
        controller.get().settle()
        assertEquals(listOf(SortFilterDialog.SORT), controller.get().pagesShown())
        fun page() = controller.get().popup().findViewById<ViewGroup>(R.id.sort_filter_pages)
        // Hidden pages are not tapped by a user, but both write to the tab's own settings.
        (page().descendants.filterIsInstance<TextView>().first { it.text == "Size" }.parent as View).performClick()
        assertEquals(SortKey.SIZE, prefs.sort(Prefs.TAB_BROWSE).by.key)

        controller.get().popup().findViewById<TabLayout>(R.id.sort_filter_tabs).getTabAt(SortFilterDialog.FILTER)!!.select()
        assertEquals(listOf(SortFilterDialog.FILTER), controller.get().pagesShown())
        page().descendants.filterIsInstance<TextView>().first { it.text == "PDFs" }.performClick()
        controller.get().settle()
        assertTrue(prefs.filter(Prefs.TAB_BROWSE).isActive)
        assertEquals(View.VISIBLE, controller.get().findViewById<View>(R.id.filter_chip).visibility)

        controller.recreate()
        controller.get().settle()
        assertEquals(listOf(SortFilterDialog.FILTER), controller.get().pagesShown())
        (controller.get().popup() as androidx.appcompat.app.AlertDialog).getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        controller.get().settle()
        assertEquals(LibraryFilter.NONE, prefs.filter(Prefs.TAB_BROWSE))
    }

    // ------------------------------------------------------------------ title and path

    private fun ListActivity.title(): TextView = toolbar().children.filterIsInstance<TextView>().first { it.text.toString() == toolbar().title.toString() }

    @Test
    fun aPhonesTitleShowsWhole() {
        for (phone in phones) for (scale in listOf(1f, 1.3f, 2f)) {
            val controller = screen(phone, scale)
            val title = controller.get().title()
            assertTrue("$phone at $scale: ${title.textSize}", whole(title))
            assertTrue("$phone at $scale: at least 16 dp", title.textSize >= 15.9f * title.resources.displayMetrics.density)
            assertTrue("$phone at $scale: within the bar", title.top >= 0 && title.bottom <= controller.get().toolbar().height)
            controller.close()
        }
    }

    @Test
    fun aShortTitleAfterALongOneIsFullSizeAgain() {
        val activity = library(phones[0])
        val small = activity.title().textSize
        activity.toolbar().title = "Comics"
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, activity.title().lineCount)
        assertTrue(activity.title().textSize > small)
    }

    @Test
    fun aTabletsTitleStaysOnOneLineAtItsSize() {
        val activity = library(tablet)
        val size = activity.title().textSize
        activity.toolbar().title = "A very long folder name ".repeat(12).trim()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, activity.title().lineCount)
        assertEquals(size, activity.title().textSize, 0f)
    }

    private fun ListActivity.bar() = findViewById<CrumbBar>(R.id.pathbar)

    /** The crumbs drawn in the bar, and whether each lies whole within it. */
    private fun ListActivity.crumbs(): List<Pair<String, Boolean>> {
        val scroll = bar().children.first { it is android.widget.HorizontalScrollView }
        val box = scroll.onScreen()
        return bar().descendants.filterIsInstance<TextView>().filter { it.isShown && it.text != "/" && it.id != R.id.crumbs_more }
            .map { it.text.toString() to (box.contains(it.onScreen())) }.toList()
    }

    @Test
    fun aPhonesPathLeavesOutWholeCrumbsAndBringsThemBack() {
        for (phone in phones) for (scale in listOf(1f, 2f)) {
            val controller = screen(phone, scale)
            val activity = controller.get()
            val shown = activity.crumbs()
            assertEquals("$phone at $scale", "Adventures of the Lighthouse", shown.last().first)
            assertTrue("$phone at $scale: $shown", shown.all { it.second } && shown.size < 4)
            val more = activity.findViewById<View>(R.id.crumbs_more)
            assertTrue(more.isShown)
            more.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(more.isShown)
            assertEquals(listOf("Device", "Download", "Comics", "Adventures of the Lighthouse"), activity.crumbs().map { it.first })
            assertTrue("the start in view: ${activity.crumbs()}", activity.crumbs().first().second)
            controller.close()
        }
    }

    @Test
    fun aShortPathShowsWholeAndATabletNeverLeavesCrumbsOut() {
        prefs.lastPath = File(Environment.getExternalStorageDirectory(), "Download").absolutePath
        assertEquals(listOf("Device" to true, "Download" to true), library(phones[0]).crumbs())
        prefs.lastPath = dir.absolutePath
        for (scale in listOf(1f, 2f)) {
            val activity = library(tablet, scale)
            assertFalse(activity.findViewById<View>(R.id.crumbs_more).isShown)
            assertEquals(4, activity.crumbs().size)
        }
    }

    // ------------------------------------------------------------------ cells

    @Test
    fun aPhonesCellsShowTheWholePageCount() {
        val page = TestImages.png(4, 6)
        for (i in 1..3) Fixtures.zip(File(dir, "Harbor $i.cbz"), *Array(128) { "%03d.png".format(it) to page })
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.LENGTH)))
        for (detail in listOf(DetailDisplay.COMFORTABLE, DetailDisplay.DENSE)) for (phone in phones) for (scale in listOf(1f, 2f)) {
            prefs.setDetail(Prefs.TAB_BROWSE, detail)
            val controller = screen(phone, scale)
            val cell = controller.get().cells().first { it.entry!!.pages > 0 }
            if (detail == DetailDisplay.COMFORTABLE) {
                assertTrue("$phone at $scale: ${cell.subtitle.text}", "128 p" in cell.subtitle.text && whole(cell.subtitle))
            } else {
                assertTrue("$phone at $scale: ${cell.title.detail}", "128" in cell.title.detail!! && cell.title.measureDetail(cell.title.detail.toString()) <= cell.title.width)
            }
            controller.close()
        }
        prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.COMFORTABLE)
        assertTrue(library(tablet).cells().first { it.entry!!.pages > 0 }.subtitle.text.endsWith("128 pages"))
    }

    private fun ListActivity.button() = findViewById<View>(R.id.fab).onScreen()

    /** The names and details shown now that the floating button covers. */
    private fun ListActivity.covered(): List<String> = cells().filter { cell ->
        listOf(cell.title, cell.subtitle).any { it.visibility != View.GONE && Rect.intersects(it.onScreen(), button()) }
    }.map { it.entry!!.name }

    /** The thumbnails' heights and the gaps above their cells. */
    private fun ListActivity.rows(): Set<Pair<Int, Int>> = cells().map { it.box.height to (it.itemView.layoutParams as ViewGroup.MarginLayoutParams).topMargin }.toSet()

    private fun coversNothing(screens: List<String>, scales: List<Float>, tab: String = Prefs.TAB_BROWSE) {
        prefs.setGrid(tab, true)
        for (screen in screens) for (scale in scales) for (shape in CoverShape.entries) {
            prefs.coverShape = shape
            val controller = screen(screen, scale)
            val activity = controller.get()
            assertTrue("$screen at $scale, $shape: cells", activity.cells().isNotEmpty())
            assertEquals("$screen at $scale, $shape", emptyList<String>(), activity.covered())
            for (cell in activity.cells()) {
                assertEquals("$screen at $scale, $shape: the shape kept", cell.box.width / shape.ratio, cell.box.height.toFloat(), 2f)
                assertEquals("$screen at $scale, $shape: centered", cell.itemView.onScreen().centerX().toFloat(), cell.box.onScreen().centerX().toFloat(), 1f)
            }
            controller.close()
        }
    }

    /** Moving titles, one line like the still ones, never let the screen come to rest. */
    @Test
    fun norWithAnyTitlesAndDetails() {
        for (detail in DetailDisplay.entries) for (title in TitleDisplay.entries.filterNot { it.animated }) {
            prefs.setDetail(Prefs.TAB_BROWSE, detail)
            prefs.titleDisplay = title
            coversNothing(listOf(phones[0]), listOf(1f))
        }
    }

    @Test
    fun norOnceTheFilterChipOrTheButtonComesOrGoes() {
        var chipMoved = 0
        var buttonMoved = 0
        for (phone in listOf(phones[0], "w360dp-h740dp-port-xhdpi")) for (shape in CoverShape.entries) {
            prefs.coverShape = shape
            prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(types = setOf(EntryType.ARCHIVE)))
            val controller = screen(phone)
            val activity = controller.get()
            fun check(state: String): Set<Pair<Int, Int>> {
                activity.settle()
                assertEquals("$phone, $shape, $state", emptyList<String>(), activity.covered())
                return activity.rows()
            }
            val filtered = check("filtered")
            activity.findViewById<Chip>(R.id.filter_chip).performCloseIconClick()
            val all = check("the filter cleared")
            assertFalse(activity.findViewById<View>(R.id.filter_chip).isShown)
            if (all != filtered) chipMoved++
            prefs.listQuickFab = false
            activity.settle()
            assertFalse(activity.findViewById<View>(R.id.fab).isShown)
            val alone = activity.rows()
            prefs.listQuickFab = true
            val back = check("the button back")
            assertEquals("$phone, $shape", all, back)
            if (alone != all) buttonMoved++
            controller.close()
        }
        assertTrue("rows follow the chip", chipMoved > 0)
        assertTrue("rows follow the button", buttonMoved > 0)
    }

    /** The keyboard shrinks the list and lifts the button. */
    @Test
    fun rowsKeepTheirHeightWhileTheKeyboardShows() {
        fun rowsAsTheListShrinks(keyboard: Boolean): List<Set<Pair<Int, Int>>> {
            val controller = screen(phones[0])
            val activity = controller.get()
            val content = activity.findViewById<View>(android.R.id.content)
            val rows = mutableListOf(activity.rows())
            for (shorter in listOf(500, 540, 580)) {
                if (keyboard) {
                    @Suppress("DEPRECATION")
                    val insets = WindowInsets.Builder().setSystemWindowInsets(Insets.of(0, 0, 0, shorter)).build()
                    ReflectionHelpers.setField(content.rootView.parent, "mLastWindowInsets", insets)
                }
                content.layoutParams = content.layoutParams.apply { height = activity.window.decorView.height - shorter }
                activity.settle()
                rows += activity.rows()
            }
            controller.close()
            return rows
        }
        assertTrue("another list height, other rows", rowsAsTheListShrinks(keyboard = false).distinct().size > 1)
        assertEquals("the keyboard", 1, rowsAsTheListShrinks(keyboard = true).distinct().size)
    }

    /** A thumbnail made smaller to clear the button shows the cover made for its full size, whole. */
    @Test
    fun aSmallerThumbnailUsesTheSameCover() {
        val page = TestImages.png(40, 60)
        Fixtures.zip(File(dir, "Annual2013.cbz"), "1.png" to page)
        fun cover(shrunk: Boolean): Bitmap {
            val controller = screen(phones[0])
            val activity = controller.get()
            fun cell() = activity.cells().first { it.entry!!.name.startsWith("Annual2013") }
            idleUntil("the cover drawn") { cell().drawn != null }
            shadowOf(Looper.getMainLooper()).idle()
            val cell = cell()
            val cover = (cell.thumb.drawable as BitmapDrawable).bitmap
            assertEquals("shrunk", shrunk, cell.box.width < cell.box.fullWidth)
            assertEquals(cell.box.fullWidth to cell.box.fullHeight, cover.width to cover.height)
            val drawn = RectF(0f, 0f, cover.width.toFloat(), cover.height.toFloat()).also { cell.thumb.imageMatrix.mapRect(it) }
            assertEquals("$drawn", cell.thumb.width.toFloat(), drawn.width(), 2f)
            assertEquals("$drawn", cell.thumb.height.toFloat(), drawn.height(), 2f)
            controller.close()
            return cover
        }
        prefs.listQuickFab = false
        val full = cover(shrunk = false)
        prefs.listQuickFab = true
        val folder = File(dir.parentFile, "Read last").apply { mkdirs() }
        val book = Fixtures.zip(File(folder, "Harbor 1.cbz"), "1.png" to page)
        Library(context).addHistory(HistoryItem(book.absolutePath, book.name, 0, 1, 1L, BookId(0xa)))
        assertSame("not made again", full, cover(shrunk = true))
    }

    @Test
    fun theFloatingButtonCoversNoLabelOfAPhonesGridAtRest() = coversNothing(phones + "w360dp-h740dp-port-xhdpi" + "w384dp-h832dp-port-xhdpi", listOf(1f, 1.3f, 2f))

    @Test
    fun norOnItsSide() = coversNothing(listOf(land, "w780dp-h360dp-land-xhdpi", "w832dp-h384dp-land-xhdpi"), listOf(1f))

    /** Under the Recent row, which moves every row down. */
    @Test
    fun norUnderTheRecentRow() {
        val folder = File(dir.parentFile, "Read last").apply { mkdirs() }
        val book = Fixtures.zip(File(folder, "Harbor 1.cbz"), "1.png" to TestImages.png(4, 6))
        Library(context).addHistory(HistoryItem(book.absolutePath, book.name, 0, 1, 1L, BookId(0xa)))
        val controller = screen(phones[0])
        assertEquals("Recent shows", 1, (controller.get().findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).itemOffset)
        controller.close()
        coversNothing(phones + "w360dp-h740dp-port-xhdpi", listOf(1f, 2f))
    }

    /** Under the section headers of the favorites, which move the rows after them down. */
    @Test
    fun norInTheFavoritesSections() {
        val library = Library(context)
        for (n in 1..4) library.toggleFavorite(File(dir.parentFile, "Set $n").apply { mkdirs(); File(this, "x.cbz").createNewFile() })
        for (n in 1..12) library.toggleFavorite(File(dir, "Harbor $n.cbz"))
        prefs.startupTab = Prefs.TAB_FAVORITES
        coversNothing(phones + "w360dp-h740dp-port-xhdpi", listOf(1f, 2f), Prefs.TAB_FAVORITES)
    }

    @Test
    fun rowsKeepTheirHeightOnATabletAndWithoutTheButton() {
        fun cells(screen: String): List<Pair<Int, Int>> {
            val controller = screen(screen)
            return controller.get().cells().map { (it.itemView.width - it.box.width) to (it.itemView.layoutParams as ViewGroup.MarginLayoutParams).run { topMargin - bottomMargin } }.distinct().also { controller.close() }
        }
        for (shape in CoverShape.entries) {
            prefs.coverShape = shape
            prefs.listQuickFab = true
            assertEquals("$shape", listOf(8 to 0), cells(tablet))
            prefs.listQuickFab = false
            assertEquals("$shape", listOf(16 to 0), cells("w360dp-h740dp-port-xhdpi"))
        }
    }

    @Test
    fun theLastRowScrollsClearOfTheFloatingButton() {
        for (phone in phones + land) for (grid in listOf(true, false)) {
            prefs.setGrid(Prefs.TAB_BROWSE, grid)
            val controller = screen(phone)
            val list = controller.get().findViewById<RecyclerView>(R.id.recycler)
            repeat(4) {
                list.scrollBy(0, 100_000)
                shadowOf(Looper.getMainLooper()).idle()
            }
            val last = controller.get().cells().maxBy { it.bindingAdapterPosition }
            assertEquals(list.adapter!!.itemCount - 1, last.bindingAdapterPosition)
            assertTrue("$phone, grid $grid", last.itemView.onScreen().bottom <= controller.get().button().top)
            controller.close()
        }
    }

    // ------------------------------------------------------------------ bars and panes

    @Test
    fun everySelectionActionShowsWholeOnAPhone() {
        for (phone in phones + land) for (scale in listOf(1f, 2f)) {
            val controller = screen(phone, scale)
            val activity = controller.get()
            activity.cells().first().itemView.performLongClick()
            activity.settle()
            val window = activity.window.decorView.onScreen()
            for (id in listOf(R.id.selection_move, R.id.selection_favorite, R.id.selection_more)) {
                val action = activity.findViewById<View>(id)
                assertTrue("$phone at $scale: ${action.onScreen()}", window.contains(action.onScreen()))
                val name = action.findViewById<TextView>(R.id.bar_action_label)
                assertTrue("$phone at $scale: ${name.text}", name.isShown && whole(name) && name.width <= action.width && name.paint.measureText(name.text.toString()) <= name.width + 1)
            }
            controller.close()
        }
    }

    @Test
    fun theCalibrationOfferPutsItsButtonsUnderTheTextOnAPhone() {
        assertEquals(LinearLayout.VERTICAL, library(phones[0]).findViewById<LinearLayout>(R.id.calibration_banner).orientation)
        for (wide in listOf(land, tablet)) assertEquals(LinearLayout.HORIZONTAL, library(wide).findViewById<LinearLayout>(R.id.calibration_banner).orientation)
    }

    @Test
    fun theGridColumnsStandSideBySideOnAPhone() {
        for (language in listOf("en-rUS", "de", "es", "fr", "pl", "uk", "ko", "ja", "zh-rCN")) {
            val activity = open(SettingsActivity::class.java, "$language-${phones[0]}")
            for (dialog in listOf(TabViewDialogs.showColumns(activity, prefs, Prefs.TAB_BROWSE), TabViewDialogs.showTabView(activity, prefs, Prefs.TAB_BROWSE))) {
                shadowOf(Looper.getMainLooper()).idle()
                val choices = dialog.findViewById<SegmentGroup>(R.id.grid_columns)!!
                assertEquals(language, LinearLayout.HORIZONTAL, choices.orientation)
                assertEquals(TabView.MAX_COLUMNS + 1, choices.childCount)
                for (choice in choices.children) assertTrue("$language: ${(choice as TextView).text}", choice.isShown && whole(choice) && choice.lineCount == 1)
                dialog.dismiss()
            }
            activity.finish()
        }
    }

    @Test
    fun everyGridColumnsChoiceIsReachedInALowWindowWithLargeText() {
        val activity = open(SettingsActivity::class.java, "w411dp-h450dp-port-xhdpi", 2f)
        for (dialog in listOf(TabViewDialogs.showColumns(activity, prefs, Prefs.TAB_BROWSE), TabViewDialogs.showTabView(activity, prefs, Prefs.TAB_BROWSE))) {
            shadowOf(Looper.getMainLooper()).idle()
            val choices = dialog.findViewById<SegmentGroup>(R.id.grid_columns)!!
            assertEquals(LinearLayout.VERTICAL, choices.orientation)
            // One without room would be squashed.
            val height = choices.children.maxOf { it.height }
            for (choice in choices.children) {
                choice.requestRectangleOnScreen(Rect(0, 0, choice.width, height), true)
                shadowOf(Looper.getMainLooper()).idle()
                val seen = Rect()
                assertTrue("${choice.contentDescription}", choice.getGlobalVisibleRect(seen))
                assertEquals("${choice.contentDescription}", height, seen.height())
            }
            dialog.dismiss()
        }
    }

    private fun <T : Activity> open(type: Class<T>, qualifiers: String, fontScale: Float = 1f): T {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
        return Robolectric.buildActivity(type).setup().get().also { shadowOf(Looper.getMainLooper()).idle() }
    }

    @Test
    fun theThemesPreviewsStackOnAPhone() {
        fun previews(qualifiers: String) = open(ThemeActivity::class.java, qualifiers).let { it.findViewById<View>(R.id.theme_preview_light) to it.findViewById<View>(R.id.theme_preview_dark) }
        previews(phones[0]).let { (light, dark) ->
            assertTrue(dark.top >= light.bottom)
            assertEquals(light.width, dark.width)
        }
        for (wide in listOf(land, tablet)) previews(wide).let { (light, dark) ->
            assertEquals(light.top, dark.top)
            assertTrue(dark.left >= light.right)
        }
    }

    @Test
    fun aSortOptionsDirectionGoesUnderItsNameWhenBothDoNotFit() {
        fun row(qualifiers: String, scale: Float): SortRow {
            val dialog = SortDialog.create(open(SettingsActivity::class.java, qualifiers, scale), prefs, Prefs.TAB_BROWSE).apply { show() }
            shadowOf(Looper.getMainLooper()).idle()
            return (dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<SortRow>().first { (it.getChildAt(0) as TextView).text == "Reading direction" }
        }
        assertEquals(LinearLayout.HORIZONTAL, row(phones[0], 1f).orientation)
        row(phones[0], 2f).let {
            assertEquals(LinearLayout.VERTICAL, it.orientation)
            assertEquals(1, (it.getChildAt(0) as TextView).lineCount)
        }
        // In half of a tablet's popup too.
        assertEquals(LinearLayout.HORIZONTAL, row(tablet, 1f).orientation)
        assertEquals(LinearLayout.VERTICAL, row(tablet, 2f).orientation)
    }

    @Test
    fun noPopupOpensWithoutTheSharedButton() {
        val activity = library(tablet)
        assertNull(activity.toolbar().menu.findItem(R.id.menu_bar_sort_filter))
    }
}
