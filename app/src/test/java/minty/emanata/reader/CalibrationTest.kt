package minty.emanata.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric for org.json.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CalibrationTest {
    private companion object {
        const val PINNED_V3 = "ba2b68cf"
        const val PINNED_V4 = "07355a12"
        const val PINNED_V5 = "56188912"
        const val PINNED_V6 = "0a827e8a"
        const val PINNED_V7 = "53411940"
        const val PINNED_V8 = "c5cbe46a"
        const val PINNED_V9 = "5f289e04"
        const val PINNED_V10 = "a61fc59c"
    }

    private val tablet = CpuCores(intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024))
    private val allBig = CpuCores(intArrayOf(800, 800, 800, 800, 800, 800, 1024, 1024))

    private fun pixels(n: Int, pinned: Boolean) = Candidate(Candidate.Kind.PIXELS, n, pinned)
    private fun jxl(n: Int, pinned: Boolean) = Candidate(Candidate.Kind.JXL, n, pinned)
    private val gpu = Candidate(Candidate.Kind.PIXELS, 1, pinned = true, gpu = true)

    @Test
    fun candidatesPinWhatFitsOnTheLargeCores() {
        val c = Calibration.candidates(tablet, 8, gpu = true, jxl = true)
        assertEquals(
            listOf(
                pixels(1, true), pixels(2, true), pixels(4, true), pixels(8, false), gpu.copy(pinned = false), gpu,
                jxl(2, true), jxl(4, true), jxl(8, false)
            ),
            c
        )
        assertEquals(listOf("pixels/1/big", "pixels/gpu/any", "pixels/gpu/big", "jxl/8/any"), listOf(c[0].key, c[4].key, c[5].key, c[8].key))
        // No large cores to pin the GPU's calling thread to.
        assertFalse(Calibration.candidates(CpuCores(IntArray(8) { 1024 }), 8, gpu = true, jxl = false).single { it.gpu }.pinned)
    }

    @Test
    fun platformJpegIsTimedPinnedAndNotWhereThereAreLargeCores() {
        val c = Calibration.candidates(tablet, 8, gpu = false, jxl = false, jpeg = true)
        assertEquals(listOf("pixels/1/big", "pixels/2/big", "pixels/4/big", "pixels/8/any", "jpeg/big", "jpeg/any"), c.map { it.key })
        assertTrue(Calibration.candidates(allBig, 8, gpu = false, jxl = false, jpeg = true).none { it.kind == Candidate.Kind.JPEG })
    }

    @Test
    fun platformJpegIsLeftUnpinnedOnlyWhereThatIsClearlyFaster() {
        val big = Candidate(Candidate.Kind.JPEG, 1, pinned = true)
        val any = Candidate(Candidate.Kind.JPEG, 1, pinned = false)
        val before = Tuning.defaults(tablet, 8)
        // A multithreaded system decoder: 32 ms unpinned, 47 pinned, for twice the CPU.
        val spread = listOf(Timing(big, 47.0, 47.0, 2.0), Timing(any, 32.0, 110.0, 2.0))
        assertFalse(Calibration.tuning(spread, before).jpegPinned)
        // One thread: pinned, even where unpinned is faster warm.
        assertTrue(Calibration.jpegPinned(listOf(Timing(big, 44.0, 44.0, 1.0), Timing(any, 40.0, 40.0, 1.0)), before = false))
        assertTrue(Calibration.jpegPinned(listOf(Timing(big, 30.0, 30.0), Timing(any, 40.0, 40.0)), before = true))
        // Several threads, but not clearly faster: pinned, whichever is in effect.
        for (b in listOf(true, false)) {
            assertTrue(Calibration.jpegPinned(listOf(Timing(big, 30.0, 30.0, 2.0), Timing(any, 29.0, 110.0, 2.0)), before = b))
            assertTrue(Calibration.jpegPinned(listOf(Timing(big, 50.0, 50.0, 3.0), Timing(any, 42.0, 150.0, 10.0)), before = b))
            assertTrue(Calibration.jpegPinned(listOf(Timing(big, 42.0, 42.0, 10.0), Timing(any, 50.0, 180.0, 3.0)), before = b))
        }
        // The slower choice's spread does not count: unpinned 50.0 steady against pinned 57.0 that spread 10.2.
        for (b in listOf(true, false)) {
            assertFalse(Calibration.jpegPinned(listOf(Timing(big, 57.0, 109.0, 10.2), Timing(any, 50.0, 171.0, 1.9)), before = b))
        }
        // Pinned clearly faster: pinned again.
        assertTrue(Calibration.jpegPinned(listOf(Timing(big, 40.0, 40.0, 1.0), Timing(any, 50.0, 180.0, 1.0)), before = false))
        // Untimed: as before.
        assertFalse(Calibration.jpegPinned(emptyList(), before = false))
        assertTrue(Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0)), before).jpegPinned)
    }

    @Test
    fun allLargeCoresPinNothingAndDropDuplicates() {
        val c = Calibration.candidates(allBig, 8, gpu = false, jxl = false)
        assertEquals(listOf(pixels(1, false), pixels(2, false), pixels(8, false)), c)
        // One CPU: one setup.
        assertEquals(listOf(pixels(1, false)), Calibration.candidates(CpuCores(IntArray(0)), 1, gpu = false, jxl = false))
    }

    @Test
    fun theLeastCpuWinsAmongTheFast() {
        // 8 threads a little faster than 4 for far more CPU time; 2 too slow.
        val t = listOf(Timing(jxl(8, false), 100.0, 1000.0), Timing(jxl(4, true), 110.0, 600.0), Timing(jxl(2, true), 160.0, 500.0))
        assertEquals(jxl(4, true), Calibration.pick(t)!!.candidate)
        // Calibration's own page on the tablet: 8 any 74.6 ms / 368 CPU, 4 big 86.4 / 253.
        assertEquals(jxl(4, true), Calibration.pick(listOf(Timing(jxl(8, false), 74.6, 368.0), Timing(jxl(4, true), 86.4, 253.0)))!!.candidate)
        // Beyond the tolerance, speed wins.
        val slow = listOf(Timing(jxl(8, false), 100.0, 1000.0), Timing(jxl(4, true), 125.0, 600.0))
        assertEquals(jxl(8, false), Calibration.pick(slow)!!.candidate)
        assertNull(Calibration.pick(emptyList()))
    }

    @Test
    fun theGpuWinsOnlyWhenClearlyFaster() {
        val before = Tuning.defaults(tablet, 8)
        // Tablet resampling, measured: native 4 big 34 ms / 101 CPU, GPU 95 / 38.
        val tablet = Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 95.0, 38.0)), before)
        assertEquals(PixelEngine.NATIVE, tablet.engine)
        assertEquals(4, tablet.pixelThreads)
        // As fast for less CPU time is not enough: its own power is not counted.
        val asFast = Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 33.0, 20.0)), before)
        assertEquals(PixelEngine.NATIVE, asFast.engine)
        val other = Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 25.0, 20.0)), before)
        assertEquals(PixelEngine.GPU, other.engine)
        // At the tolerance exactly (25 x 1.2 = 30): the CPU; the GPU only when more than 20 % faster.
        assertFalse(Calibration.gpuWins(Timing(gpu, 25.0, 20.0), listOf(Timing(pixels(4, true), 30.0, 101.0))))
        assertTrue(Calibration.gpuWins(Timing(gpu, 25.0, 20.0), listOf(Timing(pixels(4, true), 30.01, 101.0))))
        // Against the fastest CPU setup, not the one picked: 8 threads at 30 against the GPU's 28, though 4 big (34) are picked.
        val fastest = Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(pixels(8, false), 30.0, 180.0), Timing(gpu, 28.0, 20.0)), before)
        assertEquals(PixelEngine.NATIVE to 4, fastest.engine to fastest.pixelThreads)
        assertTrue("no CPU timed: the GPU", Calibration.gpuWins(Timing(gpu, 90.0, 20.0), emptyList()))
        // The GPU's caller is placed as it was timed; the CPU workers it falls back to keep the CPU's own pick.
        assertTrue(other.gpuPinned)
        assertEquals(4 to true, other.pixelThreads to other.pixelPinned)
        val unpinned = before.copy(pixelThreads = 8, pixelPinned = false)
        val wide = Calibration.tuning(listOf(Timing(pixels(8, false), 34.0, 101.0), Timing(gpu, 25.0, 20.0)), unpinned)
        assertEquals(PixelEngine.GPU, wide.engine)
        assertTrue(wide.gpuPinned)
        assertEquals(8 to false, wide.pixelThreads to wide.pixelPinned)
        val anywhere = gpu.copy(pinned = false)
        val loose = Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(anywhere, 25.0, 20.0)), before)
        assertFalse(loose.gpuPinned)
        assertEquals(4 to true, loose.pixelThreads to loose.pixelPinned)
        // Of the GPU's placements, the least CPU time weighed among the fast wins, however close, whichever is in effect.
        val both = listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 25.0, 20.0), Timing(anywhere, 26.0, 20.0, weightedMs = 12.0))
        assertFalse(Calibration.tuning(both, before).gpuPinned)
        val close = listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 25.0, 20.0), Timing(anywhere, 26.0, 20.0, weightedMs = 19.5))
        assertFalse(Calibration.tuning(close, before).gpuPinned)
        assertFalse(Calibration.tuning(close, before.copy(gpuPinned = false)).gpuPinned)
        // Not beyond the spread of the runs.
        val noisy = listOf(Timing(pixels(4, true), 34.0, 101.0, wallSpreadMs = 12.0), Timing(gpu, 25.0, 20.0))
        assertEquals(PixelEngine.NATIVE, Calibration.tuning(noisy, before).engine)
        // A GPU in effect stays only on the same terms.
        val onGpu = before.copy(engine = PixelEngine.GPU)
        assertEquals(PixelEngine.NATIVE, Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(gpu, 33.0, 20.0)), onGpu).engine)
        // JPEG XL untimed: kept as before.
        assertEquals(before.jxlThreads, other.jxlThreads)
        assertEquals(before.jxlPinned, other.jxlPinned)
    }

    @Test
    fun theGpuKeepingItsOutputIsTimedOnlyWhereItCan() {
        val kept = Calibration.candidates(tablet, 8, gpu = true, jxl = false, gpuKeep = true).filter { it.gpu }
        assertEquals(listOf("pixels/gpu/any", "pixels/gpu/big", "pixels/gpukeep/any", "pixels/gpukeep/big"), kept.map { it.key })
        assertEquals(listOf(false, false, true, true), kept.map { it.kept })
        assertTrue(Calibration.candidates(tablet, 8, gpu = true, jxl = false).none { it.kept })
        // No GPU, nothing kept.
        assertTrue(Calibration.candidates(tablet, 8, gpu = false, jxl = false, gpuKeep = true).none { it.gpu })
        // No large cores: left to the system alone.
        assertEquals(listOf("pixels/gpukeep/any"), Calibration.candidates(allBig, 8, gpu = true, jxl = false, gpuKeep = true).filter { it.kept }.map { it.key })
    }

    private fun sharpen(n: Int, pinned: Boolean) = Candidate(Candidate.Kind.SHARPEN, n, pinned)
    private val keptSharp = gpu.copy(kept = true, sharpened = true)

    @Test
    fun keptSharpenedPagesAreLeftOutOfTheMethodWhileTurnedOff() {
        if (Calibration.KEEPS_SHARPENED) return
        assertFalse(Calibration.method().contains("gpukeep-sharpen"))
        assertFalse(Calibration.method().contains("sharpen/"))
    }

    @Test
    fun keptPagesDrawnSharpenedAndCpuSharpeningAreTimedOnlyWhereViewsSharpenAsTheyDraw() {
        val c = Calibration.candidates(tablet, 8, gpu = true, jxl = false, gpuKeep = true, drawSharpen = true)
        assertEquals(
            listOf(
                "pixels/1/big", "pixels/2/big", "pixels/4/big", "pixels/8/any", "pixels/gpu/any", "pixels/gpu/big", "pixels/gpukeep/any",
                "pixels/gpukeep/big", "pixels/gpukeep-sharpen/any", "pixels/gpukeep-sharpen/big",
                "sharpen/1/big", "sharpen/2/big", "sharpen/4/big", "sharpen/8/any"
            ),
            c.map { it.key }
        )
        // Not where the GPU cannot keep its output, nor where views do not sharpen as they draw.
        for (keep in listOf(false, true)) for (draw in listOf(false, true)) {
            if (keep && draw) continue
            val none = Calibration.candidates(tablet, 8, gpu = true, jxl = false, gpuKeep = keep, drawSharpen = draw)
            assertTrue(none.none { it.sharpened || it.kind == Candidate.Kind.SHARPEN })
        }
        assertTrue(Calibration.candidates(tablet, 8, gpu = false, jxl = false, gpuKeep = true, drawSharpen = true).none { it.sharpened || it.kind == Candidate.Kind.SHARPEN })
    }

    @Test
    fun sharpenedPagesStayOnTheGpuWhenTheKeptResampleAndItsDrawBeatTheCpuResamplingAndSharpening() {
        val before = Tuning.defaults(tablet, 8)
        val big = Timing(pixels(4, true), 36.0, 120.0)
        val any = Timing(pixels(8, false), 41.0, 160.0)
        val sharpens = listOf(Timing(sharpen(4, true), 18.0, 60.0), Timing(sharpen(8, false), 15.0, 90.0))
        val copied = Timing(gpu, 46.0, 25.0)
        val kept = Timing(gpu.copy(kept = true), 30.0, 8.0)
        // The tablet's version 9 timings, sharpening added: kept 30 plus a 2 ms draw against 54 on the CPU.
        val t = Calibration.tuning(listOf(big, any, copied, kept, Timing(keptSharp, 32.0, 8.0)) + sharpens, before)
        assertEquals(PixelEngine.NATIVE to 4, t.engine to t.pixelThreads)
        assertEquals(mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to keptBig), t.screen)
        // Placed as its timing that pick prefers.
        val loose = Calibration.tuning(listOf(big, any, copied, Timing(keptSharp, 32.0, 8.0), Timing(keptSharp.copy(pinned = false), 32.5, 8.0, weightedMs = 4.0)) + sharpens, before)
        assertEquals(ScreenPick(PixelEngine.GPU, gpuPinned = false, kept = true), loose.screen[PageClass.SHARPENED])
        // Against the CPU's resample alone it would not win (32 x 1.2 > 36): the sharpening counts.
        assertFalse(Calibration.gpuWins(Timing(keptSharp, 32.0, 8.0), listOf(big, any)))
        // Not by the tolerance against every CPU setup with its own sharpening: software.
        val close = Calibration.tuning(listOf(big, any, Timing(keptSharp, 46.0, 8.0)) + sharpens, before)
        assertEquals(nativePlain, close.screen[PageClass.SHARPENED])
        // Under battery saver it stays unless the CPU's pick with its sharpening (54) is more than 2x as fast.
        assertEquals(keptBig, close.saver!!.screen[PageClass.SHARPENED])
        fun saver(ms: Double) = Calibration.tuning(listOf(big, any, Timing(keptSharp, ms, 8.0)) + sharpens, before).active(true).screen[PageClass.SHARPENED]
        assertEquals(keptBig, saver(107.0))
        assertEquals(nativePlain, saver(109.0))
        // A CPU setup whose sharpening is untimed: software.
        val untimed = Calibration.tuning(listOf(big, any, Timing(keptSharp, 20.0, 8.0), sharpens[0]), before)
        assertEquals(nativePlain, untimed.screen[PageClass.SHARPENED])
        // The kept resample timed without its draw does not count for sharpened pages.
        val plainOnly = Calibration.tuning(listOf(big, any, Timing(gpu.copy(kept = true), 20.0, 8.0)) + sharpens, before)
        assertEquals(mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to nativePlain), plainOnly.screen)
        // Nor the draw for plain pages.
        val sharpOnly = Calibration.tuning(listOf(big, any, Timing(keptSharp, 20.0, 8.0)) + sharpens, before)
        assertEquals(mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to keptBig), sharpOnly.screen)
    }

    @Test
    fun againstTheCopyThatWonSharpenedPagesPayTheCpuWorkersSharpening() {
        val before = Tuning.defaults(tablet, 8)
        val cpu = Timing(pixels(8, false), 40.0, 160.0)
        val sharpens = listOf(Timing(sharpen(8, false), 15.0, 90.0))
        // The copy wins software bitmaps (20 against 40); its sharpened pages also pay 15 on the CPU workers.
        val copied = Timing(gpu, 20.0, 16.0)
        val t = Calibration.tuning(listOf(cpu, copied, Timing(keptSharp, 24.0, 8.0)) + sharpens, before)
        assertEquals(PixelEngine.GPU, t.engine)
        assertEquals(keptBig, t.screen[PageClass.SHARPENED])
        // Kept and drawn slower than the copy and its sharpening by over the band: the copy.
        val slow = Calibration.tuning(listOf(cpu, copied, Timing(keptSharp, 44.0, 8.0)) + sharpens, before)
        assertEquals(gpuPlain, slow.screen[PageClass.SHARPENED])
        // Within it: kept.
        val near = Calibration.tuning(listOf(cpu, copied, Timing(keptSharp, 41.0, 8.0)) + sharpens, before)
        assertEquals(keptBig, near.screen[PageClass.SHARPENED])
    }

    private val gpuPlain = ScreenPick(PixelEngine.GPU, gpuPinned = true)
    private val nativePlain = ScreenPick(PixelEngine.NATIVE, gpuPinned = true)
    private val keptBig = ScreenPick(PixelEngine.GPU, gpuPinned = true, kept = true)

    @Test
    fun plainPagesKeepTheGpuOutputUnlessTheCopyIsClearlyFaster() {
        val before = Tuning.defaults(tablet, 8)
        val keep = gpu.copy(kept = true)
        val cpu = Timing(pixels(8, false), 25.0, 150.0)
        // Copied back 15 ms, kept 12 ms: the GPU wins; plain pages kept, sharpened ones copied back.
        val wins = Calibration.tuning(listOf(cpu, Timing(gpu, 15.0, 16.0), Timing(keep, 12.0, 6.0)), before)
        assertEquals(PixelEngine.GPU, wins.engine)
        assertEquals(mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to gpuPlain), wins.screen)
        // Copying back faster beyond the band: the copy for both.
        val copied = Calibration.tuning(listOf(cpu, Timing(gpu, 15.0, 16.0), Timing(keep, 19.0, 6.0)), before)
        assertEquals(mapOf(PageClass.PLAIN to gpuPlain, PageClass.SHARPENED to gpuPlain), copied.screen)
        // Within the band, whatever the CPU times: kept.
        val near = Calibration.tuning(listOf(cpu, Timing(gpu, 16.0, 6.0), Timing(keep, 19.0, 16.0)), before)
        assertEquals(keptBig, near.screen[PageClass.PLAIN])
        // At the band exactly (15 x 1.2 = 18): kept; the copy only when more than 20 % faster.
        assertEquals(keptBig, Calibration.tuning(listOf(cpu, Timing(gpu, 15.0, 16.0), Timing(keep, 18.0, 6.0)), before).screen[PageClass.PLAIN])
        assertTrue(Calibration.keptHolds(Timing(keep, 18.0, 6.0), Timing(gpu, 15.0, 16.0)))
        assertFalse(Calibration.keptHolds(Timing(keep, 18.01, 6.0), Timing(gpu, 15.0, 16.0)))
        // Faster by the band but within the spread: kept.
        val noisy = Calibration.tuning(listOf(cpu, Timing(gpu, 15.0, 16.0, wallSpreadMs = 5.0), Timing(keep, 19.0, 6.0)), before)
        assertEquals(keptBig, noisy.screen[PageClass.PLAIN])
        // Kept placed otherwise than the copy that won: kept, placed as it was timed.
        val elsewhere = Calibration.tuning(listOf(cpu, Timing(gpu, 15.0, 16.0), Timing(keep.copy(pinned = false), 12.0, 6.0)), before)
        assertEquals(PixelEngine.GPU to true, elsewhere.engine to elsewhere.gpuPinned)
        assertEquals(ScreenPick(PixelEngine.GPU, gpuPinned = false, kept = true), elsewhere.screen[PageClass.PLAIN])
        // Of the kept placements, the one pick prefers.
        val both = listOf(cpu, Timing(gpu, 15.0, 16.0), Timing(keep, 12.0, 6.0), Timing(keep.copy(pinned = false), 12.5, 6.0, weightedMs = 3.0))
        assertFalse(Calibration.tuning(both, before).screen.getValue(PageClass.PLAIN).gpuPinned)
    }

    @Test
    fun keptOutputStaysForPlainPagesUnlessTheCpuIsClearlyFaster() {
        val before = Tuning.defaults(tablet, 8)
        val keep = gpu.copy(kept = true)
        val cpu = Timing(pixels(8, false), 25.0, 150.0)
        // Both GPU setups slower than the CPU: plain pages kept, the rest on the CPU.
        val t = Calibration.tuning(listOf(cpu, Timing(gpu, 35.0, 16.0), Timing(keep, 30.0, 6.0)), before)
        assertEquals(PixelEngine.NATIVE to 8, t.engine to t.pixelThreads)
        assertEquals(mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to nativePlain), t.screen)
        // Kept timed alone, no copied GPU: the same.
        val alone = Calibration.tuning(listOf(cpu, Timing(keep, 10.0, 6.0)), before)
        assertEquals(PixelEngine.NATIVE, alone.engine)
        assertEquals(keptBig, alone.screen[PageClass.PLAIN])
        // Kept slower than the CPU, within 1.7x: kept; past it, the CPU for every page.
        assertEquals(keptBig, Calibration.tuning(listOf(cpu, Timing(gpu, 45.0, 16.0), Timing(keep, 42.0, 6.0)), before).screen[PageClass.PLAIN])
        val far = Calibration.tuning(listOf(cpu, Timing(gpu, 45.0, 16.0), Timing(keep, 43.0, 6.0)), before)
        assertEquals(mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to nativePlain), far.screen)
        // At the bar exactly (10 x 1.7 = 17): kept; the CPU only when more than 1.7x as fast.
        assertFalse(Calibration.cpuWins(Timing(keep, 17.0, 5.0), Timing(pixels(4, true), 10.0, 30.0), Calibration.CPU_FASTER))
        assertTrue(Calibration.cpuWins(Timing(keep, 17.01, 5.0), Timing(pixels(4, true), 10.0, 30.0), Calibration.CPU_FASTER))
        assertFalse("no CPU timed: nothing beats the GPU", Calibration.cpuWins(Timing(keep, 90.0, 20.0), null, Calibration.CPU_FASTER))
        // Against the CPU's pick, the setup that would run its pages: 8 threads at 30 are 1.73x as fast as kept (52), but 4 big (34) are picked, 1.53x: kept.
        val picked = listOf(Timing(pixels(4, true), 34.0, 101.0), Timing(pixels(8, false), 30.0, 180.0))
        assertEquals(keptBig, Calibration.tuning(picked + Timing(keep, 52.0, 6.0), before).screen[PageClass.PLAIN])
        assertEquals(nativePlain, Calibration.tuning(picked + Timing(keep, 58.0, 6.0), before).screen[PageClass.PLAIN])
        // A copy the CPU keeps software bitmaps from is no rival to kept, however much faster.
        val idle = Calibration.tuning(listOf(Timing(pixels(8, false), 45.0, 150.0), Timing(gpu, 40.0, 16.0), Timing(keep, 60.0, 6.0)), before)
        assertEquals(PixelEngine.NATIVE to keptBig, idle.engine to idle.screen[PageClass.PLAIN])
        // Output not kept here: plain pages go as software bitmaps do, at the 20 % rule.
        assertEquals(nativePlain, Calibration.tuning(listOf(cpu, Timing(gpu, 24.0, 16.0)), before).screen[PageClass.PLAIN])
        // Not beyond the spread of the runs: kept.
        val noisy = Calibration.tuning(listOf(cpu.copy(wallSpreadMs = 20.0), Timing(keep, 44.0, 6.0)), before)
        assertEquals(keptBig, noisy.screen[PageClass.PLAIN])
        // The tablet as batch 25 timed it, each software setup with its 7 ms freeze copy: 32.5 against the copy's 36.6 and kept's 30.1: kept for plain pages, the CPU for the rest.
        val tablet = Calibration.tuning(listOf(Timing(pixels(8, false), 32.5, 110.0), Timing(gpu, 36.6, 25.0), Timing(keep, 30.1, 8.0)), before)
        assertEquals(PixelEngine.NATIVE, tablet.engine)
        assertEquals(mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to nativePlain), tablet.screen)
    }

    @Test
    fun aKeptPickInEffectGoesWhenTheCpuWins() {
        val before = Tuning.defaults(tablet, 8).copy(engine = PixelEngine.GPU, screen = mapOf(PageClass.PLAIN to keptBig))
        val t = Calibration.tuning(listOf(Timing(pixels(8, false), 25.0, 150.0), Timing(gpu.copy(kept = true), 45.0, 6.0)), before)
        assertEquals(PixelEngine.NATIVE, t.engine)
        assertEquals(mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to nativePlain), t.screen)
        // Resampling untimed: the picks in effect stay.
        assertEquals(before.screen, Calibration.tuning(listOf(Timing(jxl(4, true), 100.0, 300.0)), before).screen)
    }

    @Test
    fun screenPicksRoundTripAndDefaultToTheEngine() {
        val t = Tuning(PixelEngine.NATIVE, 8, false, 4, true, gpuPinned = false, screen = mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to nativePlain))
        assertEquals(t, Tuning.of(org.json.JSONObject(t.toJson().toString())))
        assertEquals(emptyMap<PageClass, ScreenPick>(), Tuning.of(t.toJson().apply { remove("screen") })!!.screen)
        assertTrue(Tuning.defaults(tablet, 8).screen.isEmpty())
        // Only the GPU keeps; an unreadable class is left out.
        val odd = org.json.JSONObject().put("plain", ScreenPick(PixelEngine.NATIVE, true).toJson().put("kept", true)).put("sharpened", org.json.JSONObject().put("engine", "cuda"))
        assertEquals(mapOf(PageClass.PLAIN to nativePlain), Tuning.of(t.toJson().put("screen", odd))!!.screen)
        assertEquals("gpu kept big", keptBig.toString())
        assertEquals("native", nativePlain.toString())
        assertEquals(PageClass.SHARPENED, PageClass.of(Scaling.DEFAULT.copy(sharpen = 5)))
        assertEquals(PageClass.PLAIN, PageClass.of(Scaling.DEFAULT.copy(sharpen = 0)))
    }

    /** A setup's [wall] ms, [spread], CPU ms and weighed CPU ms, as a recorded calibration kept them. */
    private fun rec(c: Candidate, wall: Double, spread: Double, cpu: Double, weighted: Double) = Timing(c, wall, cpu, spread, weightedMs = weighted)

    /**
     * The resampling timings of five calibrations on the reference tablet, copied in: two at
     * version 9, and three on battery by an unmerged version 10 that also measured energy; all
     * timed the same setups the same way.
     */
    private val recorded: Map<String, List<Timing>> = run {
        val keep = gpu.copy(kept = true)
        fun of(vararg r: Double) = listOf(
            rec(pixels(1, true), r[0], r[1], r[2], r[3]), rec(pixels(2, true), r[4], r[5], r[6], r[7]),
            rec(pixels(4, true), r[8], r[9], r[10], r[11]), rec(pixels(8, false), r[12], r[13], r[14], r[15]),
            rec(gpu.copy(pinned = false), r[16], r[17], r[18], r[19]), rec(gpu, r[20], r[21], r[22], r[23]),
            rec(keep.copy(pinned = false), r[24], r[25], r[26], r[27]), rec(keep, r[28], r[29], r[30], r[31])
        )
        mapOf(
            "calib 1" to of(72.51, 1.12, 72.0, 72.0, 53.48, 1.33, 90.0, 74.69, 35.97, 2.45, 108.0, 87.69, 41.09, 13.16, 192.0, 125.79, 46.29, 0.52, 32.0, 19.78, 46.76, 1.58, 33.0, 20.39, 30.02, 2.04, 14.0, 8.65, 30.37, 1.84, 14.0, 8.65),
            "calib 2" to of(72.57, 0.33, 72.0, 72.0, 53.8, 3.08, 88.0, 73.24, 39.75, 2.75, 116.0, 88.53, 41.34, 18.17, 175.0, 120.86, 46.53, 0.8, 33.0, 20.39, 46.4, 0.45, 31.0, 19.16, 30.41, 0.03, 15.0, 9.27, 30.19, 0.87, 16.0, 9.89),
            "battery 1" to of(76.45, 0.94, 76.0, 76.0, 58.8, 1.19, 94.0, 78.16, 41.99, 0.34, 107.0, 83.0, 42.79, 3.1, 170.0, 121.78, 57.23, 2.87, 44.0, 27.19, 58.38, 1.88, 45.0, 27.81, 43.36, 2.62, 29.0, 17.92, 40.95, 4.11, 27.0, 16.69),
            "battery 2" to of(76.5, 1.94, 77.0, 77.0, 58.72, 0.38, 93.0, 77.32, 41.84, 0.5, 107.0, 82.95, 42.44, 13.73, 169.0, 114.68, 59.03, 3.02, 45.0, 27.81, 57.46, 2.14, 44.0, 27.19, 41.98, 1.63, 27.0, 16.69, 43.81, 3.03, 29.0, 17.92),
            "battery 3" to of(76.79, 0.67, 77.0, 77.0, 58.87, 0.73, 93.0, 77.34, 41.84, 1.16, 106.0, 82.21, 45.39, 12.29, 175.0, 121.6, 58.03, 1.21, 44.0, 27.19, 57.47, 2.34, 44.0, 27.19, 42.17, 2.41, 27.0, 16.69, 41.15, 5.38, 29.0, 17.92)
        )
    }

    @Test
    fun theRecordedCalibrationsAllSplitAlike() {
        val before = Tuning.defaults(tablet, 8)
        fun kept(big: Boolean) = ScreenPick(PixelEngine.GPU, gpuPinned = big, kept = true)
        fun copy(big: Boolean) = ScreenPick(PixelEngine.GPU, gpuPinned = big)
        // The GPU caller's placement (its timings lie within their spreads) of each run's kept and copied output; the battery runs' as the build that recorded them picked.
        val placed = mapOf("calib 1" to (false to false), "calib 2" to (false to true), "battery 1" to (true to false), "battery 2" to (false to true), "battery 3" to (false to true))
        assertEquals(recorded.keys, placed.keys)
        for ((run, timings) in recorded) {
            val (keptBig, copyBig) = placed.getValue(run)
            val t = Calibration.tuning(timings, before)
            // Normally: software bitmaps and sharpened pages on the CPU, 4 workers on the large cores; plain pages kept on the GPU.
            assertEquals(run, Triple(PixelEngine.NATIVE, 4, true), Triple(t.engine, t.pixelThreads, t.pixelPinned))
            assertEquals(run, mapOf(PageClass.PLAIN to kept(keptBig), PageClass.SHARPENED to nativePlain), t.screen)
            // Under battery saver: software bitmaps and sharpened pages on the GPU copying its output back, plain pages as before.
            assertEquals(run, SaverPicks(copy(copyBig), mapOf(PageClass.PLAIN to kept(keptBig), PageClass.SHARPENED to copy(copyBig))), t.saver)
        }
    }

    @Test
    fun theRecordedCalibrationsLieFarFromEveryBar() {
        fun ratios(of: (Timing) -> Boolean, over: (Timing) -> Boolean) = recorded.values.map { t ->
            Calibration.pick(t.filter(of))!!.wallMs / Calibration.pick(t.filter(over))!!.wallMs
        }
        val cpu = { t: Timing -> !t.candidate.gpu }
        val copy = { t: Timing -> t.candidate.gpu && !t.candidate.kept }
        val kept = { t: Timing -> t.candidate.kept }
        for (t in recorded.values) assertEquals("the CPU's pick is its fastest", t.filter(cpu).minBy { it.wallMs }, Calibration.pick(t.filter(cpu)))
        fun assertWithin(low: Double, high: Double, ratios: List<Double>) {
            assertEquals("$ratios", low to high, Math.round(ratios.min() * 100) / 100.0 to Math.round(ratios.max() * 100) / 100.0)
        }
        // The figures the constants' KDoc gives.
        assertWithin(1.17, 1.37, ratios(copy, cpu))
        assertWithin(0.77, 1.01, ratios(kept, cpu))
        assertWithin(0.65, 0.73, ratios(kept, copy))
        // The 20 % rule for plain pages too put them on the CPU in one version 9 calibration and kept them on the GPU in the other.
        val at20 = listOf("calib 1", "calib 2").map { run ->
            val t = recorded.getValue(run)
            Calibration.gpuWins(Calibration.pick(t.filter(kept))!!, t.filter(cpu))
        }
        assertEquals(listOf(false, true), at20)
    }

    @Test
    fun batterySaverHoldsTheCpuToTwiceTheGpusSpeed() {
        val before = Tuning.defaults(tablet, 8)
        val keep = gpu.copy(kept = true)
        val cpu = Timing(pixels(4, true), 30.0, 100.0)
        val anywhere = ScreenPick(PixelEngine.GPU, gpuPinned = false)
        // The CPU 1.83x as fast as either GPU setup: the CPU normally, the GPU under battery saver.
        val t = Calibration.tuning(listOf(cpu, Timing(gpu.copy(pinned = false), 55.0, 20.0), Timing(keep, 55.0, 8.0)), before)
        assertEquals(PixelEngine.NATIVE, t.engine)
        assertEquals(mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to nativePlain), t.screen)
        val saver = SaverPicks(anywhere, mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to anywhere))
        assertEquals(saver, t.saver)
        assertEquals(t, t.active(false))
        val on = t.active(true)
        assertEquals(t.copy(engine = PixelEngine.GPU, gpuPinned = false, screen = saver.screen), on)
        // The CPU workers and JPEG XL stay as picked.
        assertEquals(4 to true, on.pixelThreads to on.pixelPinned)
        // At twice exactly: the GPU under saver; past it the CPU there too, and no saver picks.
        assertEquals(PixelEngine.GPU, Calibration.tuning(listOf(cpu, Timing(gpu, 60.0, 20.0)), before).active(true).engine)
        val far = Calibration.tuning(listOf(cpu, Timing(gpu, 61.0, 20.0), Timing(keep, 61.0, 8.0)), before)
        assertEquals(PixelEngine.NATIVE, far.engine)
        assertNull(far.saver)
        assertEquals(far, far.active(true))
        // Past twice, but within the spread of the runs: the GPU.
        assertEquals(PixelEngine.GPU, Calibration.tuning(listOf(cpu, Timing(gpu, 61.0, 20.0, wallSpreadMs = 32.0)), before).active(true).engine)
        // Against the CPU's pick: 8 threads at 26 are 2.1x as fast as the GPU (55), but 4 big (30) are picked.
        assertEquals(PixelEngine.GPU, Calibration.tuning(listOf(cpu, Timing(pixels(8, false), 26.0, 180.0), Timing(gpu, 55.0, 20.0)), before).active(true).engine)
        // The GPU clearly faster: it runs either way, no saver picks.
        assertNull(Calibration.tuning(listOf(cpu, Timing(gpu, 20.0, 20.0)), before).saver)
        // Resampling untimed: the saver picks in effect stay.
        val kept = before.copy(saver = saver)
        assertEquals(saver, Calibration.tuning(listOf(Timing(jxl(4, true), 100.0, 300.0)), kept).saver)
    }

    @Test
    fun saverPicksRoundTripAndRejectJunk() {
        val saver = SaverPicks(ScreenPick(PixelEngine.GPU, gpuPinned = false), mapOf(PageClass.PLAIN to keptBig))
        val t = Tuning(PixelEngine.NATIVE, 4, true, 4, true, screen = mapOf(PageClass.PLAIN to nativePlain), saver = saver)
        assertEquals(t, Tuning.of(org.json.JSONObject(t.toJson().toString())))
        assertFalse(Tuning(PixelEngine.NATIVE, 4, true, 4, true).toJson().has("saver"))
        // Software bitmaps are never kept; an unreadable saver part is left out.
        val keptSoftware = t.toJson().put("saver", saver.toJson().put("software", keptBig.toJson()))
        assertEquals(ScreenPick(PixelEngine.GPU, gpuPinned = true), Tuning.of(keptSoftware)!!.saver!!.software)
        assertNull(Tuning.of(t.toJson().put("saver", org.json.JSONObject().put("software", org.json.JSONObject().put("engine", "cuda"))))!!.saver)
        assertNull(Tuning.of(t.toJson().put("saver", org.json.JSONObject()))!!.saver)
    }

    @Test
    fun theSaverPicksApplyWhileBatterySaverIsOn() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val saver = SaverPicks(ScreenPick(PixelEngine.GPU, gpuPinned = false), mapOf(PageClass.PLAIN to keptBig, PageClass.SHARPENED to ScreenPick(PixelEngine.GPU, false)))
        val t = Tuning(PixelEngine.NATIVE, 4, true, 4, true, screen = mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to nativePlain), saver = saver)
        java.io.File(app.noBackupFilesDir, "calibration.json").writeText(org.json.JSONObject().put("fingerprint", "v1|x").put("tuning", t.toJson()).toString())
        val power = org.robolectric.Shadows.shadowOf(app.getSystemService(android.os.PowerManager::class.java))
        fun setSaver(on: Boolean) {
            power.setIsPowerSaveMode(on)
            app.sendBroadcast(android.content.Intent(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        val was = Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen)
        try {
            Calibrator.start(app)
            Calibrator.load()
            assertEquals(Triple(PixelEngine.NATIVE, true, t.screen), Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen))
            setSaver(true)
            assertEquals(Triple(PixelEngine.GPU, false, saver.screen), Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen))
            assertEquals("the tuning kept is unchanged", t, Calibrator.tuning)
            setSaver(false)
            assertEquals(Triple(PixelEngine.NATIVE, true, t.screen), Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen))
            // Loaded while saver is on: its picks at once.
            power.setIsPowerSaveMode(true)
            Calibrator.load()
            assertEquals(PixelEngine.GPU, NativeResampler.engine)
            // A run's picks adopted while saver is on: its saver picks.
            NativeResampler.engine = PixelEngine.NATIVE
            Calibrator.adopt(t)
            assertEquals(Triple(PixelEngine.GPU, false, saver.screen), Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen))
            // Under a hold, whose setups are its own, saver ending waits for the last hold to end.
            Calibrator.hold {
                NativeResampler.engine = PixelEngine.KOTLIN
                Calibrator.hold { setSaver(false) }
                assertEquals("held", PixelEngine.KOTLIN, NativeResampler.engine)
                NativeResampler.engine = PixelEngine.GPU
            }
            assertEquals(Triple(PixelEngine.NATIVE, true, t.screen), Triple(NativeResampler.engine, NativeResampler.gpuPinned, NativeResampler.screen))
        } finally {
            Calibrator.reset()
            java.io.File(app.noBackupFilesDir, "calibration.json").delete()
            NativeResampler.engine = was.first
            NativeResampler.gpuPinned = was.second
            NativeResampler.screen = was.third
        }
        // Nothing left loaded or in effect for later tests, nor heard.
        assertNull(Calibrator.tuning)
        assertNull(Calibrator.kept)
        assertFalse(Calibrator.loaded)
        assertTrue(org.robolectric.Shadows.shadowOf(app).registeredReceivers.none { it.broadcastReceiver.javaClass.name.startsWith(Calibrator::class.java.name) })
    }

    @Test
    fun aHoldWaitsForPicksBeingApplied() {
        val ran = java.util.concurrent.atomic.AtomicBoolean()
        val holder = Thread { Calibrator.hold { ran.set(true) } }
        // Picks are applied under Calibrator's lock, held here.
        synchronized(Calibrator) {
            holder.start()
            val until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(minty.emanata.testing.Waits.LIVENESS_MS)
            while (holder.state != Thread.State.BLOCKED && holder.state != Thread.State.TERMINATED && System.nanoTime() < until) Thread.sleep(1)
            assertEquals(Thread.State.BLOCKED, holder.state)
            assertEquals("not held yet", 0, Calibrator.holds.get())
            assertFalse(ran.get())
        }
        holder.join(minty.emanata.testing.Waits.LIVENESS_MS)
        assertTrue(ran.get())
        assertEquals(0, Calibrator.holds.get())
    }

    @Test
    fun softwareResamplesPayTheFreezeCopyWhereTheReaderMakesOne() {
        assertTrue(Calibration.freezes(pixels(8, false), shownFrozen = true))
        assertTrue(Calibration.freezes(gpu, shownFrozen = true))
        assertFalse(Calibration.freezes(gpu.copy(kept = true), shownFrozen = true))
        assertFalse(Calibration.freezes(pixels(8, false), shownFrozen = false))
        assertFalse(Calibration.freezes(jxl(4, true), shownFrozen = true))
        assertFalse(Calibration.freezes(Candidate(Candidate.Kind.JPEG, 1, pinned = true), shownFrozen = true))
        // Kept and drawn sharpened: no copy; sharpening on the CPU is timed apart, the copy with the resample.
        assertFalse(Calibration.freezes(keptSharp, shownFrozen = true))
        assertFalse(Calibration.freezes(sharpen(4, true), shownFrozen = true))
        assertTrue(BitmapUtils.freezesShown(33))
        assertFalse(BitmapUtils.freezesShown(32))
    }

    @Test
    fun tuningKindsAreChosenApart() {
        val before = Tuning(PixelEngine.GPU, 1, false, 1, false)
        val t = Calibration.tuning(
            listOf(Timing(pixels(2, true), 50.0, 90.0), Timing(pixels(8, false), 40.0, 200.0), Timing(jxl(4, true), 170.0, 600.0)),
            before
        )
        assertEquals(Tuning(PixelEngine.NATIVE, 8, false, 4, true, screen = mapOf(PageClass.PLAIN to nativePlain, PageClass.SHARPENED to nativePlain)), t)
    }

    @Test
    fun defaultsAreOnePerLargeCorePinned() {
        assertEquals(Tuning(PixelEngine.NATIVE, 4, true, 4, true), Tuning.defaults(tablet, 8))
        // No large cores to pin to: unpinned, as every setup calibration times there.
        assertEquals(Tuning(PixelEngine.NATIVE, 8, false, 8, false, false, false), Tuning.defaults(allBig, 8))
    }

    @Test
    fun withoutLargeCoresTheDefaultsGetNoAllowance() {
        val before = Tuning.defaults(allBig, 8)
        // 2 threads within the tolerance of 8 for less CPU, within the runs' CPU spread: 2 wins over the 8 in effect.
        val t = listOf(Timing(pixels(2, false), 16.0, 70.0, 2.0, 10.0), Timing(pixels(8, false), 14.0, 77.0, 2.0, 10.0))
        assertEquals(2, Calibration.tuning(t, before).pixelThreads)
        assertFalse(Calibration.tuning(t, before).pixelPinned)
    }

    @Test
    fun theSetupInEffectIsNotFavoredWithinNoise() {
        // 40 ms less CPU time, half the runs' CPU spread: the cheaper one wins whichever is in effect.
        val t = listOf(Timing(jxl(4, true), 110.0, 600.0, 10.0, 80.0), Timing(jxl(8, false), 100.0, 560.0, 10.0, 80.0))
        assertEquals(jxl(8, false), Calibration.pick(t)!!.candidate)
        for (before in listOf(Tuning(PixelEngine.NATIVE, 4, true, 4, true), Tuning(PixelEngine.NATIVE, 4, true, 8, false))) {
            val chosen = Calibration.tuning(t, before)
            assertEquals(8 to false, chosen.jxlThreads to chosen.jxlPinned)
        }
        // Resampling and the GPU's caller alike.
        val p = listOf(Timing(pixels(4, true), 30.0, 101.0, 1.0, 10.0), Timing(pixels(8, false), 28.0, 100.0, 1.0, 10.0))
        val g = listOf(Timing(gpu, 10.0, 10.0, 1.0, 5.0), Timing(gpu.copy(pinned = false), 10.0, 9.9, 1.0, 5.0))
        val chosen = Calibration.tuning(p + g, Tuning(PixelEngine.GPU, 4, true, 4, true, gpuPinned = true))
        assertEquals(Triple(8, false, false), Triple(chosen.pixelThreads, chosen.pixelPinned, chosen.gpuPinned))
    }

    @Test
    fun anEarlierPickGetsNoAllowanceOutsideTheTolerance() {
        // pick and tuning take no margin argument any more, so this pins the only path there is.
        // 4 large cores 24 % slower than 8 threads for two thirds of the CPU: just outside the tolerance.
        val t = listOf(Timing(pixels(2, true), 44.0, 79.0), Timing(pixels(4, true), 31.0, 105.0, 2.0), Timing(pixels(8, false), 25.0, 150.0, 1.0))
        assertEquals(pixels(8, false), Calibration.pick(t)!!.candidate)
        // The tuning in effect, a calibration's earlier pick, gives way alike for resampling, the GPU's caller and JPEG XL.
        val before = Tuning(PixelEngine.NATIVE, 4, true, 4, true, gpuPinned = true)
        val g = listOf(Timing(gpu, 14.9, 10.0, 1.0), Timing(gpu.copy(pinned = false), 12.0, 15.0, 1.0))
        val j = listOf(Timing(jxl(4, true), 65.0, 220.0, 1.0), Timing(jxl(8, false), 50.0, 330.0, 1.0))
        val picked = Calibration.tuning(t + g + j, before)
        assertEquals(8 to false, picked.pixelThreads to picked.pixelPinned)
        assertEquals(PixelEngine.GPU to false, picked.engine to picked.gpuPinned)
        assertEquals(8 to false, picked.jxlThreads to picked.jxlPinned)
        // Back within the tolerance, the cheaper one wins over 8 threads in effect.
        val near = listOf(Timing(pixels(4, true), 29.0, 101.0, 2.0), Timing(pixels(8, false), 25.0, 150.0, 1.0))
        val back = Calibration.tuning(near, before.copy(pixelThreads = 8, pixelPinned = false))
        assertEquals(4 to true, back.pixelThreads to back.pixelPinned)
    }

    @Test
    fun aCalibrationKeptByTheLastVersionStillAppliesUntilTheNextRun() {
        val pick = Tuning(PixelEngine.NATIVE, 4, true, 4, true)
        val system = "build-1"
        val record = org.json.JSONObject(
            org.json.JSONObject().put("fingerprint", Calibration.fingerprint(Calibration.VERSION - 1, system))
                .put("tuning", pick.toJson()).put("powerSave", false).toString()
        )
        assertEquals(pick, Tuning.of(record.optJSONObject("tuning")))
        assertTrue(Calibration.due(record, Calibration.fingerprint(Calibration.VERSION, system)))
    }

    @Test
    fun theLeastCpuTimeWinsByAnyMargin() {
        // CPU in whole ms, every burst alike: spread 0. A 3 ms gap on ~85 ms decides, whichever is in effect.
        val t = listOf(Timing(pixels(2, true), 50.6, 85.0, 1.1, 0.0), Timing(pixels(4, true), 45.0, 82.0, 1.0, 0.0))
        val before = Tuning(PixelEngine.NATIVE, 2, true, 4, true)
        assertEquals(4, Calibration.tuning(t, before).pixelThreads)
        assertEquals(4, Calibration.tuning(t, before.copy(pixelThreads = 4)).pixelThreads)
        // Tiny CPU times: 1 ms decides too.
        val tiny = listOf(Timing(pixels(1, true), 10.0, 11.0), Timing(pixels(2, true), 9.0, 10.0))
        assertEquals(2, Calibration.tuning(tiny, before.copy(pixelThreads = 1)).pixelThreads)
        // Equal CPU time: the lower wall time.
        val even = listOf(Timing(pixels(2, true), 50.0, 85.0), Timing(pixels(4, true), 45.0, 85.0))
        assertEquals(4, Calibration.tuning(even, before).pixelThreads)
    }

    @Test
    fun withinTheSpreadOfTheFastestCountsAsFast() {
        // 25 % slower, but the fastest's runs spread over 30 ms.
        val t = listOf(Timing(jxl(8, false), 100.0, 1000.0, wallSpreadMs = 30.0), Timing(jxl(4, true), 125.0, 600.0))
        assertEquals(jxl(4, true), Calibration.pick(t)!!.candidate)
    }

    @Test
    fun pagesReadAheadDecodeOnAsManyThreadsAsPagesShown() {
        val chosen = Calibration.tuning(listOf(Timing(jxl(2, true), 160.0, 330.0), Timing(jxl(4, true), 100.0, 400.0)), Tuning.defaults(tablet, 8))
        assertEquals(4, chosen.jxlThreads)
        assertTrue(chosen.jxlPinned)
        val kept = listOf(NativeResampler.engine, NativeResampler.threads, NativeResampler.laterThreads, NativeResampler.pinned, JxlPages.threads, JxlPages.laterThreads, JxlPages.pinned)
        try {
            JxlPages.laterThreads = 1
            chosen.apply()
            assertEquals(4, JxlPages.laterThreads)
            chosen.copy(pixelPinned = true, gpuPinned = false).apply()
            assertTrue(NativeResampler.pinned)
            assertFalse(NativeResampler.gpuPinned)
            chosen.copy(jpegPinned = false).apply()
            assertFalse(PlatformPages.jpegPinned)
        } finally {
            PlatformPages.jpegPinned = true
            NativeResampler.gpuPinned = true
            NativeResampler.engine = kept[0] as PixelEngine
            NativeResampler.threads = kept[1] as Int
            NativeResampler.laterThreads = kept[2] as Int
            NativeResampler.pinned = kept[3] as Boolean
            JxlPages.threads = kept[4] as Int
            JxlPages.laterThreads = kept[5] as Int
            JxlPages.pinned = kept[6] as Boolean
        }
    }

    @Test
    fun tuningRoundTripsAndRejectsJunk() {
        val t = Tuning(PixelEngine.GPU, 6, false, 3, true, false, gpuPinned = false)
        assertEquals(t, Tuning.of(org.json.JSONObject(t.toJson().toString())))
        assertNull(Tuning.of(org.json.JSONObject(t.toJson().apply { remove("gpuPinned") }.toString())))
        // Kept before platform JPEG was calibrated: pinned.
        assertTrue(Tuning.of(org.json.JSONObject(t.toJson().apply { remove("jpegPinned") }.toString()))!!.jpegPinned)
        assertNull(Tuning.of(null))
        assertNull(Tuning.of(org.json.JSONObject("{\"engine\":\"cuda\",\"pixelThreads\":1,\"pixelPinned\":true,\"jxlThreads\":1,\"jxlPinned\":true}")))
        assertNull(Tuning.of(org.json.JSONObject("{\"engine\":\"native\"}")))
        assertEquals(16, Tuning.of(org.json.JSONObject(t.copy(pixelThreads = 99).toJson().toString()))!!.pixelThreads)
    }

    @Test
    fun pagesAreMadeOncePerFingerprintAndOlderOnesGo() {
        val dir = kotlin.io.path.createTempDirectory("calibration").toFile()
        try {
            java.io.File(dir, "page-q90.jpg").writeBytes(byteArrayOf(9))
            java.io.File(dir, "other.bin").writeBytes(byteArrayOf(7))
            var made = 0
            fun page(f: String) = Calibration.cachedPage(dir, "page-q90", "jpg", f) { made++; byteArrayOf(made.toByte()) }
            assertEquals(listOf<Byte>(1), page("a")!!.toList())
            assertEquals(listOf<Byte>(1), page("a")!!.toList())
            // A new app or system build: made anew, the one before deleted with the unversioned one.
            assertEquals(listOf<Byte>(2), page("b")!!.toList())
            assertEquals(2, made)
            assertEquals(listOf("other.bin", "page-q90-%08x.jpg".format("b".hashCode())), dir.list()!!.sorted())
            assertNull(Calibration.cachedPage(dir, "page-q91", "jxl", "b") { null })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun calibrationIsDueAfterASystemUpdateOrAVersionBumpNotAnAppUpdate() {
        val a = Calibration.fingerprint(2, "brand/device:16/BUILD1")
        assertTrue(a != Calibration.fingerprint(3, "brand/device:16/BUILD1"))
        assertTrue(a != Calibration.fingerprint(2, "brand/device:16/BUILD2"))
        assertEquals(a, Calibration.fingerprint(2, "brand/device:16/BUILD1"))
        val kept = org.json.JSONObject().put("fingerprint", a)
        assertFalse(Calibration.due(kept, Calibration.fingerprint(2, "brand/device:16/BUILD1")))
        assertTrue(Calibration.due(kept, Calibration.fingerprint(Calibration.VERSION + 1, "brand/device:16/BUILD1")))
        // Pages are made anew after every app update too: the drawing or encoders may change.
        val page = Calibration.pageFingerprint("12@100", "brand/device:16/BUILD1")
        assertTrue(page != Calibration.pageFingerprint("12@200", "brand/device:16/BUILD1"))
        assertTrue(page != Calibration.pageFingerprint("12@100", "brand/device:16/BUILD2"))
    }

    @Test
    fun onlyACalibrationOfThisVersionCountsAsTheSameVersion() {
        val v = Calibration.VERSION
        assertTrue(Calibration.sameVersion(org.json.JSONObject().put("fingerprint", Calibration.fingerprint(v, "brand/device:16/BUILD1"))))
        assertFalse(Calibration.sameVersion(org.json.JSONObject().put("fingerprint", Calibration.fingerprint(v - 1, "brand/device:16/BUILD1"))))
        assertFalse(Calibration.sameVersion(org.json.JSONObject().put("fingerprint", Calibration.fingerprint(v * 10 + 1, "b"))))
        assertFalse(Calibration.sameVersion(org.json.JSONObject()))
        assertFalse(Calibration.sameVersion(null))
    }

    @Test
    fun theMethodIsPinnedToItsVersion() {
        // Never edit a pinned hash: a change to the method bumps Calibration.VERSION and pins its hash beside the others.
        val pinned = mapOf(
            3 to PINNED_V3, 4 to PINNED_V4, 5 to PINNED_V5, 6 to PINNED_V6, 7 to PINNED_V7, 8 to PINNED_V8, 9 to PINNED_V9, 10 to PINNED_V10
        )
        val hash = "%08x".format(Calibrator.method().hashCode())
        assertEquals("The calibration method changed: bump Calibration.VERSION and pin $hash for it", pinned[Calibration.VERSION], hash)
        assertEquals(pinned.size, pinned.values.toSet().size)
    }

    @Test
    fun cpuTimeIsWeighedByTheCapacityOfTheCoresItRanOn() {
        val caps = intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024)
        // All on the fastest core: as is.
        assertEquals(100.0, Calibration.weighted(100.0, longArrayOf(0, 0, 0, 0, 0, 0, 0, 5_000_000), caps), 1e-9)
        // All on little cores: (261/1024)^2 of it.
        assertEquals(100.0 * (261.0 / 1024) * (261.0 / 1024), Calibration.weighted(100.0, longArrayOf(1_000_000, 1_000_000, 0, 0, 0, 0, 0, 0), caps), 1e-9)
        // Half little, half on a middle core.
        assertEquals(100.0 * (0.5 * Calibration.coreWeight(261, 1024) + 0.5 * Calibration.coreWeight(805, 1024)), Calibration.weighted(100.0, longArrayOf(3, 0, 0, 0, 0, 3, 0, 0), caps), 1e-9)
        // Nothing counted, or capacities unknown: as is.
        assertEquals(100.0, Calibration.weighted(100.0, LongArray(8), caps), 0.0)
        assertEquals(100.0, Calibration.weighted(100.0, longArrayOf(5, 5), IntArray(0)), 0.0)
        // A core past the known capacities counts as the fastest.
        assertEquals(100.0, Calibration.weighted(100.0, longArrayOf(0, 0, 7), intArrayOf(512, 1024)), 1e-9)
    }

    @Test
    fun gpuPlacementsAreWeighedByWhereTheirCallerRanButNeverBeatTheCpuOnIt() {
        val caps = intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024)
        // The ledger counts only the band's calling thread (6 of 30 ms, pinned to a middle core); the
        // driver's threads it does not count are taken to run there too.
        val bigMs = Calibration.weighted(30.0, longArrayOf(0, 0, 0, 0, 0, 6_000_000, 0, 0), caps)
        assertEquals(30.0 * Calibration.coreWeight(805, 1024), bigMs, 1e-9)
        val littleMs = Calibration.weighted(30.0, longArrayOf(6_000_000, 0, 0, 0, 0, 0, 0, 0), caps)
        assertTrue(littleMs < bigMs)
        // Equally fast: the caller left on the little cores costs less, so it wins.
        val cpu = Timing(pixels(4, true), 50.0, 101.0)
        val placed = Calibration.tuning(listOf(cpu, Timing(gpu, 30.0, 30.0, weightedMs = bigMs), Timing(gpu.copy(pinned = false), 31.0, 30.0, weightedMs = littleMs)), Tuning.defaults(tablet, 8))
        assertEquals(PixelEngine.GPU to false, placed.engine to placed.gpuPinned)
        // Its weighed CPU time never makes the GPU win: only its wall time does.
        val cheap = Timing(gpu, 33.0, 30.0, weightedMs = littleMs)
        assertEquals(PixelEngine.NATIVE, Calibration.tuning(listOf(Timing(pixels(4, true), 34.0, 101.0), cheap), Tuning.defaults(tablet, 8)).engine)
    }

    @Test
    fun weighedCpuTimeBreaksTiesSoLittleCoresCanWin() {
        // The measured chip: 6 little cores (capacity 435) and 2 large ones (1024). On battery alone, JPEG XL on 8 threads
        // used 19 % less energy per page than on the 2 large cores, for 2.1x the CPU time (970 against 2070 ms a page).
        val caps = intArrayOf(435, 435, 435, 435, 435, 435, 1024, 1024)
        fun spread(littleShare: Double) = LongArray(8) { if (it < 6) (littleShare / 6 * 1e9).toLong() else ((1 - littleShare) / 2 * 1e9).toLong() }
        val bigOnly = longArrayOf(0, 0, 0, 0, 0, 0, 500_000_000, 500_000_000)
        // Walls made close, so the tie-break decides (measured, 8 threads were 38 % faster and won outright).
        fun two() = Timing(jxl(2, true), 330.0, 970.0, weightedMs = Calibration.weighted(970.0, bigOnly, caps))
        fun eight(littleShare: Double) = Timing(jxl(8, false), 300.0, 2070.0, weightedMs = Calibration.weighted(2070.0, spread(littleShare), caps))
        // CPU time spread evenly over the 8 cores (3/4 on the little ones): weighed, 8 threads cost 0.81 of the large cores, as measured.
        assertEquals(0.81, eight(0.75).weightedMs / two().weightedMs, 0.02)
        assertEquals(jxl(8, false), Calibration.pick(listOf(two(), eight(0.75)))!!.candidate)
        // Both clusters flat out for the 302 ms a page took: 604 of the 2070 ms on the large cores; 8 threads still win.
        assertEquals(jxl(8, false), Calibration.pick(listOf(two(), eight(1 - 604.0 / 2070)))!!.candidate)
        // Raw CPU time would pick the large cores; so would capacity alone (2.1 x (0.25 + 0.75 x 0.42) = 1.19).
        assertEquals(jxl(2, true), Calibration.pick(listOf(two().copy(weightedMs = 970.0), eight(0.75).copy(weightedMs = 2070.0)))!!.candidate)
        assertTrue(2070.0 * (0.25 + 0.75 * 435 / 1024) > 970.0)
        // With most of the time on the large cores, 8 threads cost more and lose.
        assertEquals(jxl(2, true), Calibration.pick(listOf(two(), eight(0.5)))!!.candidate)
        // Among setups both fast, the lesser weighed CPU time wins even with more raw CPU time.
        val a = Timing(jxl(4, true), 100.0, 300.0, weightedMs = 280.0)
        val b = Timing(jxl(8, false), 95.0, 400.0, weightedMs = 220.0)
        assertEquals(jxl(8, false), Calibration.pick(listOf(a, b))!!.candidate)
        // However close the weighed times, the lesser wins over the setup in effect.
        val c = Timing(jxl(8, false), 95.0, 400.0, weightedMs = 270.0)
        val chosen = Calibration.tuning(listOf(a, c), Tuning(PixelEngine.NATIVE, 4, true, 4, true))
        assertEquals(8 to false, chosen.jxlThreads to chosen.jxlPinned)
    }

    @Test
    fun otherThreadsCountWhatTheyGainedDuringASample() {
        val before = mapOf(1 to 1_000_000L, 2 to 5_000_000L, 3 to 0L)
        // 1: calibration's own, +50 ms; 2: +3 ms; 3: UI, +9 ms; 4: born since, 1.5 ms; 5 gone.
        val after = mapOf(1 to 51_000_000L, 2 to 8_000_000L, 3 to 9_000_000L, 4 to 1_500_000L)
        assertEquals(4.5, Calibration.othersMs(before, after) { it == 1 || it == 3 }, 1e-9)
        // A thread's time never goes back.
        assertEquals(0.0, Calibration.othersMs(mapOf(7 to 10L), mapOf(7 to 5L)) { false }, 0.0)
        // A tenth of a core over the sample, but at least 2 ms; a tick more when times come in ticks.
        assertFalse(Calibration.othersBusy(4.5, 50.0, coarse = false))
        assertTrue(Calibration.othersBusy(5.5, 50.0, coarse = false))
        assertFalse(Calibration.othersBusy(1.9, 5.0, coarse = false))
        assertTrue(Calibration.othersBusy(2.1, 5.0, coarse = false))
        assertFalse(Calibration.othersBusy(10.0, 5.0, coarse = true))
        assertTrue(Calibration.othersBusy(12.1, 5.0, coarse = true))
        // A shared pool thread that ran calibration's bands counts only its time beyond what the ledger counted.
        assertEquals(1.0, Calibration.othersMs(mapOf(8 to 0L), mapOf(8 to 41_000_000L), mapOf(8 to 40_000_000L)) { false }, 1e-9)
        assertEquals(0.0, Calibration.othersMs(mapOf(8 to 0L), mapOf(8 to 39_000_000L), mapOf(8 to 40_000_000L)) { false }, 0.0)
        assertTrue(Calibration.housekeeping("HeapTaskDaemon"))
        assertTrue(Calibration.housekeeping("Jit thread pool"))
        assertFalse(Calibration.housekeeping("DefaultDispatch"))
        assertFalse(Calibration.housekeeping("binder:123_2"))
    }

    @Test
    fun aSampleLeavesOutCalibrationsOwnTheUiAndHousekeepingButNotPoolThreads() {
        val names = mapOf(10 to "calibration", 11 to "RenderThread", 12 to "HeapTaskDaemon", 13 to "DefaultDispatch", 14 to "OkHttp Dispatch")
        val skip = Calibration.skips(own = setOf(10), ui = listOf(1, 11)) { names[it] ?: "" }
        assertTrue(skip(10))
        assertTrue(skip(1))
        assertTrue(skip(11))
        assertTrue(skip(12))
        assertFalse(skip(13))
        assertFalse(skip(14))
        // Together: the pool thread's band time is calibration's, the rest of it and the other thread's are not.
        val before = mapOf(10 to 0L, 1 to 0L, 11 to 0L, 12 to 0L, 13 to 0L, 14 to 0L)
        val after = mapOf(10 to 90_000_000L, 1 to 30_000_000L, 11 to 20_000_000L, 12 to 15_000_000L, 13 to 52_000_000L, 14 to 3_000_000L)
        assertEquals(5.0, Calibration.othersMs(before, after, mapOf(13 to 50_000_000L), skip), 1e-9)
    }

    @Test
    fun threadsBornDuringAGpuRunAreCalibrationsOwn() {
        val born = Calibration.bornDuringGpuRun(setOf(1, 2, 3), setOf(1, 3, 40, 41))
        assertEquals(setOf(40, 41), born)
        val skip = Calibration.skips(own = setOf(10) + born, ui = listOf(1)) { "" }
        assertTrue(skip(40))
        assertTrue(skip(41))
        assertFalse(skip(3))
    }

    @Test
    fun threadsThatEndedDuringASampleCountFromTheProcessTime() {
        val before = mapOf(1 to 0L, 2 to 10_000_000L, 3 to 0L)
        // 1 still there (+40 ms); 2 ended; 3 ended, a JPEG XL worker the ledger counted 20 ms for; 4 born (+5 ms).
        val after = mapOf(1 to 40_000_000L, 4 to 5_000_000L)
        val counted = mapOf(3 to 20_000_000L)
        // The process used 72 ms: 40 + 5 by threads still there, 20 by the worker, 7 by thread 2 before it ended.
        assertEquals(7.0, Calibration.goneMs(72.0, before, after, counted), 1e-9)
        // Nothing ended: nothing gone; never below 0.
        assertEquals(0.0, Calibration.goneMs(45.0, before, after, emptyMap()), 1e-9)
        assertEquals(0.0, Calibration.goneMs(30.0, before, after, counted), 0.0)
    }

    @Test
    fun batteryTemperatureStandsInWhereThereIsNoThermalStatus() {
        assertEquals(0, Calibration.batteryStatus(399))
        assertEquals(Calibration.LIGHT, Calibration.batteryStatus(400))
        assertEquals(Calibration.LIGHT, Calibration.batteryStatus(419))
        assertEquals(Calibration.HOT, Calibration.batteryStatus(420))
        // A thermal HAL: its status alone, a warm battery or not.
        assertEquals(0, Calibration.heatStatus(0, thermalKnown = true, batteryTenthsC = 450))
        assertEquals(3, Calibration.heatStatus(3, thermalKnown = true, batteryTenthsC = 300))
        // None: the battery's.
        assertEquals(Calibration.HOT, Calibration.heatStatus(null, thermalKnown = false, batteryTenthsC = 430))
        assertEquals(Calibration.HOT, Calibration.heatStatus(0, thermalKnown = false, batteryTenthsC = 430))
        assertEquals(0, Calibration.heatStatus(null, thermalKnown = false, batteryTenthsC = null))
        // Cannot be told: the higher.
        assertEquals(Calibration.LIGHT, Calibration.heatStatus(0, thermalKnown = null, batteryTenthsC = 405))
        assertEquals(Calibration.HOT, Calibration.heatStatus(2, thermalKnown = null, batteryTenthsC = 300))
        // The battery's status is waited out like the thermal one.
        assertEquals("too warm (thermal status 2)", Calibration.waitReason(busy = false, thermalStatus = Calibration.heatStatus(0, null, 425), powerSave = false, underSaver = false))
    }

    @Test
    fun aSlowSetupsOwnOutlierDoesNotMakeItFast() {
        // 2 threads 23.4 ms with one 37 ms run, 8 threads 14.2 steady: 2 is 65 % slower, its own spread no excuse.
        val t = listOf(Timing(pixels(2, false), 23.4, 45.0, wallSpreadMs = 14.0), Timing(pixels(8, false), 14.2, 77.0, wallSpreadMs = 1.0))
        assertEquals(pixels(8, false), Calibration.pick(t)!!.candidate)
    }

    @Test
    fun spreadIgnoresAnOutlier() {
        // Max-min would say 14 ms.
        assertEquals(0.3, Calibration.spread(listOf(23.2, 23.3, 23.4, 23.5, 37.2)), 1e-9)
        // Steady runs: three median absolute deviations.
        assertEquals(6.0, Calibration.spread(listOf(98.0, 100.0, 102.0, 104.0, 96.0)), 1e-9)
        assertEquals(0.0, Calibration.spread(emptyList()), 0.0)
    }

    @Test
    fun dueForANewBuildOrACalibrationUnderBatterySaver() {
        fun kept(f: String, saver: Boolean? = null) = org.json.JSONObject().put("fingerprint", f).apply { saver?.let { put("powerSave", it) } }
        assertFalse(Calibration.due(null, null))
        assertTrue(Calibration.due(null, "a"))
        assertTrue(Calibration.due(kept("b"), "a"))
        assertFalse(Calibration.due(kept("a"), "a"))
        assertFalse(Calibration.due(kept("a", saver = false), "a"))
        assertTrue(Calibration.due(kept("a", saver = true), "a"))
    }

    @Test
    fun aForcedRunGoesOnUnderBatterySaverAndOffTheCharger() {
        assertEquals("battery saver on", Calibration.waitReason(busy = false, thermalStatus = 0, powerSave = true, underSaver = false))
        assertNull(Calibration.waitReason(busy = false, thermalStatus = 0, powerSave = true, underSaver = true))
        assertEquals("too warm (thermal status 2)", Calibration.waitReason(busy = false, thermalStatus = 2, powerSave = false, underSaver = true))
        assertEquals("app busy", Calibration.waitReason(busy = true, thermalStatus = 0, powerSave = true, underSaver = true))
        assertNull(Calibration.waitReason(busy = false, thermalStatus = 1, powerSave = false, underSaver = false))
        // After a wait for heat, light throttling is waited out too.
        assertEquals("too warm (thermal status 1)", Calibration.waitReason(busy = false, thermalStatus = 1, powerSave = false, underSaver = false, cooling = true))
        assertNull(Calibration.waitReason(busy = false, thermalStatus = 0, powerSave = false, underSaver = false, cooling = true))
        assertNull(Calibration.stopReason(held = false, reading = false, inFront = true))
        assertEquals(Calibration.READING, Calibration.stopReason(held = false, reading = true, inFront = true))
        assertEquals(Calibration.AWAY, Calibration.stopReason(held = false, reading = false, inFront = false))
        assertEquals("held off by a check", Calibration.stopReason(held = true, reading = false, inFront = true))
    }

    @Test
    fun heatWhileTimingEndsTheRunAndWaitsAreBudgetedInAll() {
        val warm = "too warm (thermal status 2)"
        // Before timing, heat is waited out, within the budget.
        assertNull(Calibration.giveUp(warm, hot = true, timing = false, waitedMs = 60_000))
        assertEquals("too warm (thermal status 2) while timing", Calibration.giveUp(warm, hot = true, timing = true, waitedMs = 0))
        // Other waits, before or during timing, share one budget for the whole run.
        assertNull(Calibration.giveUp("app busy", hot = false, timing = true, waitedMs = Calibration.GIVE_UP_MS))
        assertEquals("waited over 120 s in all: app busy", Calibration.giveUp("app busy", hot = false, timing = true, waitedMs = Calibration.GIVE_UP_MS + 1))
    }

    @Test
    fun theAppIsCheckedForIdleAtTheStartAndAfterADisturbedSample() {
        val checks = IdleChecks()
        // The start tries for a while.
        assertEquals(Calibration.SETTLE_MS, checks.due())
        checks.checked(idle = false)
        // Not idle by then: each later wait tries once.
        assertEquals(0L, checks.due())
        checks.checked(idle = true)
        // Found idle: samples check during themselves, with no idle check before.
        assertNull(checks.due())
        assertNull(checks.due())
        // A disturbed sample: the next one waits for idle, with one try.
        checks.disturbed()
        assertEquals(0L, checks.due())
        checks.checked(idle = true)
        assertNull(checks.due())
    }

    @Test
    fun deviceStateIsReadAgainAtMostOnceASecond() {
        assertTrue(Calibration.refreshDue(null, 0L))
        assertFalse(Calibration.refreshDue(10_000L, 10_000L + Calibration.CHECK_MS - 1))
        assertTrue(Calibration.refreshDue(10_000L, 10_000L + Calibration.CHECK_MS))
    }

    @Test
    fun theTargetIsThePageFitToTheScreenHeldUpright() {
        assertEquals(1848 to 2772, Calibration.target(1848, 2960, 2000, 3000))
        assertEquals(1848 to 2772, Calibration.target(2960, 1848, 2000, 3000))
        assertEquals(1200 to 1800, Calibration.target(1200, 2000, 2000, 3000))
        assertEquals(1440 to 2160, Calibration.target(1440, 3120, 2000, 3000))
        // Never enlarged.
        assertEquals(2000 to 3000, Calibration.target(2560, 4000, 2000, 3000))
    }

    @Test
    fun medianOfOddAndEven() {
        assertEquals(2.0, Calibration.median(listOf(3.0, 1.0, 2.0)), 0.0)
        assertEquals(2.5, Calibration.median(listOf(4.0, 1.0, 2.0, 3.0)), 0.0)
        assertTrue(Calibration.median(emptyList()).isNaN())
    }

    /** Times each candidate from [walls], runs in turn; [fair] and [still] script the device's state. */
    private class FakeProbe(
        val walls: Map<Candidate, List<Double>>,
        val fair: () -> Boolean = { true },
        val still: () -> Boolean = { true },
        override val why: String? = null
    ) : CalibrationProbe {
        val order = ArrayList<String>()
        private val runs = HashMap<Candidate, Int>()

        override fun time(candidate: Candidate): RunTime? {
            val list = walls[candidate] ?: return null
            val i = runs.merge(candidate, 1, Int::plus)!! - 1
            order += candidate.key
            val w = list[i % list.size]
            return RunTime(w, w * 2, w * 3)
        }

        override fun awaitFair(): Boolean = fair()
        override fun stillFair(): Boolean = still()
    }

    @Test
    fun progressSaysWhatIsTimedInWhichRoundAndHowFar() {
        val a = pixels(1, true)
        val b = pixels(4, true)
        val missing = jxl(2, true)
        val seen = ArrayList<CalibrationProgress>()
        var disturbed = 1
        val probe = FakeProbe(mapOf(a to listOf(10.0), b to listOf(20.0)), still = { disturbed-- <= 0 })
        CalibrationRun(probe, listOf(a, b, missing), rounds = 2, warmup = 1, burst = 1, warm = false, progress = { seen += it }).run()!!
        // Before each candidate's sample, retries not again: the warm-up round shows as round 1 too; reversed every other round; the one that cannot run drops out of the total.
        assertEquals(listOf(a, b, missing, b, a, a, b), seen.dropLast(1).map { it.candidate })
        assertEquals(listOf(1, 1, 1, 1, 1, 2, 2), seen.dropLast(1).map { it.round })
        assertEquals(listOf(0, 0, 0, 0, 1, 2, 3), seen.dropLast(1).map { it.done })
        assertEquals(listOf(6, 6, 6, 4, 4, 4, 4), seen.dropLast(1).map { it.total })
        assertTrue(seen.all { it.timing })
        // Done at the end.
        assertEquals(CalibrationProgress(timing = true, done = 4, total = 4, candidate = null, round = 2), seen.last())
    }

    @Test
    fun runInterleavesLeavesOutWarmupAndTakesMedians() {
        val a = pixels(1, true)
        val b = pixels(4, true)
        // One run per sample, unwarmed; the first round is the warm-up: 1000 ms, left out.
        val probe = FakeProbe(mapOf(a to listOf(1000.0, 10.0, 30.0, 20.0), b to listOf(1000.0, 5.0, 6.0, 7.0)))
        val t = CalibrationRun(probe, listOf(a, b), rounds = 3, warmup = 1, burst = 1, warm = false).run()!!
        assertEquals(listOf(a.key, b.key, b.key, a.key, a.key, b.key, b.key, a.key), probe.order)
        assertEquals(Timing(a, 20.0, 40.0, 30.0, 60.0, 60.0, 90.0), t[0])
        assertEquals(Timing(b, 6.0, 12.0, 3.0, 6.0, 18.0, 9.0), t[1])
    }

    @Test
    fun warmingOnlyInTheFirstRoundSkipsLaterWarmRuns() {
        val a = pixels(1, true)
        val probe = FakeProbe(mapOf(a to listOf(10.0)))
        val run = CalibrationRun(probe, listOf(a), rounds = 3, burst = 3, warm = true, warmOnce = true)
        assertNotNull(run.run())
        // 1 warm + 3 timed, then 3 and 3.
        assertEquals(10, probe.order.size)
        assertEquals(3, run.roundsRun)
    }

    @Test
    fun aRunEndsEarlyOnlyOnceTheWinnersStaySettled() {
        val a = pixels(1, true)
        val b = pixels(4, true)
        // b always wins: settled from round 2 on, but never before round 3.
        val steady = FakeProbe(mapOf(a to listOf(20.0), b to listOf(10.0)))
        val run = CalibrationRun(steady, listOf(a, b), rounds = 5, burst = 1, warm = false, winners = { t -> Calibration.pick(t)?.candidate })
        assertNotNull(run.run())
        assertEquals(3, run.roundsRun)
        assertEquals(6, steady.order.size)
        // Winners that change every round: all rounds run.
        var n = 0
        val flipping = FakeProbe(mapOf(a to listOf(20.0), b to listOf(10.0)))
        val noisy = CalibrationRun(flipping, listOf(a, b), rounds = 5, burst = 1, warm = false, winners = { n++ % 2 })
        assertNotNull(noisy.run())
        assertEquals(5, noisy.roundsRun)
        // Without winners every round runs.
        val full = CalibrationRun(FakeProbe(mapOf(a to listOf(20.0), b to listOf(10.0))), listOf(a, b), rounds = 5, burst = 1, warm = false)
        assertNotNull(full.run())
        assertEquals(5, full.roundsRun)
    }

    @Test
    fun eachSampleIsTheMedianOfAWarmedBurst() {
        val a = pixels(1, true)
        // Per sample: a cold run (left out), then 3 back to back, one an outlier.
        val probe = FakeProbe(mapOf(a to listOf(500.0, 10.0, 90.0, 12.0, 500.0, 14.0, 11.0, 70.0)))
        val t = CalibrationRun(probe, listOf(a), rounds = 2).run()!!
        assertEquals(8, probe.order.size)
        // Samples 12 and 14.
        assertEquals(13.0, t[0].wallMs, 0.0)
    }

    @Test
    fun aSetupThatCannotRunIsLeftOut() {
        val a = pixels(1, true)
        val probe = FakeProbe(mapOf(a to listOf(10.0)))
        val t = CalibrationRun(probe, listOf(a, gpu), rounds = 2, burst = 1, warm = false).run()!!
        assertEquals(listOf(a), t.map { it.candidate })
        // The one that runs ran in both rounds.
        assertEquals(listOf(a.key, a.key), probe.order)
    }

    @Test
    fun disturbedSamplesAreMadeAgainUpToALimit() {
        val a = pixels(1, true)
        var n = 0
        // Every other sample is disturbed.
        val probe = FakeProbe(mapOf(a to listOf(10.0)), still = { n++ % 2 == 1 })
        val counted = CalibrationRun(probe, listOf(a), rounds = 2, retries = 5)
        val t = counted.run()
        assertNotNull(t)
        assertEquals(2, counted.redone)
        // 4 samples of a warm run and 3 timed.
        assertEquals(16, probe.order.size)
        val never = FakeProbe(mapOf(a to listOf(10.0)), still = { false })
        val run = CalibrationRun(never, listOf(a), rounds = 2, burst = 1, warm = false, retries = 3)
        assertNull(run.run())
        assertEquals(4, never.order.size)
        assertEquals("disturbed 4 times", run.why)
        // Samples of a warm run and 3 timed: 4 times as many redone.
        val warmed = FakeProbe(mapOf(a to listOf(10.0)), still = { false })
        val longer = CalibrationRun(warmed, listOf(a), rounds = 2, retries = 3)
        assertNull(longer.run())
        assertEquals("disturbed 13 times", longer.why)
        assertEquals(13 * 4, warmed.order.size)
    }

    @Test
    fun timeOnSamplesMadeAgainIsCounted() {
        val a = pixels(1, true)
        var n = 0
        var now = 0L
        // The first sample is disturbed; each run takes 5 ms on the run's clock.
        val probe = object : CalibrationProbe {
            override fun time(candidate: Candidate): RunTime {
                now += 5_000_000
                return RunTime(5.0, 5.0)
            }
            override fun awaitFair() = true
            override fun stillFair() = n++ > 0
        }
        val run = CalibrationRun(probe, listOf(a), rounds = 1, burst = 1, warm = false, nanos = { now })
        assertNotNull(run.run())
        assertEquals(1, run.redone)
        assertTrue("${run.redoneMs}", run.redoneMs in 5L..500L)
        val clean = CalibrationRun(FakeProbe(mapOf(a to listOf(10.0))), listOf(a), rounds = 1)
        assertNotNull(clean.run())
        assertEquals(0L, clean.redoneMs)
    }

    /** Times every run 10 ms; [still] and [saver] script the device's state. */
    private class SaverProbe(val still: () -> Boolean, val saver: () -> Boolean) : CalibrationProbe {
        override fun time(candidate: Candidate) = RunTime(10.0, 20.0)
        override fun awaitFair() = true
        override fun stillFair() = still()
        override val powerSave: Boolean get() = saver()
    }

    @Test
    fun batterySaverIsRecordedOnlyForSamplesKeptUnderIt() {
        val a = pixels(1, true)
        // Off for every sample (on only while an automatic run waits): not recorded.
        val off = CalibrationRun(SaverProbe({ true }, { false }), listOf(a), rounds = 2)
        assertNotNull(off.run())
        assertFalse(off.sawPowerSave)
        // On for a sample a run measuring under saver keeps: recorded.
        var on = false
        val kept = CalibrationRun(SaverProbe({ true.also { on = !on } }, { on }), listOf(a), rounds = 2)
        assertNotNull(kept.run())
        assertTrue(kept.sawPowerSave)
        // On only for a disturbed sample, made again with it off: not recorded.
        var n = 0
        val redone = CalibrationRun(SaverProbe({ n++ > 0 }, { n == 0 }), listOf(a), rounds = 1)
        assertNotNull(redone.run())
        assertFalse(redone.sawPowerSave)
    }

    @Test
    fun anUnfairDeviceOrAStopEndsTheRunSayingWhy() {
        val a = pixels(1, true)
        val unfair = CalibrationRun(FakeProbe(mapOf(a to listOf(10.0)), fair = { false }, why = "battery saver on"), listOf(a))
        assertNull(unfair.run())
        assertEquals("battery saver on", unfair.why)
        var asked = 0
        val stopped = CalibrationRun(FakeProbe(mapOf(a to listOf(10.0))), listOf(a))
        assertNull(stopped.run { asked++ > 2 })
        assertFalse(asked < 3)
        assertEquals("stopped", stopped.why)
    }

    /**
     * A device whose cores clock down while calibration checks it is idle: the first run
     * after each check is slower, threads spread wider the more (one data point: 8 threads
     * 1.5x, 2 on the large cores 1.2x), and runs jitter by [jitter] either way with an
     * outlier 60 % slower one run in [outlierEvery] (0: none).
     */
    private class ClockingProbe(val steady: Map<Candidate, Double>, val cold: Map<Candidate, Double>, val cpuPerWall: Map<Candidate, Double>, seed: Int, val jitter: Double, val outlierEvery: Int) : CalibrationProbe {
        private val random = java.util.Random(seed.toLong())
        private var idle = false

        override fun awaitFair(): Boolean = true.also { idle = true }
        override fun stillFair(): Boolean = true
        override fun time(candidate: Candidate): RunTime {
            val factor = if (idle) cold.getValue(candidate) else 1.0
            idle = false
            val noise = 1 + (random.nextDouble() * 2 - 1) * jitter + if (outlierEvery > 0 && random.nextInt(outlierEvery) == 0) 0.6 else 0.0
            val wall = steady.getValue(candidate) * factor * noise
            return RunTime(wall, wall * cpuPerWall.getValue(candidate))
        }
    }

    @Test
    fun warmedBurstsFindASteadyWinThatColdStartsHide() {
        val two = jxl(2, true)
        val eight = jxl(8, false)
        // Steady: 8 threads on any core 142 ms / 828 CPU, 2 on the large cores 187 / 361: 8 is 24 % faster.
        val steady = mapOf(two to 187.0, eight to 142.0)
        val cold = mapOf(two to 1.2, eight to 1.5)
        val ratio = mapOf(two to 361.0 / 187, eight to 828.0 / 142)
        val before = Tuning(PixelEngine.NATIVE, 2, true, 2, true)
        for (seed in 0 until 50) {
            val probe = ClockingProbe(steady, cold, ratio, seed, jitter = 0.08, outlierEvery = 10)
            val t = CalibrationRun(probe, listOf(two, eight)).run()!!
            assertEquals("seed $seed", Tuning(PixelEngine.NATIVE, 2, true, 8, false), Calibration.tuning(t, before))
        }
        // Timed straight after each idle check, as before: 8 threads look only 5 % faster, and 2 win on CPU.
        val coldOnly = CalibrationRun(ClockingProbe(steady, cold, ratio, 0, jitter = 0.0, outlierEvery = 0), listOf(two, eight), warmup = 1, burst = 1, warm = false).run()!!
        assertEquals(2, Calibration.tuning(coldOnly, before).jxlThreads)
    }
}
