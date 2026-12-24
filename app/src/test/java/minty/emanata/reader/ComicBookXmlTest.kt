package minty.emanata.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** ComicRack CE's ComicBook.xml stands in for a missing ComicInfo.xml, for ComicInfo's own fields only. */
class ComicBookXmlTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** As ComicRack CE serializes a `ComicBook`: ComicInfo's elements, then its library data. */
    private val comicBook = """
        <?xml version="1.0"?>
        <ComicBook xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:xsd="http://www.w3.org/2001/XMLSchema" Id="00000000-0000-0000-0000-000000000001" File="/books/Book.cbz">
          <Series>Sample Series</Series>
          <Number>3</Number>
          <Year>2001</Year>
          <Publisher>Sample Press</Publisher>
          <Manga>YesAndRightToLeft</Manga>
          <PageCount>2</PageCount>
          <Pages>
            <Page Image="0" Type="FrontCover" ImageWidth="1000" ImageHeight="1500" />
            <Page Image="1" />
          </Pages>
          <CurrentPage>1</CurrentPage>
          <LastPageRead>1</LastPageRead>
          <OpenCount>7</OpenCount>
          <Rating>4.5</Rating>
          <BookNotes>A private note</BookNotes>
          <BookOwner>Someone</BookOwner>
          <ColorAdjustment>Brightness=10</ColorAdjustment>
          <em:Emanata xmlns:em="urn:emanata:meta" v="2"><em:Book dir="rtl" from="book" vetted="true" /></em:Emanata>
        </ComicBook>
    """.trimIndent().toByteArray()

    private fun read(vararg entries: Pair<String, ByteArray>): ComicInfo? {
        val pages = arrayOf(Fixtures.entry("001.jpg"), Fixtures.entry("002.jpg"))
        val file = Fixtures.zip(File(tmp.root, "b${tmp.root.list()!!.size}.cbz"), *pages, *entries)
        return ZipReader(file, "UTF-8").use { ComicInfo.read(it) }
    }

    @Test
    fun withoutAComicInfoXmlItsComicInfoFieldsAreRead() {
        val info = read("ComicBook.xml" to comicBook)!!
        assertEquals("Sample Series", info.series)
        assertEquals("3", info.number)
        assertEquals(2001, info.year)
        assertEquals("Sample Press", info.publisher)
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        assertEquals(2, info.pageCount)
        assertEquals(listOf("FrontCover", null), info.pages.map { it.type })
        assertEquals(listOf("Series", "Number", "Year", "Publisher", "Manga", "PageCount"), info.fields.map { it.first })
    }

    @Test
    fun itsLibraryDataAndAnyEmanataDataAreNeverRead() {
        val info = read("ComicBook.xml" to comicBook)!!
        val names = info.fields.map { it.first.lowercase() }
        for (n in listOf("currentpage", "lastpageread", "opencount", "rating", "booknotes", "bookowner", "coloradjustment")) assertFalse(n, n in names)
        assertFalse(info.fields.any { it.second.contains("private") })
        // Emanata data is read only from a ComicInfo.xml.
        assertNull(info.emanata)
    }

    @Test
    fun aComicInfoXmlWinsAndItFillsOnlyWhatThatLacks() {
        val comicInfo = "<ComicInfo><Series>Own Series</Series><manga>No</manga><PageCount>0</PageCount></ComicInfo>".toByteArray()
        for (path in listOf("ComicInfo.xml", "sub/ComicInfo.xml")) {
            val info = read("ComicBook.xml" to comicBook, path to comicInfo)!!
            assertEquals("Own Series", info.series)
            // A value in any case counts, even one read as none.
            assertEquals(ComicInfo.Manga.NO, info.manga)
            assertEquals(0, info.pageCount)
            assertEquals("3", info.number)
            assertEquals(2001, info.year)
            assertEquals(listOf("Series", "manga", "PageCount", "Number", "Year", "Publisher"), info.fields.map { it.first })
            // Its pages, as the ComicInfo.xml has none.
            assertEquals(2, info.pages.size)
        }
        val withPages = "<ComicInfo><Pages><Page Image=\"0\" Type=\"Story\" /></Pages></ComicInfo>".toByteArray()
        assertEquals(listOf("Story"), read("ComicBook.xml" to comicBook, "ComicInfo.xml" to withPages)!!.pages.map { it.type })
        // Emanata data comes from the ComicInfo.xml only.
        val ours = "<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"2\"><em:Book cover=\"001.jpg\" /></em:Emanata></ComicInfo>".toByteArray()
        assertEquals("001.jpg", read("ComicBook.xml" to comicBook, "ComicInfo.xml" to ours)!!.emanata?.cover)
    }

    @Test
    fun itsPageCountAndPagesCountOnlyWhereTheyFitTheBook() {
        fun book(images: Int, vararg more: Pair<String, ByteArray>, xml: ByteArray = comicBook): ComicInfo {
            val entries = (1..images).map { Fixtures.entry("%03d.jpg".format(it)) } + more.map { Fixtures.entry(it.first, it.second) } + Fixtures.entry("ComicBook.xml", xml)
            val file = Fixtures.zip(File(tmp.root, "f${tmp.root.list()!!.size}.cbz"), *entries.toTypedArray())
            return ZipReader(file, "UTF-8").use { ComicInfo.read(it) }!!
        }
        // It says 2: one left out by a rebuild, or one added.
        for (images in listOf(1, 3)) {
            val info = book(images)
            assertEquals(0, info.pageCount)
            assertEquals(emptyList<ComicInfo.Page>(), info.pages)
            assertEquals(listOf("Series", "Number", "Year", "Publisher", "Manga"), info.fields.map { it.first })
            assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        }
        // Files that are no pages do not count.
        assertEquals(2, book(2, "notes.txt" to byteArrayOf(1), "__MACOSX/._001.jpg" to byteArrayOf(1), "@eaDir/001.jpg/SYNOFILE_THUMB_M.jpg" to byteArrayOf(1)).pageCount)
        // Pages in inner archives are not counted here: taken as it says.
        assertEquals(2, book(0, "1.cbz" to byteArrayOf(1)).pageCount)
        // Without a count, pages past the last one tell.
        val uncounted = "<ComicBook><Series>S</Series><Pages><Page Image=\"0\" /><Page Image=\"1\" /></Pages></ComicBook>".toByteArray()
        assertEquals(2, book(2, xml = uncounted).pages.size)
        assertEquals(0, book(1, xml = uncounted).pages.size)
    }

    @Test
    fun oneThatCannotBeReadLeavesTheOther() {
        assertEquals("Sample Series", read("ComicBook.xml" to comicBook, "ComicInfo.xml" to "<ComicInfo>".toByteArray())!!.series)
        assertEquals("Sample Series", read("ComicBook.xml" to comicBook, "ComicInfo.xml" to "<!DOCTYPE ComicInfo><ComicInfo><Series>Own</Series></ComicInfo>".toByteArray())!!.series)
        assertEquals("Own", read("ComicBook.xml" to "not xml".toByteArray(), "ComicInfo.xml" to "<ComicInfo><Series>Own</Series></ComicInfo>".toByteArray())!!.series)
    }

    @Test
    fun onlyFilesStoredBeforeTheLimitAreRead() {
        // Entry 0 is the page, 1 the ComicBook.xml, 2 the ComicInfo.xml.
        val file = Fixtures.zip(File(tmp.root, "limit.cbz"), Fixtures.entry("001.jpg"), Fixtures.entry("ComicBook.xml", comicBook), Fixtures.entry("ComicInfo.xml", "<ComicInfo><Title>T</Title></ComicInfo>".toByteArray()))
        ZipReader(file, "UTF-8").use { r ->
            assertNull(ComicInfo.read(r, before = 1))
            assertEquals("Sample Series", ComicInfo.read(r, before = 2)!!.series)
            assertNull(ComicInfo.read(r, before = 2)!!.fields.firstOrNull { it.first == "Title" })
            assertEquals("T", ComicInfo.read(r)!!.fields.first { it.first == "Title" }.second)
        }
    }

    @Test
    fun theNearestIsRead() {
        val other = "<ComicBook><Series>Deeper</Series></ComicBook>".toByteArray()
        assertEquals("Sample Series", read("sub/ComicBook.xml" to other, "ComicBook.xml" to comicBook)!!.series)
        assertNull(read())
    }

    @Test
    fun recognizesTheFileName() {
        assertTrue(ComicInfo.isComicBook("ComicBook.xml"))
        assertTrue(ComicInfo.isComicBook("Book/comicbook.XML"))
        assertFalse(ComicInfo.isComicBook("ComicInfo.xml"))
        assertFalse(ComicInfo.isComicInfo("ComicBook.xml"))
    }

    @Test
    fun standardOnlyKeepsComicInfoV21Fields() {
        val info = ComicInfo.parse("<ComicInfo><Title>T</Title><GTIN>1</GTIN><SeriesSort>S</SeriesSort><ty:Categories xmlns:ty=\"x\">c</ty:Categories></ComicInfo>")
        assertEquals(listOf("Title", "GTIN"), info.standardOnly().fields.map { it.first })
    }
}
