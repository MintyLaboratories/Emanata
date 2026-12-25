package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiNote
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.PageClass
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Page info's AI lines: the size a page was read at and why, the models not needed there, and why it shows without AI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageInfoTextTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun ai(note: AiNote) = PageInfoText.ai(context, note)

    private fun model(id: String) = ModelCatalog.byId(id)!!

    @Test
    fun readAsItFitsWithAnUpscalerNotNeeded() {
        assertEquals(
            "Shown at 93% of its size without zoom\nNot needed at this size: waifu2x 2×, waifu2x art, auto",
            ai(AiNote(92.6, false, PageClass.US, listOf(model("waifu2x-upconv7-2x"), ModelCatalog.VGG7_AUTO), Fallback.UNNEEDED))
        )
    }

    @Test
    fun readAtItsPrintedSize() {
        assertEquals("Shown at 166% of its size when zoomed to the printed size of a US comic", ai(AiNote(165.9, true, PageClass.US, emptyList(), null)))
        assertEquals("Shown at 250% of its size when zoomed to the printed size of a web comic", ai(AiNote(250.0, true, PageClass.WEB, emptyList(), null)))
        assertEquals("Shown at 127% of its size when zoomed to the printed size of a manga", ai(AiNote(126.7, true, PageClass.MANGA, emptyList(), null)))
        assertEquals(
            "Shown at 177% of its size when zoomed to the printed size of a Franco-Belgian album",
            ai(AiNote(176.5, true, PageClass.FRANCO_BELGIAN, emptyList(), null))
        )
    }

    @Test
    fun aModelOverTheOutputCapSaysSo() {
        assertEquals(
            "Shown at 110% of its size without zoom\nShown unprocessed: too large (results stop at 32 MP)",
            ai(AiNote(110.0, false, null, emptyList(), Fallback.TOO_LARGE))
        )
    }

    @Test
    fun modelsRunAtTwoXOrLeftOutToStayUnderTheCapSaySo() {
        assertEquals(
            "Shown at 120% of its size without zoom\nRun at 2×, as results stop at 32 MP: OpenComic 4×\n" +
                "Not upscaled, as results stop at 32 MP and the fallback upscaler is None: LSDIR 4×",
            ai(AiNote(120.0, false, null, emptyList(), null, half = listOf(model("opencomic-ai-upscale-4x-compact-v2")), skipped = listOf(model("4x-lsdir-compact-c3"))))
        )
    }

    @Test
    fun aFallbackRunInItsPlaceOrAShrunkOutputSaysSo() {
        assertEquals(
            "Real-ESRGAN 2× run in its place, as results stop at 32 MP: LSDIR 4×\nResults reduced to 32 MP as they were made: Real-ESRGAN 2×",
            ai(AiNote(null, false, null, emptyList(), null, fallback = listOf(model("4x-lsdir-compact-c3")), fallbackModel = model("realesr-animevideov3-x2"), shrunk = listOf(model("realesr-animevideov3-x2"))))
        )
    }

    @Test
    fun aFilterThatFailedOnAPageTheOthersProcessedIsNamed() {
        val failed = listOf(BuiltInModels.QUICK_DESCREEN)
        assertEquals("Processed\nFailed on this page: Emanata Quick Descreen", ai(AiNote(null, false, null, emptyList(), null, failed = failed)))
        assertEquals(
            "Shown at 200% of its size without zoom\nFailed on this page: Emanata Quick Descreen",
            ai(AiNote(200.0, false, null, emptyList(), null, failed = failed))
        )
    }

    @Test
    fun withNothingKnownItSaysProcessed() {
        assertEquals("Processed", ai(AiNote(null, false, null, emptyList(), null)))
        assertEquals("Shown unprocessed: a model wouldn't open", ai(AiNote(null, false, null, emptyList(), Fallback.UNOPENED)))
    }
}
