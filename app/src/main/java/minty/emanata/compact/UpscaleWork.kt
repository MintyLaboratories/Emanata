package minty.emanata.compact

import android.graphics.Bitmap
import android.util.Log
import minty.emanata.ai.AiQueue
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageUpscaler
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.files.FileWork
import minty.emanata.reader.Calibrator
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.PageFormat
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Tiff
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException

/** Why the pages of [book] (its name; empty: not known) could not go on being upscaled; those finished are kept ([UpscaledPages]). */
class UpscaleStopped(val why: Why, val book: String = "", cause: Throwable? = null) : Exception("Upscale stopped: $why", cause) {
    enum class Why {
        /** A model does not open, or fails on any page. */
        MODEL_FAILED,

        /** A model is not downloaded, and is not on its way. */
        MODEL_MISSING,

        /** The chain holds no model that enlarges. */
        NO_UPSCALER,

        /** The encoder makes nothing of any page. */
        NOT_ENCODED,

        /** The app was stopped time after time before it finished a page. */
        APP_STOPPED
    }
}

/**
 * One book's pages through [chain] on [ai], each then lossy JPEG XL ([LossyJxl] at [quality]
 * and [effort]), for [Compactor.Request.convert]. A page finished before ([pages]) is not made
 * again. Animated pages, those with transparency, those that do not decode whole and those the
 * output cap's rules leave out ([UpscaleChain.enlarges]) throw [PageWork.Unconverted]: they stay
 * as they are, byte for byte. While heat, battery saver, a reader or a model's download holds
 * it back, it waits, telling [paused] why; a page stopped so is made from its start later.
 * A page the models or the encoder fail on [TRIES] times stays as it is too, as one that is
 * [PageWork.Unconverted.broken], where they make a page known to be good; where they make none,
 * [Compactor.Stop] ends the book's work, as it does for a finished page that cannot be kept, so
 * no book comes out half enlarged. Throws [CancellationException] once not [alive]. One page at
 * a time: a page, its result and the encoder are held at once.
 */
class UpscaleWork(
    private val ai: PageUpscaler,
    private val jxl: JxlCodec,
    private val pages: UpscaledPages,
    private val chain: UpscaleChain,
    private val quality: Int = LossyJxl.QUALITY,
    private val effort: Int = LossyJxl.EFFORT,
    private val alive: () -> Boolean = { true },
    private val paused: (FileWork.Pause?) -> Unit = {},
    /** Whether the model of an id is downloading or waiting to. */
    private val downloading: (String) -> Boolean = { false },
    /** Hears each page made: its file, the new one, and the seconds its models and the encoder took, waits aside. */
    private val made: (page: ByteArray, file: ByteArray, seconds: Double) -> Unit = { _, _, _ -> },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: (Long) -> Unit = Thread::sleep,
    /** The name of the book, for [UpscaleStopped]. */
    private val book: String = ""
) {
    /** The keys of the pages seen so far, to [UpscaledPages.forget] once the book is in place. */
    val keys: Set<String> get() = synchronized(used) { used.toSet() }
    private val used = HashSet<String>()

    private val encoder = LossyJxl(jxl)
    private val recipe = recipeOf(chain, quality, effort)

    /** Pauses for heat in a row without a page finished: each lasts longer. */
    private var hot = 0

    /** Waits for memory in a row without the models opening: each lasts longer. */
    private var short = 0

    /** The last page was stopped midway. */
    private var stopped = false

    /** [page], an image file's bytes, upscaled. */
    fun make(page: ByteArray): PageWork.Made {
        if (animated(page, jxl)) throw PageWork.Unconverted("Animated")
        // What is missing would be missing from the new page too, unseen.
        if (!PageProbe.whole(page) || (ImageKind.sniff(page) == ImageKind.TIFF && !Tiff.alone(Tiff.ByteInput(page)))) throw PageWork.Unconverted("Not whole")
        try {
            val key = keyOf(page)
            val done = pages.get(key) ?: pages.put(key, encoded(page, key))
            return PageWork.Made(done.bytes, "jxl", file = done.file)
        } catch (e: PageWork.Unconverted) {
            throw e
        } catch (e: Compactor.Stop) {
            throw e
        } catch (e: Exception) {
            throw if (alive()) Compactor.Stop(e) else e
        }
    }

    private fun keyOf(page: ByteArray): String = UpscaledPages.keyOf(UpscaledPages.contentOf(page), recipe).also { synchronized(used) { used += it } }

    /**
     * Keeps the sides of [page], an image file's bytes, enlarged or not, unless they are kept
     * already, for [Compactor.Request.sides]. Gives what reads them back.
     */
    fun sides(page: ByteArray): () -> SpreadSeams.Sides? {
        val key = keyOf(page)
        if (pages.sides(key) == null) Decoders.sides(page)?.let { pages.putSides(key, it) }
        return { pages.sides(key) }
    }

    /** The models or the encoder failed [TRIES] times on a page. */
    private class Broken(val why: UpscaleStopped) : Exception(why)

    /** [page] made ([tried]); one that fails is told apart from models and an encoder that no longer work by [SAMPLE]. */
    private fun encoded(page: ByteArray, key: String): ByteArray {
        val why = try {
            return tried(page, key)
        } catch (e: Broken) {
            e.why
        }
        val works = try {
            tried(SAMPLE, null)
            true
        } catch (e: Broken) {
            false
        } catch (e: PageWork.Unconverted) {
            false
        }
        if (!works) throw Compactor.Stop(why)
        Log.w(TAG, "page given up: ${why.why}, another is made")
        throw PageWork.Unconverted("Not upscaled: ${why.why}", broken = true)
    }

    /** [page] through the models and the encoder; its sides are kept under [key] by the way, and it is told of ([made]), but with no [key]. Throws [Broken]. */
    private fun tried(page: ByteArray, key: String?): ByteArray {
        var failures = 0
        while (true) {
            waitClear()
            var cause: Throwable? = null
            val out = try {
                ai.upscale(page, chain) { !alive() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Upscaled.Failed(Fallback.TOO_LARGE)
            } catch (e: Exception) {
                cause = e
                Upscaled.Failed(Fallback.FAILED)
            }
            if (out !is Upscaled.NoMemory) short = 0
            val why = when (out) {
                is Upscaled.Made -> {
                    hot = 0
                    try {
                        // Without them the new book's seams are scanned: no reason to lose the page.
                        if (key != null) out.sides?.let { runCatching { pages.putSides(key, it) } }
                        val encoding = clock()
                        val file = try {
                            Calibrator.working { encoder.encode(out.bitmap, out.gray, quality, effort) }
                        } catch (e: OutOfMemoryError) {
                            cause = e
                            null
                        } catch (e: Exception) {
                            cause = e
                            null
                        }
                        if (file != null) {
                            Log.i(TAG, "page made: ${out.bitmap.width}x${out.bitmap.height}, models ${out.ms} ms, encoder ${clock() - encoding} ms, ${page.size} to ${file.size} bytes")
                            if (key != null) made(page, file, (out.ms + clock() - encoding) / 1000.0)
                            return file
                        }
                    } finally {
                        out.bitmap.recycle()
                    }
                    UpscaleStopped.Why.NOT_ENCODED
                }
                is Upscaled.Kept -> throw PageWork.Unconverted("Not upscaled: ${out.why}")
                Upscaled.Paused -> {
                    stopped = true
                    continue
                }
                is Upscaled.Missing -> {
                    download(out.models.map { it.id })
                    continue
                }
                Upscaled.NoMemory -> {
                    // Refused afresh next time, not for good.
                    ai.letGo()
                    wait(FileWork.Pause.MEMORY, backoff(short++)) { false }
                    continue
                }
                is Upscaled.Failed -> UpscaleStopped.Why.MODEL_FAILED
            }
            val outOfMemory = (out as? Upscaled.Failed)?.why == Fallback.TOO_LARGE || cause is OutOfMemoryError
            Log.w(TAG, "page failed: $why ${(out as? Upscaled.Failed)?.why ?: ""}", cause)
            // The models are opened anew, and the encoder has their memory meanwhile.
            ai.letGo()
            if (++failures >= TRIES) throw Broken(UpscaleStopped(why, book, cause))
            if (outOfMemory) wait(FileWork.Pause.MEMORY, AiQueue.BACKOFF_MS) { false }
        }
    }

    /** The [n]-th wait in a row (from 0): as long as the reader's queue backs off ([AiQueue]). */
    private fun backoff(n: Int): Long = (AiQueue.BACKOFF_MS shl n.coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(AiQueue.MAX_BACKOFF_MS)

    /**
     * Waits while [ai] says something else goes first. After heat it waits at least as long as the
     * reader's queue does ([AiQueue]), longer each time in a row, so a page has a chance to
     * finish; also when the heat that stopped a page is gone by the time it is asked.
     */
    private fun waitClear() {
        while (true) {
            val why = ai.waitsFor() ?: if (stopped) FileWork.Pause.HEAT else return check()
            stopped = false
            // The models' memory is of no use to anyone meanwhile.
            ai.letGo()
            val least = if (why == FileWork.Pause.HEAT) backoff(hot++) else 0L
            wait(why, least) { ai.waitsFor() == why }
        }
    }

    /** Waits for the downloads of [ids] to end; throws when one is not on its way. */
    private fun download(ids: List<String>) {
        if (ids.none(downloading)) throw Compactor.Stop(UpscaleStopped(UpscaleStopped.Why.MODEL_MISSING, book))
        wait(FileWork.Pause.MODEL, 0) { ids.any(downloading) }
    }

    /** Waits for [why] at least [least] ms, and on while [still]. */
    private fun wait(why: FileWork.Pause, least: Long, still: () -> Boolean) {
        val from = clock()
        paused(why)
        try {
            do {
                check()
                sleep(POLL_MS)
            } while (clock() - from < least || still())
        } finally {
            paused(null)
        }
        check()
    }

    private fun check() {
        if (!alive()) throw CancellationException("Canceled")
    }

    companion object {
        /** True for an image with more than one frame, as far as its header tells ([jxl] reads a JPEG XL's); a GIF is told by its whole file. */
        fun animated(page: ByteArray, jxl: JxlCodec?): Boolean = when (ImageKind.sniff(page)) {
            ImageKind.GIF -> gifFrames(page) > 1
            ImageKind.JXL -> jxl?.takeIf { it.available }?.info(page)?.animated == true
            else -> PageFormat.of(page).animated
        }

        /** What makes a page besides its file ([UpscaledPages.keyOf]). */
        fun recipeOf(chain: UpscaleChain, quality: Int, effort: Int) = "${chain.signature}|q$quality e$effort t${LossyJxl.TIER}"

        private const val TAG = "UpscaleWork"

        /** Times a page whose models or encoder fail is tried, the models opened anew in between, after a wait where memory ran out. */
        const val TRIES = 2

        /** How often a wait looks again. */
        const val POLL_MS = 250L
        private const val MAX_DOUBLINGS = 10

        /** The side of [SAMPLE] in pixels. */
        private const val SAMPLE_SIDE = 256

        /** A plain page any working model and encoder make: small, opaque, in color. */
        private val SAMPLE: ByteArray by lazy {
            val pixels = IntArray(SAMPLE_SIDE * SAMPLE_SIDE) { i ->
                val x = i % SAMPLE_SIDE
                val y = i / SAMPLE_SIDE
                (0xFF shl 24) or (x shl 16) or (y shl 8) or (if ((x / 32 + y / 32) % 2 == 0) 0x40 else 0xC0)
            }
            val page = Bitmap.createBitmap(pixels, SAMPLE_SIDE, SAMPLE_SIDE, Bitmap.Config.ARGB_8888)
            ByteArrayOutputStream().also { page.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().also { page.recycle() }
        }

        /** The frames of a GIF, two at most counted. */
        internal fun gifFrames(b: ByteArray): Int {
            fun u8(i: Int) = b[i].toInt() and 0xFF
            fun table(flags: Int) = if (flags and 0x80 != 0) 3 shl ((flags and 7) + 1) else 0
            var frames = 0
            try {
                var at = 13 + table(u8(10))
                fun blocks() {
                    while (u8(at) != 0) at += u8(at) + 1
                    at++
                }
                while (frames < 2) {
                    when (u8(at)) {
                        0x21 -> {
                            at += 2
                            blocks()
                        }
                        0x2C -> {
                            frames++
                            at += 10 + table(u8(at + 9)) + 1
                            blocks()
                        }
                        else -> return frames
                    }
                }
            } catch (e: IndexOutOfBoundsException) {
                // Cut short: the frames begun count.
            }
            return frames
        }
    }
}
