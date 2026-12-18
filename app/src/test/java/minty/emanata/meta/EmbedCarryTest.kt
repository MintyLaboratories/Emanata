package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An Emanata element a rebuild without "Embed metadata" carries to the new pages (#369 B). */
class EmbedCarryTest {

    private val match = Verdict(Seam.MATCH, 0.9)
    private val none = Verdict(Seam.NO_MATCH, 0.3)
    private val rtl = BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true)

    /** Source pages p1..p5.jpg, each of its own size and CRC-32. */
    private val source = (1..5).map { ArchiveEntry("p$it.jpg", 1000L + it, it - 1, 100L + it) }
    private val sourceNames = source.map { it.path }

    /** The element as written for [source]: cover p3, p1 alone, p4 paired with p5, seams after p1 and p4. */
    private fun element(entries: List<ArchiveEntry> = source, direction: BookMetadata.Direction? = rtl, firstAlone: Boolean? = null) = EmanataData(
        pages = PagesHash.of(entries, Xxh3Port), tool = "Emanata 0.9", written = "2026-01-02", direction = direction,
        cover = "p3.jpg", firstAlone = firstAlone, alone = setOf("p1.jpg"), pairs = listOf("p4.jpg" to "p5.jpg"),
        seams = listOf(EmanataData.Seam("p1.jpg", "p2.jpg", match, none), EmanataData.Seam("p4.jpg", "p5.jpg", none, match)),
        sizes = source.associate { it.path to it.size }
    )

    private fun info(data: EmanataData?) = ComicInfo.parse("<ComicInfo><Series>S</Series>${data?.xml().orEmpty()}</ComicInfo>")

    /** The new file's pages: each source page compacted to `.jxl` unless in [kept]; those in [left] left out. */
    private fun out(kept: Set<String> = emptySet(), left: Set<String> = emptySet()): List<OutputPage> =
        source.filter { it.path !in left }.mapIndexed { i, e ->
            val same = e.path in kept
            OutputPage(if (same) e.path else e.path.replace(".jpg", ".jxl"), if (same) e.size else 500L + i, source = e.path, sourceIndex = source.indexOf(e), same = same)
        }

    private fun entriesOf(pages: List<OutputPage>) = pages.mapIndexed { i, p -> ArchiveEntry(p.key, p.size, i, 900L + i) }

    private fun carry(info: ComicInfo, pages: List<OutputPage>, sourceEntries: List<ArchiveEntry> = source) =
        EmbedCarry.of(info, sourceNames, sourceEntries, pages, entriesOf(pages), Xxh3Port, "Emanata 1.0", "2026-12-18")

    @Test
    fun choicesFollowTheirPagesToTheNewNamesAndTheNewHash() {
        val pages = out(kept = setOf("p4.jpg", "p5.jpg"))
        val embed = carry(info(element()), pages)!!
        val data = embed.emanata!!
        assertEquals(PagesHash.of(entriesOf(pages), Xxh3Port), data.pages)
        assertEquals("Emanata 1.0", data.tool)
        assertEquals("2026-12-18", data.written)
        assertEquals(rtl, data.direction)
        assertEquals("p3.jxl", data.cover)
        assertEquals(setOf("p1.jxl"), data.alone)
        assertEquals(listOf("p4.jpg" to "p5.jpg"), data.pairs)
        // Seams only between pages written as they were: p1's was written anew.
        assertEquals(listOf(EmanataData.Seam("p4.jpg", "p5.jpg", none, match)), data.seams)
        // Read back as the reader does on open: bound, every choice on its page.
        val written = ComicInfo.parse("<ComicInfo>${data.xml()}</ComicInfo>")
        val seed = EmbeddedSeed.of(written, pages.map { it.key }, entriesOf(pages), Xxh3Port)!!
        assertTrue(seed.bound)
        assertEquals(2, seed.cover)
        assertEquals(setOf(0), seed.alone)
        assertEquals(setOf(3), seed.paired)
    }

    @Test
    fun theStandardFieldsAreLeftAsTheyAre() {
        val embed = carry(info(element()), out())!!
        // No direction and no cover: `Manga` and page types stay as the file has them.
        assertEquals(BookMetadata(), embed.metadata)
    }

    @Test
    fun aBookWithoutTheElementGetsNone() {
        assertNull(carry(info(null), out()))
    }

    @Test
    fun anElementThatWouldComeOutTheSameIsKeptAsItIs() {
        val pages = out(kept = sourceNames.toSet())
        // Pages copied under the same names, sizes and CRCs: the same hash, the same records.
        val same = element(entriesOf(pages))
        assertNull(carry(info(same), pages, sourceEntries = entriesOf(pages)))
    }

    @Test
    fun anElementOfVersionOneIsWrittenAgainAsTheCurrentVersion() {
        val pages = out(kept = sourceNames.toSet())
        val old = element(entriesOf(pages)).copy(version = 1, pages = PagesHash.of(entriesOf(pages), Xxh3Port, 1))
        val data = carry(info(old), pages, sourceEntries = entriesOf(pages))!!.emanata!!
        assertEquals(PagesHash.VERSION, data.version)
        assertEquals("p3.jpg", data.cover)
    }

    @Test
    fun choicesOnPagesLeftOutDrop() {
        val data = carry(info(element()), out(left = setOf("p3.jpg", "p1.jpg")))!!.emanata!!
        assertNull(data.cover)
        assertTrue(data.alone.isEmpty())
        assertEquals(listOf("p4.jxl" to "p5.jxl"), data.pairs)
    }

    @Test
    fun dataAlreadyStaleIsNotBoundToTheNewPages() {
        // Another tool replaced p3 and p5 since the element was written: the hash no longer matches.
        val changed = source.map { if (it.path == "p3.jpg" || it.path == "p5.jpg") ArchiveEntry(it.path, it.size + 7, it.index, 1) else it }
        val data = carry(info(element()), out(), sourceEntries = changed)!!.emanata!!
        // The cover and the pair name pages that are not the ones the data was written for.
        assertNull(data.cover)
        assertTrue(data.pairs.isEmpty())
        // Still the same pages by name and size: kept. The direction is the book's, kept too.
        assertEquals(setOf("p1.jxl"), data.alone)
        assertEquals(rtl, data.direction)
    }

    @Test
    fun theCarriedElementSplicesInPlaceAndTouchesNothingElse() {
        val xml = "<?xml version=\"1.0\"?>\n<ComicInfo>\n  <Series>S</Series>\n  <Pages>\n    <Page Image=\"0\" Key=\"p1.jpg\" Type=\"FrontCover\" />\n  </Pages>\n  ${element().xml("  ", "  ", "\n")}\n</ComicInfo>\n"
        val pages = out()
        val embed = carry(ComicInfo.parse(xml), pages)
        assertNotNull(embed)
        val spliced = String(ComicInfoSplice.splice(xml.toByteArray(), pages, embed = embed)!!)
        val read = ComicInfo.parse(spliced)
        assertEquals("p3.jxl", read.emanata!!.cover)
        assertEquals(1, Regex("<em:Emanata ").findAll(spliced).count())
        assertTrue("<Manga" !in spliced)
        assertEquals("FrontCover", read.pages.first().attribute("Type"))
    }

    @Test
    fun theBooksOwnFirstPageAloneStaysWhileItsFirstPageDoes() {
        val pages = out()
        val data = carry(info(element(firstAlone = false)), pages)!!.emanata!!
        assertEquals(false, data.firstAlone)
        assertTrue("first=\"paired\"" in data.xml())
        val written = ComicInfo.parse("<ComicInfo>${data.xml()}</ComicInfo>")
        assertEquals(false, EmbeddedSeed.of(written, pages.map { it.key }, entriesOf(pages), Xxh3Port)!!.firstAlone)
    }

    @Test
    fun theBooksOwnFirstPageAloneDropsWithItsFirstPage() {
        assertNull(carry(info(element(firstAlone = true)), out(left = setOf("p1.jpg")))!!.emanata!!.firstAlone)
    }

    @Test
    fun theBooksOwnFirstPageAloneDropsWhenThePagesHashNoLongerMatches() {
        val changed = source.map { if (it.path == "p3.jpg") ArchiveEntry(it.path, it.size + 7, it.index, 1) else it }
        assertNull(carry(info(element(firstAlone = false)), out(), sourceEntries = changed)!!.emanata!!.firstAlone)
    }
}
