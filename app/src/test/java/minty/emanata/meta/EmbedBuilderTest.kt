package minty.emanata.meta

import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a new file embeds of the seam verdicts known for its source's pages, and of its book-wide choices. */
class EmbedBuilderTest {

    private val match = Verdict(Seam.MATCH, 0.9)
    private val none = Verdict(Seam.NO_MATCH, 0.3)

    /** Source pages a..e become 1..5; [changed] ones were written anew; [left] ones left out. */
    private fun pages(changed: Set<String> = emptySet(), left: Set<String> = emptySet()): List<OutputPage> =
        listOf("a", "b", "c", "d", "e").filter { it !in left }.mapIndexed { i, s ->
            OutputPage("${i + 1}.jpg", 100L + i, source = "$s.jpg", sourceIndex = i, same = s !in changed)
        }

    private val seams = listOf("a" to "b", "b" to "c", "c" to "d", "d" to "e").map { (a, b) -> EmanataData.Seam("$a.jpg", "$b.jpg", match, none) }

    private fun seamsOf(out: List<OutputPage>): List<Pair<String, String>> {
        val entries = out.mapIndexed { i, p -> ArchiveEntry(p.key, p.size, i, 7) }
        return EmbedBuilder.of(BookMetadata(), out, entries, Xxh3Port, null, null, seams).emanata!!.seams.map { it.a to it.b }
    }

    @Test
    fun knownSeamsOfPagesWrittenAsTheyWereGoInUnderTheirNewNames() {
        assertEquals(listOf("1.jpg" to "2.jpg", "2.jpg" to "3.jpg", "3.jpg" to "4.jpg", "4.jpg" to "5.jpg"), seamsOf(pages()))
        val data = EmbedBuilder.of(BookMetadata(), pages(), emptyList(), Xxh3Port, null, null, seams).emanata!!
        assertEquals(EmanataData.Seam("1.jpg", "2.jpg", match, none), data.seams.first())
        // Each page a seam names gets its byte size.
        assertEquals(listOf("1.jpg", "2.jpg", "3.jpg", "4.jpg", "5.jpg"), data.xml().lines().filter { "<em:Img" in it }.map { it.substringAfter("k=\"").substringBefore('"') })
    }

    @Test
    fun aPageWrittenAnewTakesItsSeamsWithIt() {
        assertEquals(listOf("1.jpg" to "2.jpg", "4.jpg" to "5.jpg"), seamsOf(pages(changed = setOf("c"))))
    }

    @Test
    fun aPageOfTheSamePictureKeepsItsSeamsAndTheFirstToldOfTwoCounts() {
        val enlarged = pages(changed = setOf("b", "c", "e")).map { if (it.source == "e.jpg") it else it.copy(pictured = true) }
        assertEquals("e is another picture", listOf("1.jpg" to "2.jpg", "2.jpg" to "3.jpg", "3.jpg" to "4.jpg"), seamsOf(enlarged))
        val told = EmanataData.Seam("b.jpg", "c.jpg", none, none)
        val data = EmbedBuilder.of(BookMetadata(), enlarged, emptyList(), Xxh3Port, null, null, listOf(told) + seams).emanata!!
        assertEquals(listOf(EmanataData.Seam("2.jpg", "3.jpg", none, none)), data.seams.filter { it.a == "2.jpg" })
    }

    @Test
    fun pagesNoLongerNextToEachOtherLoseTheirSeam() {
        // c left out: b and d now meet, but no verdict is known between them.
        assertEquals(listOf("1.jpg" to "2.jpg", "3.jpg" to "4.jpg"), seamsOf(pages(left = setOf("c"))))
    }

    @Test
    fun theBooksOwnFirstPageAloneGoesIn() {
        for (first in listOf(true, false, null)) {
            assertEquals(first, EmbedBuilder.of(BookMetadata(firstAlone = first), pages(), emptyList(), Xxh3Port, null, null).emanata!!.firstAlone)
        }
    }

    @Test
    fun firstPageAloneGoesInOnlyWhenTheFileStartsWithThePageItWasSetFor() {
        fun first(shown: String, out: List<OutputPage>) =
            EmbedBuilder.of(BookMetadata(firstAlone = false, firstShown = shown), out, emptyList(), Xxh3Port, null, null).emanata!!.firstAlone
        assertEquals(false, first("a.jpg", pages()))
        // a is hidden: kept in the file, it would take b's place as first; left out, b is first.
        assertEquals(null, first("b.jpg", pages()))
        assertEquals(false, first("b.jpg", pages(left = setOf("a"))))
    }

    @Test
    fun noneKnownNoneWritten() {
        val out = pages()
        assertEquals(emptyList<EmanataData.Seam>(), EmbedBuilder.of(BookMetadata(), out, emptyList(), Xxh3Port, null, null).emanata!!.seams)
    }
}
