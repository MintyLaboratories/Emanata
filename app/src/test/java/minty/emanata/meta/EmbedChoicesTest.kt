package minty.emanata.meta

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.PageCounts
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ReadingDirection
import minty.emanata.data.SpreadOverrides
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.Adjustments
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.DirectionDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The library's choices for a book that are embedded, and those that never are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmbedChoicesTest {

    private lateinit var library: Library
    private val folder = "/books/Series"
    private val book = BookRef(BookId(0x51), "$folder/Book 1.cbz")
    private val names = listOf("001.jpg", "002.jpg", "003.jpg", "004.jpg", "005.jpg")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private fun choices(folder: String? = this.folder, pageNames: List<String> = names) = EmbedChoices.of(library, book.id, folder, pageNames)

    @Test
    fun directionCoverAndSpreadsAreTakenByPageName() {
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        library.setBookLayout(book, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL)))
        library.setCoverPage(book, 2)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(0), paired = setOf(3)))
        library.setFirstPageAlone(book, false)
        assertEquals(
            BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), cover = "003.jpg", alone = setOf("001.jpg"), pairedWithNext = setOf("004.jpg"), firstAlone = false, firstShown = "001.jpg"),
            choices()
        )
        assertEquals(true, choices().direction?.vetted)
        // Pages the list lacks drop.
        assertEquals(BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), alone = setOf("001.jpg"), firstAlone = false, firstShown = "001.jpg"), choices(pageNames = names.take(2)))
    }

    @Test
    fun aBookFollowingFirstPageAloneEmbedsNoValueForIt() {
        assertNull(choices().firstAlone)
        library.setFirstPageAlone(book, true)
        assertEquals(true, choices().firstAlone)
        library.setFirstPageAlone(book, null)
        assertNull(choices().firstAlone)
    }

    @Test
    fun firstPageAloneNamesTheFirstPageNotHidden() {
        library.setHiddenPages(book, setOf(0, 1, 3), names.size)
        assertNull(choices().firstShown)
        library.setFirstPageAlone(book, false)
        assertEquals("003.jpg", choices().firstShown)
        // With every page hidden the reader shows them all.
        library.setHiddenPages(book, names.indices.toSet(), names.size)
        assertEquals("001.jpg", choices().firstShown)
    }

    @Test
    fun choicesMadeOnlineNameTheFilesOwnPages() {
        // Online, pages 0 and 3 are not in the file.
        library.setPageCounts(book.id, PageCounts(7, 5, setOf(0, 3)))
        library.setHiddenPages(book, setOf(1), 7)
        library.setCoverPage(book, 4)
        library.setFirstPageAlone(book, true)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(2), paired = setOf(5)))
        val made = BookMetadata(cover = "003.jpg", alone = setOf("002.jpg"), pairedWithNext = setOf("004.jpg"), firstAlone = true, firstShown = "002.jpg")
        assertEquals(made, choices())
        library.countPages(book.id, 5)
        assertEquals(made, choices())
    }

    @Test
    fun theDirectionIsTheOneTheReaderApplies() {
        assertNull(choices().direction)
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_TTB))
        assertEquals(Direction(ReadingDirection.TTB, From.FOLDER), choices().direction)
        // Folders keeping no layouts: neither the folder's nor the book's own applies.
        library.setBookLayout(book, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL)))
        assertNull(choices(folder = null).direction)
        // The book's own layout without a chosen direction leaves it to detection, not to the folder.
        library.setBookLayout(book, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL), dirChosen = false))
        assertNull(choices().direction)
        library.setFolderLayout(folder, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL), dirChosen = false))
        library.setBookLayout(book, null)
        assertNull(choices().direction)
    }

    @Test
    fun continuousLeavesTheDirectionEmbeddedAsItWas() {
        val rtl = FolderLayout.Direction(ReaderLayout.DIR_RTL)
        library.setFolderLayout(folder, rtl.withMode(ReaderLayout.MODE_CONTINUOUS))
        assertEquals(Direction(ReadingDirection.RTL, From.FOLDER), choices().direction)
        library.setBookLayout(book, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL).withMode(ReaderLayout.MODE_CONTINUOUS)))
        assertEquals(Direction(ReadingDirection.RTL, From.BOOK), choices().direction)
    }

    @Test
    fun personalDataIsNeverEmbedded() {
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        library.addBookmark(Bookmark(book.path, "Book 1.cbz", 1, "private note", 1L, book.id))
        library.setHiddenPages(book, setOf(4), names.size)
        library.setAdjustments(book, Adjustments(10, 20, 30))
        val metadata = choices()
        assertEquals(BookMetadata(Direction(ReadingDirection.RTL, From.FOLDER)), metadata)
        val pages = names.mapIndexed { i, n -> OutputPage(n, 100L + i, source = n, sourceIndex = i, same = true) }
        val bytes = ComicInfoWriter.create(metadata, pages)
        val text = String(bytes, Charsets.UTF_8)
        for (absent in listOf("private note", "Bookmark", "Deleted", "Type=")) assertFalse(absent, text.contains(absent))
        val info = ComicInfo.parse(bytes)
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        assertEquals(5, info.pageCount)
        assertEquals(names, info.pages.map { it.key })
    }

    @Test
    fun unreviewedADetectedDirectionGoesInUnvettedOnlyWithoutAChosenOne() {
        val cover = DirectionDetection.Detected(ReadingDirection.RTL, DirectionDetection.Source.COVER)
        fun best(detected: DirectionDetection.Detected?) = EmbedChoices.best(library, book.id, folder, names, detected)
        assertEquals(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false), best(cover).direction)
        // Read from vetted embedded data: still vetted.
        assertEquals(true, best(DirectionDetection.Detected(ReadingDirection.LTR, DirectionDetection.Source.EMBEDDED)).direction?.vetted)
        assertNull(best(null).direction)
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        assertEquals(Direction(ReadingDirection.LTR, From.FOLDER), best(cover).direction)
        // A book never seen has no choices: only what was detected.
        assertEquals(BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false)), EmbedChoices.best(library, null, folder, names, cover))
    }

    /** What the file of [book] says already: every choice there is. */
    private val said = EmbeddedSeed(
        bound = true, direction = Direction(ReadingDirection.RTL, From.FOLDER), cover = 2, firstAlone = false, alone = setOf(1), paired = setOf(3)
    )

    @Test
    fun whatAFileNeverOpenedSaysGoesInAgain() {
        fun best(folder: String? = this.folder) = EmbedChoices.best(library, book.id, folder, names, null, said)
        val all = BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), cover = "003.jpg", alone = setOf("002.jpg"), pairedWithNext = setOf("004.jpg"), firstAlone = false, firstShown = "001.jpg")
        assertEquals(all, best())
        // Confirmed, it beats the folder's, as once the book is opened.
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        assertEquals(all, best())
        assertEquals(Direction(ReadingDirection.RTL, From.DETECTED, vetted = true), best(folder = null).direction)
        // What the library has goes first.
        library.setCoverPage(book, 4)
        library.setFirstPageAlone(book, true)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(0)))
        library.setBookLayout(book, FolderLayout.Direction(ReaderLayout.DIR_TTB))
        assertEquals(BookMetadata(Direction(ReadingDirection.TTB, From.BOOK), cover = "005.jpg", alone = setOf("001.jpg"), firstAlone = true, firstShown = "001.jpg"), best())
    }

    @Test
    fun onceReadInOnlyTheLibraryTellsSoAChoiceClearedStaysCleared() {
        said.apply(library, book, names.size, store = null)
        library.setCoverPage(book, null)
        assertNull(EmbedChoices.best(library, book.id, folder, names, null, said).cover)
    }

    @Test
    fun anUnconfirmedDirectionInTheFileStaysSo() {
        val unsure = EmbeddedSeed(direction = Direction(ReadingDirection.RTL, From.DETECTED, vetted = false))
        fun best() = EmbedChoices.best(library, book.id, folder, names, null, unsure).direction
        assertEquals(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false), best())
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        assertEquals(Direction(ReadingDirection.LTR, From.FOLDER), best())
    }

    @Test
    fun aPackedFoldersComicInfoFillsWhatTheFolderHasNoChoiceFor() {
        val loose = "$folder/Loose"
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        fun packed() = EmbedChoices.ofFolder(library, loose, folder, names, said)
        assertEquals(BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), cover = "003.jpg", alone = setOf("002.jpg"), pairedWithNext = setOf("004.jpg"), firstAlone = false, firstShown = "001.jpg"), packed())
        library.setFolderLayout(loose, FolderLayout.Direction(ReaderLayout.DIR_TTB))
        assertEquals(Direction(ReadingDirection.TTB, From.BOOK), packed().direction)
    }

    @Test
    fun aPackedFolderEmbedsItsOwnDirectionElseItsParents() {
        val loose = "$folder/Loose"
        assertNull(EmbedChoices.ofFolder(library, loose, folder).direction)
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        assertEquals(Direction(ReadingDirection.RTL, From.FOLDER), EmbedChoices.ofFolder(library, loose, folder).direction)
        assertNull(EmbedChoices.ofFolder(library, loose, null).direction)
        library.setFolderLayout(loose, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        assertEquals(Direction(ReadingDirection.LTR, From.BOOK), EmbedChoices.ofFolder(library, loose, folder).direction)
    }
}
