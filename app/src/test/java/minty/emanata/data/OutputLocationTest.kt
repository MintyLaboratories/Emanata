package minty.emanata.data

import android.app.Application
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.files.FileProblem
import minty.emanata.ui.LibraryOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Where converted books go that cannot go beside their original, and how that folder is shown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OutputLocationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prefs: Prefs
    private lateinit var device: File
    private lateinit var card: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        device = tmp.newFolder("device")
        card = tmp.newFolder("card")
        File(device, "Comics").mkdirs()
    }

    private fun place() = OutputLocation.place(prefs, device)

    private fun output(dir: File) = File(dir, "!Converted")

    @Test
    fun itIsWhereTheDeviceOpensUnlessChosen() {
        assertEquals(OutputLocation.Place(output(device), false), place())
        prefs.setLocationStart(device.path, File(device, "Comics").path)
        assertEquals(OutputLocation.Place(output(File(device, "Comics")), false), place())
        prefs.outputLocation = card.path
        assertEquals(OutputLocation.Place(output(card), false), place())
    }

    @Test
    fun theFolderIsMadeOnlyForTheFirstBook() {
        prefs.outputLocation = card.path
        place()
        assertFalse(output(card).exists())
        assertEquals(output(card), OutputLocation.make(prefs, device).dir)
        assertTrue(output(card).isDirectory)
        assertEquals(OutputLocation.Place(output(card), false), OutputLocation.make(prefs, device))
    }

    @Test
    fun aChosenFolderThatIsGoneGivesWayToTheDefault() {
        prefs.outputLocation = File(card, "Out").path
        assertEquals(OutputLocation.Place(output(device), true), place())
        // Back, it is used again.
        File(card, "Out").mkdirs()
        assertEquals(OutputLocation.Place(output(File(card, "Out")), false), place())
        // The device's Location gone too: the device's top.
        prefs.outputLocation = null
        prefs.setLocationStart(device.path, File(device, "Gone").path)
        assertEquals(OutputLocation.Place(output(device), false), place())
    }

    @Test
    fun aFolderThatCannotBeMadeGivesWayToTheDefault() {
        prefs.outputLocation = card.path
        output(card).writeText("a file")
        assertEquals(OutputLocation.Place(output(device), true), OutputLocation.make(prefs, device))
        assertTrue(output(device).isDirectory)
        output(device).delete()
        output(device).writeText("a file")
        val problem = assertThrows(FileProblem::class.java) { OutputLocation.make(prefs, device) }
        assertEquals(FileProblem.Kind.NOT_MADE to OutputLocation.FOLDER, problem.kind to problem.name)
    }

    @Test
    fun itFollowsItsFolderMovedOrRenamedButNotOntoAShare() {
        prefs.outputLocation = "/storage/emulated/0/Comics/Out"
        prefs.followPath("/storage/emulated/0/Comics", "/storage/emulated/0/Books")
        assertEquals("/storage/emulated/0/Books/Out", prefs.outputLocation)
        prefs.followPath("/storage/emulated/0/Books/Out", "/net/s1/Out")
        assertNull(prefs.outputLocation)
    }

    private val roots = StorageRoots.withOutput(
        listOf(StorageRoot("/storage/emulated/0", "Device", StorageRoot.Kind.DEVICE), StorageRoot("/storage/AAAA-1111", "Card", StorageRoot.Kind.REMOVABLE)),
        "/storage/AAAA-1111/Comics/!Converted", "Converted"
    )

    @Test
    fun theFolderIsShownByAnotherName() {
        val folder = "/storage/AAAA-1111/Comics/!Converted"
        assertEquals("Converted", StorageRoot.folderName(folder, roots))
        assertEquals("Card/Comics/Converted/Set", StorageRoot.describe("$folder/Set", roots))
        assertEquals("Card/Comics", StorageRoot.describe("/storage/AAAA-1111/Comics", roots))
        val crumbs = Crumbs.of("$folder/Set", roots)
        assertEquals(listOf("Card", "Comics", "Converted", "Set"), crumbs.map { it.label })
        assertEquals(folder, crumbs[2].path)
        assertEquals("Converted", FavoriteLabels.of(listOf(folder), roots).getValue(folder).text)
    }

    /** As a favorite it shows the other name and sorts by its own. */
    @Test
    fun asAFavoriteItSortsByItsOwnName() {
        val roots = StorageRoots.withOutput(listOf(StorageRoot(card.absolutePath, "Card", StorageRoot.Kind.REMOVABLE)), output(card).absolutePath, "Converted")
        fun labeled(dir: File): BookEntry {
            val entry = BookEntry(dir, dir.name, isDir = true, type = EntryType.FOLDER, size = 0, lastModified = 0)
            return LibraryOrder.labeled(entry, FavoriteLabels.of(listOf(dir.absolutePath), roots)[dir.absolutePath], roots)
        }
        val shown = labeled(output(card))
        assertEquals("!Converted", shown.name)
        assertEquals("Converted", shown.label?.text)
        assertEquals("Card", labeled(card).name)
    }

    @Test
    fun aFolderOfThatNameElsewhereKeepsIt() {
        for (folder in listOf("/storage/emulated/0/Comics/!Converted", "/storage/AAAA-1111/!Converted", "/storage/AAAA-1111/Comics/!Converted/!Converted", "/storage/AAAA-1111/Comics/!Converted 2")) {
            assertEquals(File(folder).name, StorageRoot.folderName(folder, roots))
            assertEquals(File(folder).name, Crumbs.of(folder, roots).last().label)
            assertEquals(File(folder).name, StorageRoot.describe(folder, roots).substringAfterLast('/'))
        }
    }
}
