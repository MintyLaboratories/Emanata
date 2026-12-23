package minty.emanata.ai

import android.graphics.Bitmap
import android.graphics.Color
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun of(vararg heads: ByteArray?, kind: ChainKind = ChainKind.OTHER) = AiSuggestion.cleanup(heads.toList(), kind)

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
        assertEquals(BuiltInModels.QUICK, of(low, low, low))
        assertNull(of(fine, fine, fine))
    }

    @Test
    fun aMangaBookGetsTheMangaCleanup() {
        assertEquals(BuiltInModels.QUICK_MANGA, of(low, low, low, kind = ChainKind.MANGA))
        assertNull(of(fine, fine, fine, kind = ChainKind.MANGA))
    }

    @Test
    fun mostPagesJudgedDecide() {
        assertEquals(BuiltInModels.QUICK, of(low, png, low))
        assertEquals(BuiltInModels.QUICK, of(fine, low, low))
        assertNull(of(low, fine, png))
        assertNull(of(png, png, png))
        assertNull(of(low, null, null))
        // Shorter books: more than half.
        assertEquals(BuiltInModels.QUICK, of(low))
        assertNull(of(low, fine))
        assertEquals(BuiltInModels.QUICK, of(low, low))
        assertNull(of())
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
        assertEquals(BuiltInModels.QUICK, of(near, near, near))
        val far = head(withMetadata(low, 64 * 1024))
        assertNull(of(far, far, far))
    }
}
