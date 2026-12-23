package minty.emanata.ai

import android.graphics.Bitmap
import android.graphics.Color
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Which quick cleanup a book is offered, from the heads of three pages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiSuggestionTest {
    private fun jpeg(quality: Int) = DeJpegTest.jpeg(Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, quality)

    private val low = jpeg(89)
    private val fine = jpeg(90)
    private val png = TestImages.png(64, 96)

    private fun worth(vararg heads: ByteArray?) = AiSuggestion.worthCleaning(heads.toList())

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
        fun head(b: ByteArray) = b.copyOf(minOf(b.size, ImageHeaders.PREFIX_BYTES))
        val near = head(withMetadata(low, 48 * 1024))
        assertTrue(worth(near, near, near))
        val far = head(withMetadata(low, 64 * 1024))
        assertFalse(worth(far, far, far))
    }
}
