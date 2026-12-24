package minty.emanata.meta

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ReadingDirection
import minty.emanata.data.SpreadOverrides
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PageSource
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.reader.StoredPages
import minty.emanata.reader.Target
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What embedded Emanata data still says of a book, and how it fills the library once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmbeddedSeedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var library: Library
    private val book = BookRef(BookId(0x77), "/books/Series/Book 1.cbz")
    private val names = (1..6).map { "%03d.jpg".format(it) }

    /** The book's archive: six pages of 100, 200, ... bytes, CRC 1..6, and a ComicInfo.xml. */
    private val entries = names.mapIndexed { i, n -> ArchiveEntry(n, (i + 1) * 100L, i, i + 1L) } + ArchiveEntry("ComicInfo.xml", 10, 6, 99)
    private val hash = PagesHash.of(entries, Xxh3Port)!!
    private val sizes = names.mapIndexed { i, n -> n to (i + 1) * 100L }.toMap()

    private val rtl = Direction(ReadingDirection.RTL, From.BOOK, vetted = true)
    private val match = Verdict(Seam.MATCH, 0.6)
    private val none = Verdict(Seam.NO_MATCH, 0.2)

    private val data = EmanataData(
        pages = hash,
        direction = rtl,
        cover = "003.jpg",
        firstAlone = false,
        alone = setOf("006.jpg"),
        pairs = listOf("001.jpg" to "002.jpg"),
        seams = listOf(EmanataData.Seam("004.jpg", "005.jpg", match, none)),
        sizes = sizes
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private fun info(data: EmanataData?, pages: String = "") =
        ComicInfo.parse("<ComicInfo><Pages>$pages</Pages>${data?.xml().orEmpty()}</ComicInfo>")

    private fun seed(data: EmanataData?, pageNames: List<String?> = names, entries: List<ArchiveEntry> = this.entries, pages: String = "") =
        EmbeddedSeed.of(info(data, pages), pageNames, entries, Xxh3Port)

    @Test
    fun noDataNoSeed() {
        assertNull(seed(null))
    }

    @Test
    fun whenThePagesHashMatchesEverythingHolds() {
        // Even without the sizes of the pages named.
        val s = seed(data.copy(sizes = emptyMap()))!!
        assertTrue(s.bound)
        assertEquals(rtl, s.direction)
        assertEquals(2, s.cover)
        assertEquals(false, s.firstAlone)
        assertEquals(setOf(5), s.alone)
        assertEquals(setOf(0), s.paired)
        assertEquals(mapOf(3 to (match to none)), s.seams)
    }

    @Test
    fun whenThePagesChangedOnlyPagesOfTheSameNameAndSizeKeepTheirFacts() {
        // Page 002 was re-encoded (another size): its pair goes; the cover, the seam and the page alone stay.
        val changed = entries.map { if (it.path == "002.jpg") ArchiveEntry(it.path, 222, it.index, 9) else it }
        val s = seed(data, entries = changed)!!
        assertFalse(s.bound)
        assertEquals(rtl, s.direction)
        assertEquals(2, s.cover)
        // "First page alone" was set for the pages as they were: it goes.
        assertNull(s.firstAlone)
        assertEquals(setOf(5), s.alone)
        assertTrue(s.paired.isEmpty())
        assertEquals(mapOf(3 to (match to none)), s.seams)
        // Without the sizes, nothing tied to a page can be trusted; the direction still can.
        val blind = seed(data.copy(sizes = emptyMap()), entries = changed)!!
        assertEquals(rtl, blind.direction)
        assertNull(blind.cover)
        assertTrue(blind.alone.isEmpty() && blind.paired.isEmpty() && blind.seams.isEmpty())
    }

    @Test
    fun pairsAndSeamsNeedTheirPagesStillNextToEachOther() {
        // A page put in between 004 and 005 (the hash differs too).
        val names = listOf("001.jpg", "002.jpg", "003.jpg", "004.jpg", "004b.jpg", "005.jpg", "006.jpg")
        val entries = this.entries + ArchiveEntry("004b.jpg", 50, 7, 50)
        val s = seed(data, names, entries)!!
        assertFalse(s.bound)
        assertTrue(s.seams.isEmpty())
        assertEquals(setOf(0), s.paired)
        assertEquals(setOf(6), s.alone)
        // A page gone: its seam and pair go with it.
        val gone = seed(data, names - "005.jpg", this.entries.filter { it.path != "005.jpg" })!!
        assertTrue(gone.seams.isEmpty())
    }

    @Test
    fun withoutCrcsTheNameAndSizeRuleDecides() {
        // TAR, or RAR and 7z as read today.
        val noCrc = entries.map { ArchiveEntry(it.path, it.size, it.index) }
        val s = seed(data, entries = noCrc)!!
        assertFalse(s.bound)
        assertEquals(2, s.cover)
        assertEquals(setOf(0), s.paired)
        assertEquals(mapOf(3 to (match to none)), s.seams)
    }

    @Test
    fun anotherHashVersionIsNotTrusted() {
        val s = seed(data.copy(version = PagesHash.VERSION + 1, sizes = emptyMap()))!!
        assertFalse(s.bound)
        assertNull(s.cover)
    }

    @Test
    fun eachVersionIsCheckedByItsOwnPageSet() {
        // A JPEG 2000 page counts in version 2 only: changing it leaves version 1 data bound.
        val withJp2 = entries + ArchiveEntry("007.jp2", 700, 7, 7)
        val changed = entries + ArchiveEntry("007.jp2", 777, 7, 8)
        val v1 = data.copy(version = 1, pages = PagesHash.of(withJp2, Xxh3Port, 1), sizes = emptyMap())
        assertTrue(seed(v1, entries = changed)!!.bound)
        val v2 = data.copy(version = 2, pages = PagesHash.of(withJp2, Xxh3Port, 2), sizes = emptyMap())
        assertTrue(seed(v2, entries = withJp2)!!.bound)
        assertFalse(seed(v2, entries = changed)!!.bound)
        // Synology's thumbnails count before version 3: without them only version 3 data stays bound.
        val littered = entries + ArchiveEntry("@eaDir/001.jpg/SYNOFILE_THUMB_M.jpg", 5, 7, 7)
        val counted = data.copy(version = 2, pages = PagesHash.of(littered, Xxh3Port, 2), sizes = emptyMap())
        assertTrue(seed(counted, entries = littered)!!.bound)
        assertFalse(seed(counted, entries = entries)!!.bound)
        val v3 = data.copy(version = 3, pages = PagesHash.of(littered, Xxh3Port, 3), sizes = emptyMap())
        assertTrue(seed(v3, entries = entries)!!.bound)
    }

    @Test
    fun pixelSizesComeFromPagesWhoseKeyAndByteSizeMatch() {
        val pages = "<Page Image=\"0\" Key=\"001.jpg\" ImageSize=\"100\" ImageWidth=\"1000\" ImageHeight=\"1500\" />" +
            // Another size: another page's numbers.
            "<Page Image=\"1\" Key=\"002.jpg\" ImageSize=\"999\" ImageWidth=\"1000\" ImageHeight=\"1500\" />" +
            // No Key, or no size.
            "<Page Image=\"2\" ImageSize=\"300\" ImageWidth=\"1000\" ImageHeight=\"1500\" />" +
            "<Page Image=\"3\" Key=\"004.jpg\" ImageWidth=\"1000\" ImageHeight=\"1500\" />" +
            // Beyond what ComicRack CE keeps, or none.
            "<Page Image=\"4\" Key=\"005.jpg\" ImageSize=\"500\" ImageWidth=\"40000\" ImageHeight=\"1500\" />" +
            "<Page Image=\"5\" Key=\"006.jpg\" ImageSize=\"600\" ImageWidth=\"0\" ImageHeight=\"1500\" />"
        val s = seed(data, pages = pages)!!
        assertEquals(listOf(0), s.sizes.keys.toList())
        assertArrayEquals(intArrayOf(1000, 1500), s.sizes[0])
    }

    @Test
    fun applyFillsOnlyWhatTheBookKeepsNothingFor() {
        val s = seed(data)!!
        s.apply(library, book, names.size, null)
        assertEquals(FolderLayout.Direction(ReaderLayout.DIR_RTL), library.bookLayout(book.id))
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(book.id))
        assertEquals(2, library.coverPage(book.id))
        assertEquals(SpreadOverrides(alone = setOf(5), paired = setOf(0)), library.spreadOverrides(book.id))
        assertEquals(false, library.firstPageAlone(book.id))
        assertTrue(library.embedSeeded(book.id))
    }

    @Test
    fun applyNeverReplacesALocalChoice() {
        val own = FolderLayout.Direction(ReaderLayout.DIR_LTR)
        library.setBookLayout(book, own)
        library.setCoverPage(book, 4)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(1)))
        library.setFirstPageAlone(book, true)
        seed(data)!!.apply(library, book, names.size, null)
        assertEquals(own, library.bookLayout(book.id))
        assertEquals("what the file says is known all the same", ReadingDirection.RTL, library.embeddedDirection(book.id))
        assertEquals(4, library.coverPage(book.id))
        assertEquals(SpreadOverrides(alone = setOf(1)), library.spreadOverrides(book.id))
        assertEquals(true, library.firstPageAlone(book.id))
        assertTrue(library.embedSeeded(book.id))
    }

    @Test
    fun anUnvettedDirectionIsNotStored() {
        seed(data.copy(direction = rtl.copy(vetted = false)))!!.apply(library, book, names.size, null)
        assertNull(library.bookLayout(book.id))
        assertNull(library.embeddedDirection(book.id))
        assertTrue(library.embedSeeded(book.id))
    }

    @Test
    fun spreadChoicesNeverOverlap() {
        val s = EmbeddedSeed(alone = setOf(3, 9), paired = setOf(0, 1, 2, 4, 5))
        // 1 overlaps 0's pair, 2 pairs with 3 (alone), 4 with 5 is kept, 5 overlaps it; 9 is past the end.
        assertEquals(SpreadOverrides(alone = setOf(3), paired = setOf(0, 4)), s.choices(6))
        // The last page has no page to pair with.
        assertEquals(SpreadOverrides(), EmbeddedSeed(paired = setOf(5)).choices(6))
    }

    @Test
    fun sizesAndSeamsFillOnlyTheUnknown() {
        val sizes = PageSizes(tmp.newFolder("sizes"))
        val seams = PageSeams(tmp.newFolder("seams"))
        val source = object : PageSource {
            override val pageCount = names.size
            override fun pageName(index: Int) = names[index]
            override fun loadPage(index: Int, target: Target): Bitmap = throw UnsupportedOperationException()
            override fun close() {}
        }
        val store = StoredPages(sizes, seams, "book", source)
        store.writeSizes(arrayOf(intArrayOf(7, 7), null, null, null, null, null))
        val other = PageSeams.Found(names.size).apply { set(0, none, none) }
        store.writeSeams(other)
        EmbeddedSeed(
            sizes = mapOf(0 to intArrayOf(1, 2), 1 to intArrayOf(3, 4)),
            seams = mapOf(0 to (match to match), 3 to (match to none))
        ).apply(library, book, names.size, store)
        val read = store.readSizes()
        assertArrayEquals(intArrayOf(7, 7), read[0])
        assertArrayEquals(intArrayOf(3, 4), read[1])
        assertNull(read[2])
        val found = store.readSeams()
        assertEquals(listOf(none, null, null, match, null), found.of(rightToLeft = false))
        assertEquals(listOf(none, null, null, none, null), found.of(rightToLeft = true))
    }
}
