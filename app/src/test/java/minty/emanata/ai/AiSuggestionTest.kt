package minty.emanata.ai

import android.graphics.Bitmap
import android.graphics.Color
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.reader.TestImages
import minty.emanata.testing.CompactedPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CancellationException

/** Which quick cleanup a book is offered, from three of its pages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiSuggestionTest {
    @get:Rule
    internal val compacted = CompactedPage()

    private fun jpeg(quality: Int) = DeJpegTest.jpeg(Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, quality)

    private val low = jpeg(89)
    private val fine = jpeg(90)
    private val png = TestImages.png(64, 96)

    /** A book of [pages], a null one not read, noting the pages whose start and whose whole file were read. */
    private class Book(private val pages: List<ByteArray?>) : PageSource {
        val heads = ArrayList<Int>()
        val whole = ArrayList<Int>()
        override val pageCount get() = pages.size

        override fun pageHead(index: Int): ByteArray? {
            heads += index
            return pages[index]?.let { it.copyOf(minOf(it.size, ImageHeaders.PREFIX_BYTES)) }
        }

        override fun pageBytes(index: Int): ByteArray? {
            whole += index
            return pages[index]
        }

        override fun loadPage(index: Int, target: Target): Bitmap = throw AssertionError("decoded")

        override fun close() {}
    }

    private fun worth(vararg pages: ByteArray?) = AiSuggestion.worthCleaning(Book(pages.toList())) { false }

    @Test
    fun threePagesInTheMiddleAreJudgedOrAllOfAShorterBook() {
        assertTrue(AiSuggestion.pages(0).isEmpty())
        assertEquals(0..0, AiSuggestion.pages(1))
        assertEquals(0..1, AiSuggestion.pages(2))
        assertEquals(0..2, AiSuggestion.pages(3))
        assertEquals(1..3, AiSuggestion.pages(4))
        assertEquals(1..3, AiSuggestion.pages(5))
        assertEquals(99..101, AiSuggestion.pages(200))
        for (n in 1..50) assertTrue("$n", AiSuggestion.pages(n).all { it in 0 until n })
    }

    @Test
    fun qualityBelowNinetyIsCleanedUp() {
        assertEquals(89, JpegQuality.of(JpegTables.parse(low)!!.luma))
        assertEquals(90, JpegQuality.of(JpegTables.parse(fine)!!.luma))
        assertTrue(worth(low, low, low))
        assertFalse(worth(fine, fine, fine))
    }

    @Test
    fun aMangaBookGetsTheMangaCleanup() {
        assertEquals(BuiltInModels.QUICK_MANGA, AiSuggestion.cleanup(ChainKind.MANGA))
        assertEquals(BuiltInModels.QUICK, AiSuggestion.cleanup(ChainKind.OTHER))
    }

    @Test
    fun mostPagesJudgedDecide() {
        assertTrue(worth(low, png, low))
        assertTrue(worth(fine, low, low))
        assertFalse(worth(low, fine, png))
        assertFalse(worth(png, png, png))
        assertFalse(worth(low, null, null))
        // Shorter books: more than half.
        assertTrue(worth(low))
        assertFalse(worth(low, fine))
        assertTrue(worth(low, low))
        assertFalse(worth())
    }

    @Test
    fun noPageIsReadOnceTheOthersDecide() {
        fun read(vararg pages: ByteArray?) = Book(pages.toList()).also { AiSuggestion.worthCleaning(it) { false } }
        assertEquals(listOf(0, 1), read(low, low, png).heads)
        assertEquals(listOf(0, 1), read(fine, png, low).heads)
        assertEquals(listOf(0, 1, 2), read(low, fine, low).heads)
        assertEquals("a JPEG's start tells", emptyList<Int>(), read(low, fine, low).whole)
    }

    @Test
    fun compactedPagesAreJudgedByTheJpegsTheyHold() {
        val jxl = compacted.jxl
        val book = Book(listOf(jxl, jxl, jxl))
        assertTrue(AiSuggestion.worthCleaning(book) { false })
        assertEquals("only those are read whole", listOf(0, 1), book.whole)
        assertEquals(2, compacted.rebuilds.get())
        assertTrue("mixed", worth(jxl, png, low))
        assertFalse("none held", worth(compacted.without, compacted.without, low))
        compacted.rebuild = { fine }
        assertFalse(worth(jxl, jxl, jxl))
        compacted.rebuild = { null }
        assertFalse("not rebuilt", worth(jxl, jxl, low))
    }

    @Test
    fun aCompactedPageThatCannotBeReadCountsAsFineAndACanceledBookIsLeft() {
        val jxl = compacted.jxl
        val closed = object : PageSource by Book(listOf(jxl, jxl, jxl)) {
            override fun pageBytes(index: Int): ByteArray = throw IOException("Source closed")
        }
        assertFalse(AiSuggestion.worthCleaning(closed) { false })
        val book = Book(listOf(jxl, jxl, jxl))
        var canceled = false
        compacted.rebuild = { p -> compacted.held(p).also { canceled = true } }
        assertThrows(CancellationException::class.java) { AiSuggestion.worthCleaning(book) { canceled } }
        assertEquals(listOf(0), book.heads)
    }

    /** [jpeg] with [bytes] of application segments before its tables, as long metadata is stored. */
    private fun withMetadata(jpeg: ByteArray, bytes: Int): ByteArray {
        val segment = ByteArray(16 * 1024).also {
            it[0] = 0xFF.toByte()
            it[1] = 0xE1.toByte()
            it[2] = ((it.size - 2) shr 8).toByte()
            it[3] = (it.size - 2).toByte()
        }
        val segments = (0 until bytes / segment.size).fold(ByteArray(0)) { all, _ -> all + segment }
        return jpeg.copyOf(2) + segments + jpeg.copyOfRange(2, jpeg.size)
    }

    @Test
    fun tablesAreFoundPastMetadataWithinTheHeadOnly() {
        val near = withMetadata(low, 48 * 1024)
        assertTrue(worth(near, near, near))
        val far = withMetadata(low, 64 * 1024)
        assertFalse(worth(far, far, far))
    }
}
