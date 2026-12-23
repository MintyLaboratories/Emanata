package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.reader.Spreads.Cover
import minty.emanata.reader.Spreads.Mark
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which of ComicInfo's page data the spread engine hears, and which it does not trust. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageMarksTest {
    private val names = (1..8).map { "Book/%02d.jpg".format(it) }
    private val nothing = emptyList<Mark?>()

    /** The `<Pages>` of [names], [count] of them, each with the attributes [extra] gives it. */
    private fun pages(count: Int = names.size, extra: (Int) -> String = { "" }): List<ComicInfo.Page> =
        ComicInfo.parse("<ComicInfo><Pages>" + (0 until count).joinToString("") { "<Page Image=\"$it\" ${extra(it)}/>" } + "</Pages></ComicInfo>").pages

    private fun only(vararg marks: Pair<Int, Mark>): List<Mark?> = List(names.size) { i -> marks.firstOrNull { it.first == i }?.second }

    private val double = "DoublePage=\"true\""

    @Test
    fun doublePagesAndCoversAreRead() {
        val extra = mapOf(0 to "Type=\"FrontCover\"", 1 to "Type=\"InnerCover Advertisement\"", 4 to "DoublePage=\"True\"", 7 to "Type=\"backcover\"")
        assertEquals(
            only(0 to Mark(Cover.FRONT), 1 to Mark(Cover.INNER), 4 to Mark(spread = true), 7 to Mark(Cover.BACK)),
            PageMarks.of(pages { extra[it].orEmpty() }, names)
        )
    }

    @Test
    fun otherTypesSayNothing() {
        val types = listOf("Story", "Advertisement", "Other", "Deleted")
        assertEquals(nothing, PageMarks.of(pages { "Type=\"${types[it % 4]}\" DoublePage=\"false\"" }, names))
    }

    @Test
    fun pagesThatDoNotFitTheBookAreNotTrusted() {
        val fourth = { i: Int -> if (i == 3) double else "" }
        assertEquals(only(3 to Mark(spread = true)), PageMarks.of(pages(extra = fourth), names))
        assertEquals("a page short", nothing, PageMarks.of(pages(7, fourth), names))
        assertEquals("a page over", nothing, PageMarks.of(pages(9, fourth), names))
        assertEquals("a page named twice", nothing, PageMarks.of(pages(extra = fourth).map { if (it.image == 7) it.copy(image = 6) else it }, names))
        assertEquals("counted from one", nothing, PageMarks.of(pages(extra = fourth).map { it.copy(image = it.image + 1) }, names))
    }

    @Test
    fun keysMustNameTheirPages() {
        fun keyed(key: (Int) -> String) = PageMarks.of(pages { i -> "Key=\"${key(i)}\"" + if (i == 3) " $double" else "" }, names)
        val marked = only(3 to Mark(spread = true))
        assertEquals(marked, keyed { names[it] })
        assertEquals("without the folder", marked, keyed { "%02d.JPG".format(it + 1) })
        assertEquals("another order", nothing, keyed { names[names.size - 1 - it] })
    }

    @Test
    fun aDoublePageGivenAsPortraitIsNone() {
        val sizes = mapOf(2 to "$double ImageWidth=\"1300\" ImageHeight=\"2000\"", 5 to "$double ImageWidth=\"2600\" ImageHeight=\"2000\"")
        assertEquals(only(5 to Mark(spread = true)), PageMarks.of(pages { sizes[it].orEmpty() }, names))
    }

    @Test
    fun doublePagesInARowMayBeHalvesUnlessTheirSizesSayOtherwise() {
        assertEquals(nothing, PageMarks.of(pages { if (it in 2..3) double else "" }, names))
        val wide = pages { if (it in 2..3) "$double ImageWidth=\"2600\" ImageHeight=\"2000\"" else "" }
        assertEquals(only(2 to Mark(spread = true), 3 to Mark(spread = true)), PageMarks.of(wide, names))
    }

    @Test
    fun coversOnMostPagesAreNotTrusted() {
        assertEquals(nothing, PageMarks.of(pages { if (it < 5) "Type=\"FrontCover\"" else "" }, names))
        assertEquals(4, PageMarks.of(pages { if (it < 4) "Type=\"FrontCover\"" else "" }, names).count { it?.cover == Cover.FRONT })
    }

    private inner class Book(private val info: ComicInfo?, override val isVector: Boolean = false) : PageSource {
        override val pageCount: Int get() = names.size
        override fun loadPage(index: Int, target: Target): Bitmap = throw UnsupportedOperationException()
        override fun pageName(index: Int): String = names[index]
        override fun comicInfo(cheapOnly: Boolean): ComicInfo? = info
        override fun close() = Unit
    }

    @Test
    fun marksFollowThePagesShown() {
        val info = ComicInfo(pages = pages { if (it == 4) double else "" })
        assertEquals(only(4 to Mark(spread = true)), PageMarks.read(Book(info)))
        // Counted with the hidden pages, given without them.
        assertEquals(listOf(null, null, null, Mark(spread = true), null, null), PageMarks.read(HiddenPages.wrap(Book(info), setOf(1, 6))))
        assertEquals(nothing, PageMarks.read(Book(null)))
        assertEquals(nothing, PageMarks.read(Book(info, isVector = true)))
    }
}
