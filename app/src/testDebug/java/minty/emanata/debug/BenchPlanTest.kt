package minty.emanata.debug

import android.app.Application
import android.content.Intent
import minty.emanata.data.WidePages
import minty.emanata.reader.CoreSet
import minty.emanata.reader.PageClass
import minty.emanata.reader.PixelEngine
import minty.emanata.reader.ScreenPick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BenchPlanTest {
    private fun read() = Intent().putExtra("do", "read").putExtra("path", "/books/a.cbz")

    @Test
    fun aChainMayMixNcnnModelsAndShaderChains() {
        // A light de-JPEG step and an Anime4K sharpen: the milestone's chain, in step order whatever the order given.
        val p = BenchPlan.of(read().putExtra("ai", "anime4k-c-s,opencomic-ai-artifact-removal-compact-v2"))!!
        assertEquals(listOf("opencomic-ai-artifact-removal-compact-v2", "anime4k-c-s"), p.ai)
        assertEquals("opencomic-ai-artifact-removal-compact-v2,anime4k-c-s", p.toJson().getString("ai"))
        assertEquals(listOf("cunny-fast-ds-rp"), BenchPlan.aiOf("cunny-fast-ds-rp"))
        assertNull("an id that names no model", BenchPlan.aiOf("anime4k-z-s"))
        assertNull("two upscalers", BenchPlan.aiOf("anime4k-a-s,waifu2x-upconv7-2x"))
        assertEquals(emptyList<String>(), BenchPlan.aiOf("off"))
    }

    @Test
    fun decodeKnobsAreReadAndBounded() {
        val p = BenchPlan.of(read().putExtra("platformcores", "big").putExtra("decoders", 12).putExtra("preload", 3).putExtra("seams", "on").putExtra("platformahead", "off").putExtra("behind", "off").putExtra("sharpen", 140))!!
        assertEquals(CoreSet.BIG, p.platformCores)
        assertEquals(false, p.platformAhead)
        assertEquals(8, p.decodeThreads)
        assertEquals(3, p.preload)
        assertEquals(true, p.seams)
        assertEquals(false, p.behind)
        assertEquals(false, p.toJson().getBoolean("behind"))
        assertEquals(100, p.sharpen)
        assertEquals(100, p.toJson().getInt("sharpen"))
        assertEquals("big", p.toJson().getString("platformCores"))
        assertEquals(false, p.toJson().getBoolean("platformAhead"))
    }

    @Test
    fun howAiTilesTakeGpuBuffersIsReadAndRecorded() {
        for ((name, shared) in listOf("shared" to true, "pooled" to false)) {
            val p = BenchPlan.of(read().putExtra("aibuffers", name))!!
            assertEquals(shared, p.aiShared)
            assertEquals(name, p.toJson().getString("aiBuffers"))
        }
        val p = BenchPlan.of(read())!!
        assertNull("absent: as the reader decides", p.aiShared)
        assertEquals(true, p.toJson().isNull("aiBuffers"))
    }

    @Test
    fun thePngDecoderIsReadAndRecorded() {
        val on = BenchPlan.of(read().putExtra("png", "libdeflate"))!!
        assertEquals(true, on.pngCandidate)
        assertEquals("libdeflate", on.toJson().getString("png"))
        val off = BenchPlan.of(read().putExtra("png", "platform"))!!
        assertEquals(false, off.pngCandidate)
        assertEquals("platform", off.toJson().getString("png"))
        assertNull(BenchPlan.of(read())!!.pngCandidate)
        assertNull(BenchPlan.of(read().putExtra("png", "libpng")))
    }

    @Test
    fun theWidePagesChoiceIsReadAndRecorded() {
        for (w in WidePages.entries) {
            val p = BenchPlan.of(read().putExtra("wide", w.key))!!
            assertEquals(w, p.wide)
            assertEquals(w.key, p.toJson().getString("wide"))
        }
        assertEquals("absent: recorded as kept", true, BenchPlan.of(read())!!.toJson().isNull("wide"))
    }

    @Test
    fun absentKnobsKeepTheSettings() {
        val p = BenchPlan.of(read())!!
        assertNull(p.platformCores)
        assertNull(p.platformAhead)
        assertNull(p.decodeThreads)
        assertNull(p.preload)
        assertNull(p.seams)
        assertNull(p.behind)
        assertNull(p.wide)
        assertNull(p.sharpen)
    }

    @Test
    fun zoomingInputIsPagedOnly() {
        assertEquals(BenchPlan.ZOOM, BenchPlan.of(read().putExtra("input", "zoom"))!!.input)
        assertEquals(BenchPlan.DRAG, BenchPlan.of(read().putExtra("input", "zoom").putExtra("layout", "continuous"))!!.input)
        assertNull(BenchPlan.of(read().putExtra("input", "pinch")))
    }

    @Test
    fun unknownValuesRefuseThePlan() {
        assertNull(BenchPlan.of(read().putExtra("platformcores", "little")))
        assertNull(BenchPlan.of(read().putExtra("seams", "maybe")))
        assertNull(BenchPlan.of(read().putExtra("platformahead", "maybe")))
        assertNull(BenchPlan.of(read().putExtra("behind", "maybe")))
        assertNull(BenchPlan.of(read().putExtra("wide", "rotate")))
        assertNull(BenchPlan.of(read().putExtra("aibuffers", "on")))
    }

    @Test
    fun anEngineGivenSetsEveryPageClassAndKeepsPagesOnlyOnTheGpu() {
        val gpu = BenchPlan.screen(PixelEngine.GPU, gpuPinned = false, keep = true)
        assertEquals(PageClass.entries.associateWith { ScreenPick(PixelEngine.GPU, gpuPinned = false, kept = true) }, gpu)
        val native = BenchPlan.screen(PixelEngine.NATIVE, gpuPinned = true, keep = true)
        assertEquals(PageClass.entries.associateWith { ScreenPick(PixelEngine.NATIVE, gpuPinned = true) }, native)
        assertEquals(ScreenPick(PixelEngine.GPU, gpuPinned = true), BenchPlan.screen(PixelEngine.GPU, gpuPinned = true, keep = false)[PageClass.PLAIN])
    }
}
