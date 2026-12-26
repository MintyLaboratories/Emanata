package minty.emanata.testing

import android.graphics.Bitmap
import minty.emanata.compact.LibJxl
import minty.emanata.reader.Decoders
import minty.emanata.reader.JxlPageKernel
import minty.emanata.reader.JxlPages
import minty.emanata.reader.Target
import org.junit.rules.ExternalResource
import java.util.concurrent.atomic.AtomicInteger

/**
 * A page as Losslessly compact leaves it: a real JPEG XL by libjxl ([jxl], tools/dejpeg/fixtures.py) holding
 * [jpeg]. The JVM has no libjxl, so while a test runs, its JPEG ([Decoders.jpegOf], as [rebuild] gives it)
 * and its pixels ([JxlPages.kernel]) are what libjxl's own tools made of it.
 */
internal class CompactedPage : ExternalResource() {
    val jpeg: ByteArray = resource("page-q50.jpg")
    val jxl: ByteArray = resource("page-q50.jxl")

    /** The JPEG XL's pixels, near the JPEG's but not the same. */
    val pixels: Bitmap by lazy { Decoders.decode(resource("page-q50-jxl-decoded.png"), Target()) }

    /** [jxl] without the data to rebuild its JPEG, as other tools may leave it: the same pixels. */
    val without: ByteArray by lazy { withoutJpeg(jxl) }

    /** How many times a JPEG was to be rebuilt. */
    val rebuilds = AtomicInteger()

    /** What rebuilding a page's JPEG gives. */
    @Volatile
    var rebuild: (ByteArray) -> ByteArray? = ::held

    fun held(page: ByteArray): ByteArray? = jpeg.takeIf { page.contentEquals(jxl) }

    private val was = Decoders.jpegOf

    override fun before() {
        Decoders.jpegOf = {
            rebuilds.incrementAndGet()
            rebuild(it)
        }
        JxlPages.kernel = object : JxlPageKernel {
            override fun page(jxl: ByteArray, out: Bitmap, threads: Int, cores: Long, nice: Int, stop: LibJxl.Stop?): Int {
                if (!jxl.contentEquals(this@CompactedPage.jxl) && !jxl.contentEquals(without)) return 0
                val colors = IntArray(out.width * out.height)
                pixels.getPixels(colors, 0, out.width, 0, 0, out.width, out.height)
                out.setPixels(colors, 0, out.width, 0, 0, out.width, out.height)
                return LibJxl.PAGE_OPAQUE
            }
        }
    }

    override fun after() {
        Decoders.jpegOf = was
        JxlPages.kernel = null
    }

    companion object {
        const val W = 200
        const val H = 152

        private fun resource(name: String): ByteArray = CompactedPage::class.java.getResourceAsStream("/dejpeg/$name")!!.use { it.readBytes() }

        /** The JPEG XL container [jxl] less its `jbrd` box. */
        fun withoutJpeg(jxl: ByteArray): ByteArray {
            var out = ByteArray(0)
            var at = 0
            while (at < jxl.size) {
                val size = java.nio.ByteBuffer.wrap(jxl, at, 4).int.let { if (it == 0) jxl.size - at else it }
                if (String(jxl, at + 4, 4, Charsets.ISO_8859_1) != "jbrd") out += jxl.copyOfRange(at, at + size)
                at += size
            }
            return out
        }
    }
}
