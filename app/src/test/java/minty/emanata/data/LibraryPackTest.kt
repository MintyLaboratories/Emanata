package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiChain
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import minty.emanata.ai.ModelCatalog
import minty.emanata.reader.Adjustments
import minty.emanata.testing.toggleFavorite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What was kept for a folder of loose images and its images goes to the book they were packed into. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryPackTest {

    private lateinit var library: Library

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        library = Library(context)
    }

    private val folder = "/books/Loose"
    private val images = (1..4).map { BookRef(BookId(0x100L + it), "$folder/$it.jpg") }
    private val book = BookRef(BookId(0xb00), "/books/Loose.cbz")
    private val other = BookRef(BookId(0xc00), "/books/Other.cbz")

    private fun carry(shared: Set<BookId> = emptySet()) = library.carryFolder(folder, images, book, images.size, shared)

    @Test
    fun theFoldersFavoriteBecomesTheBooksInItsPlace() {
        library.toggleFavorite(other)
        library.toggleFavoriteFolder(folder)
        library.toggleFavoriteFolder("/books/Else")
        carry()
        assertTrue(library.isFavorite(book.id))
        assertFalse(library.isFavoriteFolder(folder))
        assertEquals(listOf("/books/Else", book.path, other.path), library.favoriteItems().map { it.path })
    }

    @Test
    fun anImagesFavoriteMakesTheBookOne() {
        library.toggleFavorite(images[2])
        carry()
        assertTrue(library.isFavorite(book.id))
        assertFalse(library.isFavorite(images[2].id))
    }

    @Test
    fun aFolderKeptKeepsAllItHadTheBookTakingCopies() {
        library.toggleFavoriteFolder(folder)
        library.toggleFavorite(images[2])
        library.addBookmark(Bookmark(images[3].path, "4.jpg", 0, "last", 10, images[3].id))
        library.setReadMany(images, true)
        library.addHistory(HistoryItem(images[1].path, "2.jpg", 0, 1, 200, images[1].id))
        library.carryFolder(folder, images, book, images.size, keep = true)
        assertTrue(library.isFavorite(book.id))
        assertTrue(library.isRead(book.id))
        assertEquals(listOf(3), library.bookmarksFor(book.id).map { it.page })
        assertEquals(1, library.historyFor(book.id)!!.page)
        assertTrue(library.isFavoriteFolder(folder))
        assertTrue(library.isFavorite(images[2].id))
        assertEquals(listOf("last"), library.bookmarksFor(images[3].id).map { it.note })
        assertTrue(library.isRead(images[0].id))
        assertEquals(0, library.historyFor(images[1].id)!!.page)
    }

    @Test
    fun theBookIsReadOnlyWhenEveryImageWas() {
        library.setReadMany(images.take(3), true)
        carry()
        assertFalse(library.isRead(book.id))
        library.setRead(images[3], true)
        carry()
        assertTrue(library.isRead(book.id))
    }

    @Test
    fun historyResumesAtTheImageReadLast() {
        library.addHistory(HistoryItem(other.path, "Other.cbz", 3, 9, 50, other.id))
        library.addHistory(HistoryItem(images[0].path, "1.jpg", 0, 1, 100, images[0].id))
        library.addHistory(HistoryItem(images[2].path, "3.jpg", 0, 1, 300, images[2].id))
        library.addHistory(HistoryItem(images[1].path, "2.jpg", 0, 1, 200, images[1].id))
        carry()
        val item = library.historyFor(book.id)!!
        assertEquals(2, item.page)
        assertEquals(4, item.total)
        assertEquals(300, item.time)
        assertEquals("Loose.cbz", item.name)
        // In the place of the folder's newest row, before the other book's.
        assertEquals(book.id, library.history().first { it.id !in images.map { i -> i.id } }.id)
    }

    @Test
    fun bookmarksAndHiddenImagesMoveToTheirPages() {
        library.addBookmark(Bookmark(images[3].path, "4.jpg", 0, "last", 10, images[3].id))
        library.addBookmark(Bookmark(images[1].path, "2.jpg", 0, "hidden one", 20, images[1].id))
        library.addBookmark(Bookmark(images[2].path, "3.jpg", 0, "third", 30, images[2].id))
        library.setHiddenPages(images[1], setOf(0), 1)
        library.addHistory(HistoryItem(images[3].path, "4.jpg", 0, 1, 100, images[3].id))
        carry()
        assertEquals(setOf(1), library.hiddenPages(book.id))
        // Counted as shown: page 3 is the third shown; the hidden image's bookmark joins the next page shown.
        val marks = library.bookmarksFor(book.id)
        assertEquals(listOf(1, 2), marks.map { it.page })
        assertEquals("third\nhidden one", marks[0].note)
        assertEquals("last", marks[1].note)
        assertEquals(2, library.historyFor(book.id)!!.page)
        assertEquals(3, library.historyFor(book.id)!!.total)
    }

    @Test
    fun theFoldersLayoutAndTallAnswerBecomeTheBooks() {
        val layout = FolderLayout.Frozen(ReaderLayout(mode = ReaderLayout.MODE_CONTINUOUS, dir = ReaderLayout.DIR_TTB))
        library.setFolderLayout(folder, layout)
        library.setFolderTallStrip(folder, true)
        carry()
        assertEquals(layout, library.bookLayout(book.id))
        assertEquals(true, library.tallStrip(book.id))
        assertEquals(true, library.kept()[book.id]?.settings)
        assertEquals(book.path, library.pathOf(book.id))
    }

    @Test
    fun adjustmentsComeFromTheImageReadLast() {
        library.setAdjustments(images[0], Adjustments(10, 0, 0))
        library.setAdjustments(images[2], Adjustments(20, 0, 0))
        carry()
        assertEquals(10, library.adjustmentsFor(book.id)!!.brightness)
        library.addHistory(HistoryItem(images[2].path, "3.jpg", 0, 1, 100, images[2].id))
        carry()
        assertEquals(20, library.adjustmentsFor(book.id)!!.brightness)
    }

    @Test
    fun imagesCopiedElsewhereKeepTheirFavoriteAndBookmarks() {
        library.toggleFavorite(images[1])
        library.toggleFavorite(images[2])
        library.addBookmark(Bookmark(images[1].path, "2.jpg", 0, "kept", 10, images[1].id))
        library.addBookmark(Bookmark(images[2].path, "3.jpg", 0, "moved", 20, images[2].id))
        carry(shared = setOf(images[1].id))
        assertTrue(library.isFavorite(book.id))
        assertTrue(library.isFavorite(images[1].id))
        assertFalse(library.isFavorite(images[2].id))
        assertEquals(listOf("kept"), library.bookmarksFor(images[1].id).map { it.note })
        assertTrue(library.bookmarksFor(images[2].id).isEmpty())
        assertEquals(listOf(1 to "kept", 2 to "moved"), library.bookmarksFor(book.id).map { it.page to it.note })
    }

    @Test
    fun identicalImagesAreToldApartByName() {
        // Pages 1 and 3 are one image: what was kept under the third's name goes to page 3.
        val same = images[0].id
        val pages = listOf(images[0], images[1], BookRef(same, "$folder/3.jpg"), images[3])
        library.addBookmark(Bookmark("$folder/3.jpg", "3.jpg", 0, "third", 10, same))
        library.addHistory(HistoryItem("$folder/3.jpg", "3.jpg", 0, 1, 100, same))
        library.setHiddenPages(images[1], setOf(0), 1)
        library.carryFolder(folder, pages, book, pages.size)
        // Counted as shown: page 2 is hidden.
        assertEquals(listOf(1), library.bookmarksFor(book.id).map { it.page })
        assertEquals(1, library.historyFor(book.id)!!.page)
        // Hidden by ID: every copy of a hidden image is hidden.
        library.setHiddenPages(BookRef(same, "$folder/1.jpg"), setOf(0), 1)
        library.carryFolder(folder, pages, book, pages.size)
        assertEquals(setOf(0, 1, 2), library.hiddenPages(book.id))
    }

    @Test
    fun theBookRunsTheChainTheFolderRan() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.aiEnabled = true
        val picks = AiPicks(mapOf(AiStep.ARTIFACTS to ModelCatalog.forStep(AiStep.ARTIFACTS).first().id))
        library.setFolderAiPicks(folder, picks)
        fun ofFolder() = AiChain.forBook(prefs, null, ChainKind.OTHER, library.folderAiPicks(folder))
        fun ofBook() = AiChain.forBook(prefs, library.aiPicks(book.id), ChainKind.OTHER)
        carry()
        assertEquals("the folder's cleanup and the default upscaler", 2, ofFolder().size)
        assertEquals(ofFolder(), ofBook())
        assertEquals(true, library.kept()[book.id]?.settings)
        // The default's upscaler changes: the book follows it, as the folder did.
        prefs.setAiModel(AiStep.UPSCALE, ModelCatalog.forStep(AiStep.UPSCALE).last().id)
        assertEquals(ofFolder(), ofBook())
        assertEquals(ModelCatalog.forStep(AiStep.UPSCALE).last(), ofBook().last())
        // It pauses with image processing, as the folder's did, even with every step picked.
        library.setFolderAiPicks(folder, AiPicks.NONE.with(AiStep.ARTIFACTS, picks.id(AiStep.ARTIFACTS)))
        carry()
        assertEquals(1, ofBook().size)
        prefs.aiEnabled = false
        assertTrue(ofFolder().isEmpty())
        assertTrue(ofBook().isEmpty())
    }

    @Test
    fun aFolderWithNoModelPickedLeavesTheBookItsOwn() {
        library.setAiPicks(book, AiPicks.NONE)
        library.setFolderAiPicks(folder, AiPicks())
        carry()
        assertEquals(AiPicks.NONE, library.aiPicks(book.id))
    }

    /** Has the book, packed from the same images before, read to page 2 of its 3 shown, its second page hidden. */
    private fun keepBook() {
        library.setHiddenPages(book, setOf(1), images.size)
        library.addHistory(HistoryItem(book.path, "Loose.cbz", 2, 3, 500, book.id))
        library.addBookmark(Bookmark(book.path, "Loose.cbz", 1, "book's", 10, book.id))
        library.addBookmark(Bookmark(book.path, "Loose.cbz", 2, "last", 20, book.id))
        library.setRead(book, true)
        library.setAdjustments(book, Adjustments(30, 0, 0))
        library.setBookLayout(book, FolderLayout.Direction(ReaderLayout.DIR_RTL))
    }

    /** Gives the folder a hidden image, a place and bookmarks of its own. */
    private fun keepImages() {
        library.setHiddenPages(images[0], setOf(0), 1)
        library.addHistory(HistoryItem(images[1].path, "2.jpg", 0, 1, 900, images[1].id))
        library.addBookmark(Bookmark(images[2].path, "3.jpg", 0, "folder's", 30, images[2].id))
        library.addBookmark(Bookmark(images[3].path, "4.jpg", 0, "last", 40, images[3].id))
        library.setAdjustments(images[1], Adjustments(10, 0, 0))
    }

    @Test
    fun aFolderKeptAddsItsDataToTheBooksOwn() {
        library.setFavorite(book, true)
        library.setFavorite(other, true)
        keepBook()
        keepImages()
        library.toggleFavoriteFolder(folder)
        library.setFolderLayout(folder, FolderLayout.Direction(ReaderLayout.DIR_LTR))
        library.setFolderTallStrip(folder, true)
        library.setChainKind(book, ChainKind.MANGA)
        library.setFolderChainKind(folder, ChainKind.OTHER)
        library.setAiPicks(book, AiPicks.NONE)
        library.setFolderAiPicks(folder, AiPicks(mapOf(AiStep.ARTIFACTS to ModelCatalog.forStep(AiStep.ARTIFACTS).first().id)))
        val again = BookRef(book.id, "/books/Loose (2).cbz")
        // Packed once more, nothing changes.
        repeat(2) {
            library.carryFolder(folder, images, again, images.size, keep = true)
            assertEquals("the book in its own place", listOf(folder, other.path, again.path), library.favoriteItems().map { it.path })
            assertTrue(library.isRead(book.id))
            assertEquals(setOf(0, 1), library.hiddenPages(book.id))
            // Two pages are left: the third image's and the last's, the book having read further.
            val row = library.history().single { it.id == book.id }
            assertEquals(Triple(1, 2, 900L), Triple(row.page, row.total, row.time))
            assertEquals(listOf(0 to "book's", 1 to "last"), library.bookmarksFor(book.id).map { it.page to it.note }.sortedBy { it.first })
            assertEquals(30, library.adjustmentsFor(book.id)!!.brightness)
            assertEquals(FolderLayout.Direction(ReaderLayout.DIR_RTL), library.bookLayout(book.id))
            assertEquals(ChainKind.MANGA, library.chainKind(book.id))
            assertEquals(AiPicks.NONE, library.aiPicks(book.id))
            assertEquals("the folder's where the book has none", true, library.tallStrip(book.id))
            assertEquals(again.path, library.pathOf(book.id))
        }
        assertEquals(listOf("folder's"), library.bookmarksFor(images[2].id).map { it.note })
        assertEquals(900, library.historyFor(images[1].id)!!.time)
        assertEquals(setOf(0), library.hiddenPages(images[0].id))
    }

    @Test
    fun aFolderKeptGivesItsPlaceAndBookmarksToABookReadLess() {
        library.setRead(book, true)
        library.addHistory(HistoryItem(book.path, "Loose.cbz", 1, 4, 500, book.id, again = true))
        library.addBookmark(Bookmark(book.path, "Loose.cbz", 0, "book's", 10, book.id))
        library.addHistory(HistoryItem(images[2].path, "3.jpg", 0, 1, 900, images[2].id))
        library.addBookmark(Bookmark(images[3].path, "4.jpg", 0, "folder's", 20, images[3].id))
        library.carryFolder(folder, images, book, images.size, keep = true)
        assertEquals(2, library.history().single { it.id == book.id }.page)
        assertEquals(setOf(0 to "book's", 3 to "folder's"), library.bookmarksFor(book.id).map { it.page to it.note }.toSet())
        assertFalse("still being read again", library.isFinished(book.id))
        library.addHistory(HistoryItem(images[3].path, "4.jpg", 0, 1, 1000, images[3].id))
        library.carryFolder(folder, images, book, images.size, keep = true)
        assertEquals(3, library.historyFor(book.id)!!.page)
        assertTrue("read to its end", library.isFinished(book.id))
    }

    @Test
    fun aBookPackedFromAFolderLeftAtTheFirstHalfOfItsLastImageGoesOnThere() {
        library.addHistory(HistoryItem(images[3].path, "4.jpg", 0, 1, 900, images[3].id, half = true))
        for (again in listOf(false, true)) {
            library.carryFolder(folder, images, book, images.size, keep = true)
            assertEquals("packed again: $again", 3, library.historyFor(book.id)!!.place)
        }
        // The image is hidden: the page in its place was not left at a half.
        library.forgetBooks(setOf(book.id))
        library.setHiddenPages(images[3], setOf(0), 1)
        carry()
        assertEquals(0, library.historyFor(book.id)!!.place)
    }

    /** All its images hidden, all are shown. */
    @Test
    fun aFolderKeptWithEveryImageHiddenIsPackedAgainAlike() {
        for (image in images) library.setHiddenPages(image, setOf(0), 1)
        library.addHistory(HistoryItem(images[2].path, "3.jpg", 0, 1, 900, images[2].id))
        for (i in 1..3) library.addBookmark(Bookmark(images[i].path, "${i + 1}.jpg", 0, "$i", 20, images[i].id))
        repeat(2) {
            library.carryFolder(folder, images, book, images.size, keep = true)
            assertEquals(2 to 4, library.historyFor(book.id)!!.let { it.page to it.total })
            assertEquals(listOf(1, 2, 3), library.bookmarksFor(book.id).map { it.page })
        }
    }

    /** The bookmark of a page hidden in the book goes to the next page, where the book may have its own. */
    @Test
    fun aFolderKeptKeepsABookmarkTheBookHasAnotherInPlaceOf() {
        library.setHiddenPages(book, setOf(0), images.size)
        library.addBookmark(Bookmark(book.path, "Loose.cbz", 0, "book's", 10, book.id))
        library.addBookmark(Bookmark(images[0].path, "1.jpg", 0, "folder's", 20, images[0].id))
        repeat(2) {
            library.carryFolder(folder, images, book, images.size, keep = true)
            assertEquals(listOf(0 to "book's"), library.bookmarksFor(book.id).map { it.page to it.note })
            assertEquals(listOf("folder's"), library.bookmarksFor(images[0].id).map { it.note })
        }
        // Once the folder goes, both are the book's.
        carry()
        assertEquals(listOf(0 to setOf("book's", "folder's")), library.bookmarksFor(book.id).map { it.page to it.note.lines().toSet() })
        assertEquals(emptyList<Bookmark>(), library.bookmarksFor(images[0].id))
    }

    @Test
    fun aFolderThatGoesJoinsItsDataToThatOfTheBook() {
        keepBook()
        keepImages()
        carry()
        assertTrue(library.isRead(book.id))
        assertEquals(setOf(0, 1), library.hiddenPages(book.id))
        // Two pages are left: the third image's and the last's, the book having read further.
        val row = library.history().single { it.id == book.id }
        assertEquals(1, row.page)
        assertEquals(2, row.total)
        assertEquals(900, row.time)
        val marks = library.bookmarksFor(book.id).associate { it.page to it.note.lines().toSet() }
        assertEquals(mapOf(0 to setOf("book's", "folder's"), 1 to setOf("last")), marks)
        assertTrue(library.bookmarksFor(images[2].id).isEmpty())
        assertEquals("the folder's first", 10, library.adjustmentsFor(book.id)!!.brightness)
        assertEquals("its own where the folder has none", FolderLayout.Direction(ReaderLayout.DIR_RTL), library.bookLayout(book.id))
    }

    @Test
    fun nothingKeptCarriesNothing() {
        carry()
        assertFalse(library.hasData(book.id))
        assertNull(library.bookLayout(book.id))
    }
}
