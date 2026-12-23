package minty.emanata.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The private copies of pictures added as backgrounds: bounded, without metadata, and never found outside their folder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackgroundImagesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var images: BackgroundImages

    @Before
    fun setUp() {
        dir = File(folder.root, "kept")
        images = BackgroundImages(dir)
    }

    private fun picture(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        canvas.drawColor(Color.YELLOW)
        canvas.drawRect(0f, 0f, w / 2f, h / 2f, Paint().apply { color = Color.BLUE })
    }

    private fun encoded(b: Bitmap, format: Bitmap.CompressFormat) = ByteArrayOutputStream().also { b.compress(format, 90, it) }.toByteArray()

    private fun size(file: File) = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(file.path, it) }.let { it.outWidth to it.outHeight }

    /** [webp] with a part called [chunk] holding [data] added. */
    private fun withChunk(webp: ByteArray, chunk: String, data: ByteArray): ByteArray {
        val padded = data.size + data.size % 2
        val out = ByteBuffer.allocate(webp.size + 8 + padded).order(ByteOrder.LITTLE_ENDIAN)
        out.put(webp).put(chunk.toByteArray(Charsets.US_ASCII)).putInt(data.size).put(data)
        out.putInt(4, out.capacity() - 8)
        return out.array()
    }

    /** A black PNG of [w] x [h], one bit a pixel: small, whatever its size. */
    private fun blackPng(w: Int, h: Int, interlaced: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        fun chunk(name: String, data: ByteArray) {
            val body = name.toByteArray(Charsets.US_ASCII) + data
            val crc = java.util.zip.CRC32().apply { update(body) }.value.toInt()
            out.write(ByteBuffer.allocate(8 + body.size).putInt(data.size).put(body).putInt(crc).array())
        }
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(byteArrayOf(1, 0, 0, 0, if (interlaced) 1 else 0)).array())
        val rows = ByteArrayOutputStream()
        java.util.zip.DeflaterOutputStream(rows).use { z -> ByteArray(1 + (w + 7) / 8).let { row -> repeat(h) { z.write(row) } } }
        chunk("IDAT", rows.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    @Test
    fun aPictureIsKeptAsAWebpNamedByItsContent() {
        val name = images.keep(encoded(picture(60, 40), Bitmap.CompressFormat.PNG))!!
        assertTrue(BackgroundImages.isName(name))
        val file = images.file(name)!!
        assertEquals(dir, file.parentFile)
        assertEquals(60 to 40, size(file))
        assertEquals("RIFF", String(images.bytes(name)!!, 0, 4))
        // Nothing half-written is left beside it.
        assertEquals(listOf(file.name), dir.list()!!.toList())
        // The same picture again is the same copy, and the copy itself comes back unchanged.
        assertEquals(name, images.keep(encoded(picture(60, 40), Bitmap.CompressFormat.PNG)))
        assertEquals(name, images.keep(images.bytes(name)!!))
        assertEquals(1, dir.list()!!.size)
    }

    @Test
    fun aLargePictureIsShrunkToTheLimit() {
        val name = images.keep(encoded(picture(5000, 40), Bitmap.CompressFormat.JPEG))!!
        val (w, h) = size(images.file(name)!!)
        assertEquals(BackgroundImages.MAX_SIDE, w)
        assertEquals(31, h)
        assertTrue(images.file(name)!!.length() <= BackgroundImages.MAX_BYTES)
    }

    @Test
    fun aSmallFileOfAHugePictureIsBoundedOrRefused() {
        // 210 megapixels at most; a little under that is sampled down as it decodes.
        val huge = blackPng(15_000, 15_000)
        assertTrue(huge.size < 1_000_000)
        assertNull(images.keep(huge))
        assertFalse(dir.exists())
        assertEquals(BackgroundImages.MAX_SIDE to 3072, size(images.file(images.keep(blackPng(10_000, 8_000))!!)!!))
        assertNull(images.keep(blackPng(20, 20).also { ByteBuffer.wrap(it).putInt(16, Int.MAX_VALUE) }))
    }

    @Test
    fun aPictureItsDecoderHoldsWholeHasALowerLimit() {
        assertNotNull(images.keep(blackPng(3_000, 2_000, interlaced = true)))
        assertNull(images.keep(blackPng(8_000, 6_000, interlaced = true)))
        assertNotNull(images.keep(blackPng(8_000, 6_000)))
        val small = picture(60, 40)
        assertEquals(BackgroundImages.MAX_ROWS_PIXELS, BackgroundImages.maxPixels(encoded(small, Bitmap.CompressFormat.JPEG)))
        assertEquals(BackgroundImages.MAX_ROWS_PIXELS, BackgroundImages.maxPixels(encoded(small, Bitmap.CompressFormat.PNG)))
        @Suppress("DEPRECATION")
        assertEquals(BackgroundImages.MAX_WHOLE_PIXELS, BackgroundImages.maxPixels(encoded(small, Bitmap.CompressFormat.WEBP)))
        val progressive = encoded(small, Bitmap.CompressFormat.JPEG).also { b ->
            val at = (0 until b.size - 1).first { b[it] == 0xFF.toByte() && b[it + 1] == 0xC0.toByte() }
            b[at + 1] = 0xC2.toByte()
        }
        assertEquals(BackgroundImages.MAX_WHOLE_PIXELS, BackgroundImages.maxPixels(progressive))
    }

    @Test
    fun aCopyFromAThemeFileOrBackupIsNoLargerThanOneMadeHere() {
        val most = BackgroundImages.MAX_SIDE
        assertNotNull(images.keepCopy(blackPng(most, 100)))
        assertNull(images.keepCopy(blackPng(most + 1, 100)))
        assertNull(images.keepCopy(blackPng(100, most + 1)))
        assertNotNull(images.keep(blackPng(most + 1, 100)))
    }

    @Test
    fun whatIsNoPictureIsRefused() {
        assertNull(images.keep(ByteArray(0)))
        assertNull(images.keep("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
        // A kind the app reads, but not one taken here.
        assertNull(images.keep("GIF89a".toByteArray() + ByteArray(40)))
        assertNull(images.keep(encoded(picture(60, 40), Bitmap.CompressFormat.PNG).copyOf(20)))
        assertFalse(dir.exists())
    }

    @Test
    fun aStreamThatNeverEndsIsLetGo() {
        val endless = object : InputStream() {
            override fun read() = 7
            override fun read(b: ByteArray, off: Int, len: Int) = len
        }
        assertNull(images.keep(endless))
    }

    @Test
    fun metadataIsNotKept() {
        val plain = images.bytes(images.keep(encoded(picture(60, 40), Bitmap.CompressFormat.PNG))!!)!!
        val told = withChunk(plain, "EXIF", "where it was taken".toByteArray())
        val name = images.keep(told)
        assertNotNull(name)
        val kept = images.bytes(name!!)!!
        assertFalse(String(kept, Charsets.ISO_8859_1).contains("where it was taken"))
        assertEquals(60 to 40, size(images.file(name)!!))
    }

    @Test
    fun aNameLeadsNowhereElse() {
        File(folder.root, "secret.webp").writeText("x")
        dir.mkdirs()
        for (name in listOf("../secret", "", "x", "A".repeat(32), "0".repeat(31), "0".repeat(32) + "\n")) {
            assertFalse(name, BackgroundImages.isName(name))
            assertNull(name, images.file(name))
        }
        assertNull(images.file("0".repeat(32)))
    }

    @Test
    fun trimKeepsWhatIsUsedOrNew() {
        val used = images.keep(encoded(picture(60, 40), Bitmap.CompressFormat.PNG))!!
        val old = images.keep(encoded(picture(61, 40), Bitmap.CompressFormat.PNG))!!
        val fresh = images.keep(encoded(picture(62, 40), Bitmap.CompressFormat.PNG))!!
        for (name in listOf(used, old)) images.file(name)!!.setLastModified(1_000_000)
        images.trim(setOf(used), before = 2_000_000)
        assertEquals(listOf(true, false, true), listOf(used, old, fresh).map { images.file(it) != null })
        // Kept again, an old copy counts as new.
        val bytes = images.bytes(used)!!
        assertEquals(used, images.keep(bytes))
        images.trim(emptySet(), before = 2_000_000)
        assertArrayEquals(bytes, images.bytes(used))
    }
}
