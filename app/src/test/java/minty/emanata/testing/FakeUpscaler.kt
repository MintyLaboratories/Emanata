package minty.emanata.testing

import android.graphics.Bitmap
import minty.emanata.ai.PageUpscaler
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.files.FileWork
import minty.emanata.reader.Decoders
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Target
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException

/**
 * Stands in for the AI models of an Upscale run: a page comes out [UpscaleChain.scale] times
 * larger, each pixel repeated, unless [answer] says otherwise for the n-th page asked for (from 0),
 * or [becomes] for its file.
 */
class FakeUpscaler : PageUpscaler {
    /** Pages asked for, those refused by [answer] too. */
    var asked = 0

    /** Pages made. */
    var made = 0
    var closed = 0

    /** Milliseconds each page says it took. */
    var takes = 0L
    var letGos = 0

    /** The sides each page made says it had; null as if they were not told. */
    var sides: SpreadSeams.Sides? = null

    /** What becomes of a page in place of its enlargement; null for that. */
    var answer: (Int) -> Upscaled? = { null }

    /** What becomes of the page an image file holds; null as for [answer]. */
    var becomes: (ByteArray) -> Upscaled? = { null }

    /** Why no page may start, asked each time. */
    var waits: () -> FileWork.Pause? = { null }

    override fun waitsFor() = waits()

    override fun upscale(file: ByteArray, chain: UpscaleChain, canceled: () -> Boolean): Upscaled {
        answer(asked++)?.let { return it }
        becomes(file)?.let { return it }
        if (canceled()) throw CancellationException()
        val page = Decoders.decode(file, Target())
        val s = chain.scale
        val px = IntArray(page.width * page.height).also { page.getPixels(it, 0, page.width, 0, 0, page.width, page.height) }
        val out = IntArray(px.size * s * s) { px[it / (page.width * s) / s * page.width + it % (page.width * s) / s] }
        made++
        return Upscaled.Made(Bitmap.createBitmap(page.width * s, page.height * s, Bitmap.Config.ARGB_8888).apply { setPixels(out, 0, width, 0, 0, width, height) }, false, takes, sides)
    }

    override fun letGo() {
        letGos++
    }

    override fun close() {
        closed++
    }

    companion object {
        /** A PNG page of [w] x [h] in one color of its own by [n]. */
        fun png(n: Int, w: Int = 12, h: Int = 18): ByteArray {
            val page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF000000.toInt() or n * 0x1F2F3F and 0xFFFFFF or (0xFF shl 24)) }
            return ByteArrayOutputStream().also { page.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }
}
