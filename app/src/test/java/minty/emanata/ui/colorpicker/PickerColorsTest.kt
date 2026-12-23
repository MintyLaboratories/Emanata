package minty.emanata.ui.colorpicker

import minty.emanata.ui.colorpicker.PickerColors.HexEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hex text, OKLCh and contrast for the color picker. */
class PickerColorsTest {
    @Test
    fun hexReadsSixOrThreeDigitsWithOrWithoutHash() {
        val c = PickerColors.pack(0x4F, 0x46, 0xE5)
        assertEquals(c, PickerColors.parseHex("#4F46E5"))
        assertEquals(c, PickerColors.parseHex("4f46e5"))
        assertEquals(c, PickerColors.parseHex("  #4f46E5 "))
        assertEquals(PickerColors.pack(0xFF, 0x00, 0xAA), PickerColors.parseHex("#F0A"))
        assertEquals(PickerColors.pack(0xFF, 0x00, 0xAA), PickerColors.parseHex("f0a"))
        assertEquals("#4F46E5", PickerColors.hex(c))
        assertEquals("#000000", PickerColors.hex(PickerColors.pack(0, 0, 0)))
    }

    @Test
    fun hexRefusesAnythingElse() {
        for (bad in listOf("", "#", "#12", "#1234", "#12345", "#1234567", "#4F46E5FF", "##4F46E5", "#4G46E5", "4F 46E5", "rgb(1,2,3)", "#-12345", "0x4F46E5")) {
            assertNull(bad, PickerColors.parseHex(bad))
        }
    }

    @Test
    fun typedHexIsJudgedAsItGrows() {
        assertEquals(HexEntry.PARTIAL, PickerColors.hexEntry(""))
        assertEquals(HexEntry.PARTIAL, PickerColors.hexEntry("#"))
        assertEquals(HexEntry.PARTIAL, PickerColors.hexEntry("#4F"))
        assertEquals(HexEntry.SHORT, PickerColors.hexEntry("#4F4"))
        assertEquals(HexEntry.PARTIAL, PickerColors.hexEntry("#4F46"))
        assertEquals(HexEntry.PARTIAL, PickerColors.hexEntry("4F46E"))
        assertEquals(HexEntry.FULL, PickerColors.hexEntry("#4F46E5"))
        assertEquals(HexEntry.FULL, PickerColors.hexEntry(" 4f46e5 "))
        assertEquals(HexEntry.INVALID, PickerColors.hexEntry("#4F46E5F"))
        assertEquals(HexEntry.INVALID, PickerColors.hexEntry("#4G"))
        assertEquals(HexEntry.INVALID, PickerColors.hexEntry("##4"))
        assertEquals(HexEntry.INVALID, PickerColors.hexEntry("4#"))
    }

    @Test
    fun colorsAreAlwaysOpaque() {
        assertEquals(PickerColors.pack(0x12, 0x34, 0x56), PickerColors.opaque(0x00123456))
        assertEquals(255, PickerColors.parseHex("#123456")!! ushr 24)
        assertEquals(PickerColors.pack(255, 0, 0), PickerColors.pack(300, -5, 0))
    }

    @Test
    fun oklchRoundTripsAndStaysInGamut() {
        for (c in listOf(PickerColors.pack(0x4F, 0x46, 0xE5), PickerColors.pack(200, 30, 30), PickerColors.pack(10, 160, 90), PickerColors.pack(128, 128, 128))) {
            val (l, ch, h) = PickerColors.toOklch(c).toList()
            assertEquals(c, PickerColors.fromOklch(l, ch, h))
        }
        for (hue in 0 until 360 step 15) {
            for (l in listOf(0.2f, 0.5f, 0.8f)) {
                val max = PickerColors.maxChroma(l, hue.toFloat())
                assertTrue(PickerColors.inGamut(l, max, hue.toFloat()))
                assertTrue(!PickerColors.inGamut(l, max + 0.01f, hue.toFloat()))
            }
        }
        assertEquals(0f, PickerColors.maxChroma(1f, 100f))
    }

    @Test
    fun theCuspIsWhereEachHueHoldsItsMostChroma() {
        for (hue in 0 until 360) {
            // Below 0.2 the gamut's rounding slack lets near-black hold any chroma.
            val most = (20..99).maxOf { PickerColors.maxChroma(it / 100f, hue.toFloat()) }
            val cusp = PickerColors.cuspLightness(hue.toFloat())
            assertEquals("$hue", most, PickerColors.maxChroma(cusp, hue.toFloat()), 1e-6f)
            assertTrue("$hue at $cusp", cusp >= 0.4f)
        }
    }

    @Test
    fun contrastFollowsWcag() {
        val white = PickerColors.pack(255, 255, 255)
        val black = PickerColors.pack(0, 0, 0)
        assertEquals(21.0, PickerColors.contrast(white, black), 1e-9)
        assertEquals(1.0, PickerColors.contrast(white, white), 1e-9)
        // #767676 on white is the classic just-passing gray (4.54:1); #777777 fails (4.48:1).
        assertTrue(PickerColors.contrast(PickerColors.pack(0x76, 0x76, 0x76), white) >= PickerColors.AA_TEXT)
        assertTrue(PickerColors.contrast(PickerColors.pack(0x77, 0x77, 0x77), white) < PickerColors.AA_TEXT)
    }
}
