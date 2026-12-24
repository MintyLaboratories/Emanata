package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenBrightnessTest {

    @Test
    fun autoLeavesTheScreenToTheSystem() {
        assertEquals(ScreenBrightness(auto = true, percent = 50), ScreenBrightness())
        assertNull(ScreenBrightness(auto = true, percent = 20).level)
        assertEquals(ScreenBrightness.levelOf(20), ScreenBrightness(auto = false, percent = 20).level)
    }

    @Test
    fun theScaleRunsFromReadableToFull() {
        val levels = (ScreenBrightness.MIN..ScreenBrightness.MAX).map(ScreenBrightness::levelOf)
        assertTrue("${levels.first()}", levels.first() >= ScreenBrightness.DARKEST && levels.first() < ScreenBrightness.DARKEST + 0.0001f)
        assertEquals(1f, levels.last(), 0.0001f)
        assertTrue(levels.zipWithNext().all { (a, b) -> a < b })
        // Out of range, the nearest end: never the 0 that may turn a screen off.
        assertEquals(levels.first(), ScreenBrightness.levelOf(0), 0f)
        assertEquals(levels.last(), ScreenBrightness.levelOf(500), 0f)
    }

    @Test
    fun theDarkestIsAWholeStepWhereAndroidCutsToSteps() {
        // Android 8 to 10 keep the whole part of 255 times the level.
        for (sdk in 26..31) assertEquals(1, (ScreenBrightness.darkestOn(sdk) * 255).toInt())
        for (sdk in 32..36) assertTrue(ScreenBrightness.darkestOn(sdk) > 0 && ScreenBrightness.darkestOn(sdk) < 0.001f)
    }

    /** Values of Android's own curve (hybrid log-gamma): its slider's middle is a twelfth of the full level. */
    @Test
    fun theScaleIsThatOfTheSystemsSlider() {
        assertEquals(1f / 12, ScreenBrightness.levelOf(50), 0.01f)
        assertEquals(87, ScreenBrightness.percentOf(0.5f))
    }

    @Test
    fun everyPercentageComesBackFromItsLevel() {
        val all = (ScreenBrightness.MIN..ScreenBrightness.MAX).toList()
        assertEquals(all, all.map { ScreenBrightness.percentOf(ScreenBrightness.levelOf(it)) })
        assertEquals(ScreenBrightness.MIN, ScreenBrightness.percentOf(0f))
        assertEquals(ScreenBrightness.MAX, ScreenBrightness.percentOf(8f))
    }
}
