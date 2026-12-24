package minty.emanata.compact

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.Target
import minty.emanata.testing.FakeJxl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** Compact on lossless pages whose metadata turns them, as the reader shows them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidImagesTurnedTest {
    private fun le(v: Int, bytes: Int) = ByteArray(bytes) { (v shr (8 * it)).toByte() }

    private fun chunk(kind: String, data: ByteArray) = kind.toByteArray() + le(data.size, 4) + data + ByteArray(data.size and 1)

    /** A TIFF structure holding [orientation] alone. */
    private fun exif(orientation: Int) = byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)

    /** A lossless WebP of 40 x 30 pixels holding [exif], its image as the platform encodes it. */
    private fun webp(exif: ByteArray): ByteArray {
        val random = Random(3)
        val bitmap = Bitmap.createBitmap(IntArray(40 * 30) { 0xFF000000.toInt() or random.nextInt(1 shl 24) }, 40, 30, Bitmap.Config.ARGB_8888)
        val plain = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, it) }.toByteArray()
        val image = String(plain, Charsets.ISO_8859_1).indexOf("VP8L")
        val body = "WEBP".toByteArray() + chunk("VP8X", le(0x08, 4) + le(39, 3) + le(29, 3)) + plain.copyOfRange(image, plain.size) + chunk("EXIF", exif)
        return "RIFF".toByteArray() + le(body.size, 4) + body
    }

    @Test
    fun aWebpTurnedByItsExifIsKept() {
        val turned = webp(exif(6))
        val shown = Decoders.decode(turned, Target.NATIVE)
        assertEquals("the reader turns it", 30 to 40, shown.width to shown.height)
        assertEquals("its pixels alone lie as stored", 40, AndroidImages.decode(turned)!!.width)
        val jxl = FakeJxl()
        assertNull(PageWork(jxl, AndroidImages).compact(turned))
        assertEquals(0, jxl.encodes)
        // Upright, its EXIF data holds it back no more than before.
        assertNotNull(AndroidImages.decode(webp(exif(1))))
        PageWork(jxl, AndroidImages).compact(webp(exif(1)))
        assertEquals(1, jxl.encodes)
    }

    @Test
    fun theOrientationIsReadWithAndWithoutItsLead() {
        assertEquals(8, ImageHeaders.webpOrientation(webp(exif(8))))
        assertEquals(3, ImageHeaders.webpOrientation(webp("Exif".toByteArray() + ByteArray(2) + exif(3))))
        assertEquals(1, ImageHeaders.webpOrientation(webp(ByteArray(5))))
        assertEquals(1, ImageHeaders.webpOrientation(webp(exif(6)).copyOf(40)))
    }
}
