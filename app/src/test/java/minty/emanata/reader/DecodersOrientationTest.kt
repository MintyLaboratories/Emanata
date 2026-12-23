package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** A JPEG with an EXIF orientation decodes, previews and is sized as shown, through BitmapFactory as through ImageDecoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27, 34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DecodersOrientationTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** 64 x 32 as stored, each quarter a color of its own. */
    private val jpeg: ByteArray = run {
        val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        for (y in 0 until 32) for (x in 0 until 64) bitmap.setPixel(x, y, COLORS[(if (x < 32) 0 else 1) + (if (y < 16) 0 else 2)])
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }

    /** The stored quarters (0 top left, 1 top right, 2 bottom left, 3 bottom right) in [bitmap]'s own, in that order. */
    private fun quarters(bitmap: Bitmap): List<Int> = listOf(1 to 1, 3 to 1, 1 to 3, 3 to 3).map { (x, y) ->
        val c = bitmap.getPixel(bitmap.width * x / 4, bitmap.height * y / 4)
        COLORS.indices.minByOrNull { i ->
            val d = COLORS[i]
            listOf(Color.red(c) - Color.red(d), Color.green(c) - Color.green(d), Color.blue(c) - Color.blue(d)).sumOf { it * it }
        }!!
    }

    private fun assertShown(orientation: Int, bitmap: Bitmap) {
        assertArrayEquals("$orientation", shownSize(orientation), intArrayOf(bitmap.width, bitmap.height))
        assertEquals("$orientation", SHOWN.getValue(orientation), quarters(bitmap))
    }

    private fun shownSize(orientation: Int) = if (orientation >= 5) intArrayOf(32, 64) else intArrayOf(64, 32)

    @Test
    fun bytesInEveryOrientation() {
        for (orientation in 1..8) {
            val bytes = TestImages.oriented(jpeg, orientation)
            assertArrayEquals("$orientation", shownSize(orientation), Decoders.size(bytes))
            assertArrayEquals("$orientation", shownSize(orientation), Decoders.headerSize(bytes.inputStream()))
            assertShown(orientation, Decoders.decode(bytes, Target.NATIVE))
            assertShown(orientation, Decoders.preview(bytes)!!)
        }
    }

    // The host opens no file-backed ImageDecoder sources.
    @Test
    @Config(sdk = [27])
    fun filesWithTheFrameHeaderNearOrFar() {
        for (padding in listOf(0, 2)) {
            val file = temp.newFile().apply { writeBytes(TestImages.oriented(jpeg, 6, padding)) }
            assertArrayEquals("$padding", shownSize(6), Decoders.size(file))
            assertShown(6, Decoders.decode(file, Target.NATIVE))
        }
    }

    private companion object {
        val COLORS = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)

        /** By EXIF orientation, the stored quarter shown in each quarter. */
        val SHOWN = mapOf(
            1 to listOf(0, 1, 2, 3),
            2 to listOf(1, 0, 3, 2),
            3 to listOf(3, 2, 1, 0),
            4 to listOf(2, 3, 0, 1),
            5 to listOf(0, 2, 1, 3),
            6 to listOf(2, 0, 3, 1),
            7 to listOf(3, 1, 2, 0),
            8 to listOf(1, 3, 0, 2)
        )
    }
}
