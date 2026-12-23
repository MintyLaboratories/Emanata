package minty.emanata.testing

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import minty.emanata.ai.CoverTextDetector
import minty.emanata.ai.ScoreMap
import java.io.ByteArrayOutputStream

/** A wraparound cover read right to left, and a detector that finds its front. */
object CoverLooks {
    /** A detector known as [id] seeing a title on halves whose middle is red; [ran] runs with it. */
    fun titleOnRed(id: String = "usual", ran: () -> Unit): CoverTextDetector = coverText(id) { bitmap ->
        ran()
        val w = bitmap.width
        val h = bitmap.height
        val titled = bitmap.getPixel(w / 2, h / 2) == Color.RED
        ScoreMap(w, h, FloatArray(w * h) { i -> if (titled && i / w in h / 10 until h / 4 && i % w in w / 10 until w * 9 / 10) 0.9f else 0f })
    }

    fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** A PNG of a red front on the left beside a white back with an EAN-13 barcode. */
    fun wraparound(): ByteArray {
        val cover = Bitmap.createBitmap(1300, 1000, Bitmap.Config.ARGB_8888)
        for (y in 0 until 1000) for (x in 0 until 1300) cover.setPixel(x, y, if (x < 650) Color.RED else Color.WHITE)
        val matrix = MultiFormatWriter().encode("9780201379624", BarcodeFormat.EAN_13, 300, 120)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) if (matrix.get(x, y)) cover.setPixel(750 + x, 800 + y, Color.BLACK)
        return png(cover)
    }
}
