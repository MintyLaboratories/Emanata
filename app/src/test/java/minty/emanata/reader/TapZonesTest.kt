package minty.emanata.reader

import minty.emanata.reader.TapZones.Action.MENU
import minty.emanata.reader.TapZones.Action.NEXT
import minty.emanata.reader.TapZones.Action.PREVIOUS
import org.junit.Assert.assertEquals
import org.junit.Test

class TapZonesTest {

    /** Actions for taps near the left end, in the middle and near the right end (or top and bottom). */
    private fun along(zones: TapZones, rtl: Boolean = false, mirror: Boolean = true): List<TapZones.Action> {
        val vertical = zones == TapZones.TOP_BOTTOM || zones == TapZones.BOTTOM_TOP
        return listOf(0.1f, 0.5f, 0.9f).map { f ->
            if (vertical) zones.action(0.5f, f, rtl, mirror) else zones.action(f, 0.5f, rtl, mirror)
        }
    }

    @Test
    fun eachLayoutTurnsFromItsEnds() {
        assertEquals(listOf(PREVIOUS, MENU, NEXT), along(TapZones.LEFT_RIGHT))
        assertEquals(listOf(NEXT, MENU, PREVIOUS), along(TapZones.RIGHT_LEFT))
        assertEquals(listOf(PREVIOUS, MENU, NEXT), along(TapZones.TOP_BOTTOM))
        assertEquals(listOf(NEXT, MENU, PREVIOUS), along(TapZones.BOTTOM_TOP))
    }

    @Test
    fun disabledOnlyTogglesTheMenu() {
        for (x in listOf(0f, 0.2f, 0.5f, 0.8f, 1f)) for (y in listOf(0f, 0.5f, 1f)) {
            assertEquals(MENU, TapZones.DISABLED.action(x, y, rtl = false, mirror = true))
        }
    }

    @Test
    fun zonesAreFifteenPercentWideByDefault() {
        val z = TapZones.LEFT_RIGHT
        assertEquals(PREVIOUS, z.action(0.149f, 0.5f, false, true))
        assertEquals(MENU, z.action(0.151f, 0.5f, false, true))
        assertEquals(MENU, z.action(0.849f, 0.5f, false, true))
        assertEquals(NEXT, z.action(0.851f, 0.5f, false, true))
        // Only the zone axis counts.
        assertEquals(PREVIOUS, z.action(0.1f, 0.01f, false, true))
        assertEquals(MENU, TapZones.TOP_BOTTOM.action(0.01f, 0.5f, false, true))
    }

    /** A tap at [along] the zone axis, across it in the middle. */
    private fun TapZones.at(along: Float, width: Int, rtl: Boolean, mirror: Boolean): TapZones.Action {
        val vertical = this == TapZones.TOP_BOTTOM || this == TapZones.BOTTOM_TOP
        return if (vertical) action(0.5f, along, rtl, mirror, width) else action(along, 0.5f, rtl, mirror, width)
    }

    @Test
    fun eachZoneEndsAtItsWidthAt5_15And33PercentInEveryLayoutAndDirection() {
        val e = 0.002f
        for (width in listOf(5, 15, 33)) for (zones in TapZones.entries - TapZones.DISABLED) for (rtl in listOf(false, true)) for (mirror in listOf(false, true)) {
            val w = width / 100f
            val first = zones.at(0f, width, rtl, mirror)
            val last = zones.at(1f, width, rtl, mirror)
            val case = "$zones at $width %, rtl $rtl, mirror $mirror"
            assertEquals(case, setOf(PREVIOUS, NEXT), setOf(first, last))
            assertEquals(case, first, zones.at(w - e, width, rtl, mirror))
            assertEquals(case, MENU, zones.at(w + e, width, rtl, mirror))
            assertEquals(case, MENU, zones.at(0.5f, width, rtl, mirror))
            assertEquals(case, MENU, zones.at(1f - w - e, width, rtl, mirror))
            assertEquals(case, last, zones.at(1f - w + e, width, rtl, mirror))
        }
    }

    @Test
    fun theWidthKeepsEachLayoutsDirections() {
        for (width in listOf(5, 15, 33)) {
            val ends = listOf(0.01f, 0.5f, 0.99f)
            fun of(zones: TapZones, rtl: Boolean = false, mirror: Boolean = true) = ends.map { zones.at(it, width, rtl, mirror) }
            assertEquals(listOf(PREVIOUS, MENU, NEXT), of(TapZones.LEFT_RIGHT))
            assertEquals(listOf(NEXT, MENU, PREVIOUS), of(TapZones.RIGHT_LEFT))
            assertEquals(listOf(PREVIOUS, MENU, NEXT), of(TapZones.TOP_BOTTOM))
            assertEquals(listOf(NEXT, MENU, PREVIOUS), of(TapZones.BOTTOM_TOP))
            assertEquals(listOf(NEXT, MENU, PREVIOUS), of(TapZones.LEFT_RIGHT, rtl = true))
            assertEquals(listOf(PREVIOUS, MENU, NEXT), of(TapZones.RIGHT_LEFT, rtl = true))
            assertEquals(listOf(PREVIOUS, MENU, NEXT), of(TapZones.LEFT_RIGHT, rtl = true, mirror = false))
            assertEquals(listOf(PREVIOUS, MENU, NEXT), of(TapZones.TOP_BOTTOM, rtl = true))
            assertEquals(listOf(NEXT, MENU, PREVIOUS), of(TapZones.BOTTOM_TOP, rtl = true))
        }
    }

    @Test
    fun offTurnsNothingAtAnyWidth() {
        for (width in listOf(5, 15, 33)) for (along in listOf(0f, 0.01f, 0.5f, 0.99f, 1f)) {
            assertEquals(MENU, TapZones.DISABLED.action(along, along, rtl = false, mirror = true, widthPercent = width))
        }
    }

    @Test
    fun widthsOutsideTheRangeClampToIt() {
        assertEquals(5, TapZones.clampWidth(0))
        assertEquals(5, TapZones.clampWidth(-20))
        assertEquals(33, TapZones.clampWidth(34))
        assertEquals(33, TapZones.clampWidth(100))
        assertEquals(15, TapZones.clampWidth(15))
        assertEquals(0.05f, TapZones.widthOf(1), 0f)
        assertEquals(0.33f, TapZones.widthOf(50), 0f)
        val z = TapZones.LEFT_RIGHT
        // 1 % reads as 5 %, 50 % as 33 %.
        assertEquals(PREVIOUS, z.action(0.04f, 0.5f, false, true, widthPercent = 1))
        assertEquals(MENU, z.action(0.06f, 0.5f, false, true, widthPercent = 1))
        assertEquals(MENU, z.action(0.4f, 0.5f, false, true, widthPercent = 50))
        assertEquals(PREVIOUS, z.action(0.32f, 0.5f, false, true, widthPercent = 50))
    }

    @Test
    fun rightToLeftMirrorsLeftAndRightZones() {
        assertEquals(listOf(NEXT, MENU, PREVIOUS), along(TapZones.LEFT_RIGHT, rtl = true))
        assertEquals(listOf(PREVIOUS, MENU, NEXT), along(TapZones.RIGHT_LEFT, rtl = true))
    }

    @Test
    fun mirroringCanBeTurnedOff() {
        assertEquals(listOf(PREVIOUS, MENU, NEXT), along(TapZones.LEFT_RIGHT, rtl = true, mirror = false))
        assertEquals(listOf(NEXT, MENU, PREVIOUS), along(TapZones.RIGHT_LEFT, rtl = true, mirror = false))
    }

    @Test
    fun topAndBottomNeverMirror() {
        assertEquals(listOf(PREVIOUS, MENU, NEXT), along(TapZones.TOP_BOTTOM, rtl = true))
        assertEquals(listOf(NEXT, MENU, PREVIOUS), along(TapZones.BOTTOM_TOP, rtl = true))
    }

    @Test
    fun storedValuesRoundTripAndUnknownOnesFallBack() {
        for (z in TapZones.entries) assertEquals(z, TapZones.of(z.value))
        assertEquals(TapZones.LEFT_RIGHT, TapZones.of(null))
        assertEquals(TapZones.LEFT_RIGHT, TapZones.of("diagonal"))
    }

    @Test
    fun topToBottomTakesTopAndBottomInPlaceOfTheDefault() {
        assertEquals(TapZones.TOP_BOTTOM, TapZones.forBook(null, topToBottom = true))
        assertEquals(TapZones.TOP_BOTTOM, TapZones.forBook("bogus", topToBottom = true))
        assertEquals(TapZones.TOP_BOTTOM, TapZones.forBook("left_right", topToBottom = true))
        assertEquals(TapZones.LEFT_RIGHT, TapZones.forBook(null, topToBottom = false))
        assertEquals(TapZones.LEFT_RIGHT, TapZones.forBook("left_right", topToBottom = false))
        // Other zones stay as set.
        assertEquals(TapZones.RIGHT_LEFT, TapZones.forBook("right_left", topToBottom = true))
        assertEquals(TapZones.DISABLED, TapZones.forBook("disabled", topToBottom = true))
        assertEquals(TapZones.BOTTOM_TOP, TapZones.forBook("bottom_top", topToBottom = true))
    }
}
