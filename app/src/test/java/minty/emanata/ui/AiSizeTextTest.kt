package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiThresholds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The lines under the AI size slider, for typical handle positions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AiSizeTextTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun lines(up: Int, clean: Int) =
        AiSizeText.lines(context, AiThresholds(up, clean), Color.BLUE, Color.MAGENTA).toString()

    @Test
    fun defaults() {
        assertEquals(
            "Upscale above 100%\nClean up above 50% (artifact removal and descreen)",
            lines(100, 50)
        )
    }

    @Test
    fun upscaleAtTheFloorAndCleanupAlways() {
        assertEquals(
            "Upscale above 50%\nClean up at every size (artifact removal and descreen)",
            lines(50, AiThresholds.ALWAYS)
        )
    }

    @Test
    fun crossedHandles() {
        assertEquals(
            "Upscale above 60%\nClean up above 150% (artifact removal and descreen)",
            lines(60, 150)
        )
    }

    @Test
    fun theEnds() {
        assertEquals(
            "Upscale above 200%\nClean up above 25% (artifact removal and descreen)",
            lines(200, 25)
        )
    }

    @Test
    fun eachHandlesLineInItsColor() {
        val text = AiSizeText.lines(context, AiThresholds(), Color.BLUE, Color.MAGENTA) as Spanned
        val spans = text.getSpans(0, text.length, ForegroundColorSpan::class.java).sortedBy { text.getSpanStart(it) }
        assertEquals(listOf(Color.BLUE, Color.MAGENTA), spans.map { it.foregroundColor })
        assertEquals(AiSizeText.upscale(context, AiThresholds()), text.subSequence(text.getSpanStart(spans[0]), text.getSpanEnd(spans[0])).toString())
        assertEquals(AiSizeText.cleanup(context, AiThresholds()), text.subSequence(text.getSpanStart(spans[1]), text.getSpanEnd(spans[1])).toString())
    }

    @Test
    fun handleValues() {
        assertEquals("Always", AiSizeText.value(context, AiThresholds.ALWAYS))
        assertEquals("75%", AiSizeText.value(context, 75))
    }

    @Test
    fun changedNamesOnlyTheHandlesOffTheirDefaults() {
        assertNull(AiSizeText.changed(context, AiThresholds()))
        assertEquals("Skip small pages: Upscale above 60%", AiSizeText.changed(context, AiThresholds(60, 50)))
        assertEquals("Skip small pages: Clean up at every size (artifact removal and descreen)", AiSizeText.changed(context, AiThresholds(100, AiThresholds.ALWAYS)))
        assertEquals(
            "Skip small pages: Upscale above 200% · Clean up above 25% (artifact removal and descreen)",
            AiSizeText.changed(context, AiThresholds(200, 25))
        )
    }
}
