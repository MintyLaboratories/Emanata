package minty.emanata.ui

import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.RingOption
import minty.emanata.data.RingOptions
import minty.emanata.data.TabView
import minty.emanata.data.TitleDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class ViewRingTest {

    @Test
    fun byDefaultEveryTabGetsTheCommonFourPlusItsOwnButNoLayout() {
        val common = listOf(RingOption.SMALLER, RingOption.LARGER, RingOption.DETAIL, RingOption.SORT)
        assertEquals(common + RingOption.FOLDERS_FIRST, ViewRing.options(Prefs.TAB_BROWSE))
        assertEquals(common + RingOption.SECTIONS, ViewRing.options(Prefs.TAB_FAVORITES))
        assertEquals(common, ViewRing.options(Prefs.TAB_HISTORY))
        assertEquals(common, ViewRing.options(Prefs.TAB_BOOKMARKS))
    }

    @Test
    fun theRingFollowsTheChosenOptionsInTheirOrder() {
        // Three in History, Browse's and Favorites' own added in their tab.
        val three = RingOptions.DEFAULT.moved(3, 0).with(RingOption.LARGER, false)
        assertEquals(listOf(RingOption.SORT, RingOption.SMALLER, RingOption.DETAIL), ViewRing.options(Prefs.TAB_HISTORY, three))
        assertEquals(listOf(RingOption.SORT, RingOption.SMALLER, RingOption.DETAIL, RingOption.FOLDERS_FIRST), ViewRing.options(Prefs.TAB_BROWSE, three))
        // Six in Browse and in Favorites with Layout and Title display: each tab's own counts there only.
        val six = RingOptions.DEFAULT.with(RingOption.DETAIL, false).with(RingOption.LAYOUT, true).with(RingOption.TITLE_LINES, true)
        assertEquals(7, six.visible.size)
        for (tab in listOf(Prefs.TAB_BROWSE, Prefs.TAB_FAVORITES)) assertEquals(tab, 6, ViewRing.options(tab, six).size)
        // No seventh in a tab, and no fewer than three.
        assertEquals(six, six.with(RingOption.DETAIL, true))
        assertEquals(three, three.with(RingOption.SORT, false))
        assertEquals(
            listOf(RingOption.SMALLER, RingOption.LARGER, RingOption.SORT, RingOption.SECTIONS, RingOption.LAYOUT, RingOption.TITLE_LINES),
            ViewRing.options(Prefs.TAB_FAVORITES, six)
        )
        assertEquals(listOf(RingOption.SMALLER, RingOption.LARGER, RingOption.SORT, RingOption.LAYOUT, RingOption.TITLE_LINES), ViewRing.options(Prefs.TAB_BOOKMARKS, six))
    }

    @Test
    fun theButtonsTapRunsItsActionWhereItApplies() {
        assertEquals(RingOption.SMALLER, ViewRing.tapAction(Prefs.TAB_HISTORY, RingOption.SMALLER))
        assertEquals(RingOption.FOLDERS_FIRST, ViewRing.tapAction(Prefs.TAB_BROWSE, RingOption.FOLDERS_FIRST))
        assertEquals(RingOption.LAYOUT, ViewRing.tapAction(Prefs.TAB_FAVORITES, RingOption.FOLDERS_FIRST))
        assertEquals(RingOption.LAYOUT, ViewRing.tapAction(Prefs.TAB_BROWSE, RingOption.SECTIONS))
    }

    @Test
    fun titleLinesGoRound() {
        assertEquals(TitleDisplay.BOUNCE, ViewRing.nextTitle(TitleDisplay.DOUBLE))
        assertEquals(TitleDisplay.HIDDEN, ViewRing.nextTitle(TitleDisplay.MARQUEE))
    }

    @Test
    fun sharedWordsAreSaidOnce() {
        assertEquals("Dir. LTR" to "RTL", ViewRing.compact("Dir. LTR", "Dir. RTL"))
        assertEquals("4" to "5 columns", ViewRing.compact("4 columns", "5 columns"))
        assertEquals("Grid" to "List", ViewRing.compact("Grid", "List"))
        assertEquals("On" to "On", ViewRing.compact("On", "On"))
        // A word in the middle alone is no shared start or end.
        assertEquals("a b c" to "d b e", ViewRing.compact("a b c", "d b e"))
        // Never down to a sign alone, nor to half of what one adds to the other.
        assertEquals("Name ↑" to "Name ↓", ViewRing.compact("Name ↑", "Name ↓"))
        assertEquals("1 line" to "1 line, middle", ViewRing.compact("1 line", "1 line, middle"))
        assertEquals("Middle, 1 line" to "1 line", ViewRing.compact("Middle, 1 line", "1 line"))
    }

    @Test
    fun formsPairFullestFirstWithSharedWordsSaidOnce() {
        assertEquals(
            listOf(
                RingValue("Reading direction left-to-right first", "right-to-left first"),
                RingValue("Reading direction LTR", "RTL"),
                RingValue("Dir. LTR", "RTL")
            ),
            ringForms(
                listOf("Reading direction left-to-right first", "Reading direction LTR", "Dir. LTR"),
                listOf("Reading direction right-to-left first", "Reading direction RTL", "Dir. RTL")
            )
        )
        // The shorter side's last form repeats.
        assertEquals(listOf(RingValue("Comfortable", "Dense"), RingValue("Comfy", "Dense")), ringForms(listOf("Comfortable", "Comfy"), listOf("Dense")))
        // At the end: the current value alone.
        assertEquals(listOf(RingValue("6 × 4", null), RingValue("6×4", null)), ringForms(listOf("6 × 4", "6×4"), null))
    }

    @Test
    fun gridStepsFromTheColumnsShownAndRowsWhenSet() {
        val auto = TabView(grid = true)
        assertEquals(auto.copy(columns = 4), ViewRing.larger(auto, columns = 5))
        assertEquals(auto.copy(columns = 6), ViewRing.smaller(auto, columns = 5))
        val set = TabView(grid = true, columns = 4, rows = 3)
        assertEquals(set.copy(columns = 3, rows = 2), ViewRing.larger(set, 4))
        assertEquals(set.copy(columns = 5, rows = 4), ViewRing.smaller(set, 4))
    }

    @Test
    fun gridStopsAtItsEnds() {
        assertNull(ViewRing.larger(TabView(grid = true, columns = 1), 1))
        assertNull(ViewRing.smaller(TabView(grid = true), 6))
        assertNull(ViewRing.smaller(TabView(grid = true, columns = 6, rows = 6), 6))
        // One side at its end stops both, keeping the shape.
        assertNull(ViewRing.larger(TabView(grid = true, columns = 1, rows = 3), 1))
        assertNull(ViewRing.smaller(TabView(grid = true, columns = 6, rows = 3), 6))
        assertNull(ViewRing.larger(TabView(grid = true, columns = 3, rows = 1), 3))
        assertEquals(TabView(grid = true, columns = 2, rows = 2), ViewRing.larger(TabView(grid = true, columns = 3, rows = 3), 3))
    }

    @Test
    fun listStepsDensity() {
        val normal = TabView(grid = false, density = ListDensity.NORMAL)
        assertEquals(ListDensity.LARGE, ViewRing.larger(normal, 3)?.density)
        assertEquals(ListDensity.COMPACT, ViewRing.smaller(normal, 3)?.density)
        assertNull(ViewRing.smaller(normal.copy(density = ListDensity.TINY), 3))
        assertNull(ViewRing.larger(normal.copy(density = ListDensity.HUGE), 3))
    }

    @Test
    fun detailGoesRound() {
        assertEquals(DetailDisplay.DENSE, ViewRing.nextDetail(DetailDisplay.COMFORTABLE))
        assertEquals(DetailDisplay.HIDDEN, ViewRing.nextDetail(DetailDisplay.DENSE))
        assertEquals(DetailDisplay.COMFORTABLE, ViewRing.nextDetail(DetailDisplay.HIDDEN))
    }

    // ------------------------------------------------------------------ the ring's shape

    private fun shape(count: Int, left: Boolean = true) = RingShape(count, left, inner = 82f, outer = 164f, edge = 34f, grow = 5f)

    /** The point [radius] from the hub, [degrees] up from the inside, for a ring to the [left] or not. */
    private fun at(degrees: Double, radius: Float, left: Boolean): Pair<Float, Float> {
        val a = degrees * PI / 180
        return ((if (left) -1 else 1) * radius * cos(a)).toFloat() to (-radius * sin(a)).toFloat()
    }

    @Test
    fun sectionsRunFromTheTopTowardTheInside() {
        for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            val s = shape(n, left)
            val centers = (0 until n).map(s::center)
            // The first highest, the last farthest inside; mirrored for the other hand.
            assertEquals(centers.sortedBy { it.second }, centers)
            assertEquals(centers.sortedBy { if (left) -it.first else it.first }, centers)
            for ((x, y) in centers) assertEquals(123f, hypot(x, y), 0.01f)
            // From 34 dp past straight up to 34 dp below the hub's center.
            val all = (0 until n).map(s::box)
            assertEquals(34f, all.maxOf { it.bottom }, 0.01f)
            assertEquals(if (left) 34f else -34f, if (left) all.maxOf { it.right } else all.minOf { it.left }, 0.01f)
            assertEquals(-164f, all.minOf { it.top }, 0.01f)
        }
    }

    @Test
    fun everySectionIsWideEnoughToTap() {
        // Its width at the ring's inner edge, the narrowest, without the gap (dp).
        for ((n, least) in listOf(3 to 50f, 4 to 37f, 5 to 29f, 6 to 24f)) {
            val chord = 2 * 82 * sin(shape(n).span / 2) - 3
            assertTrue("$n: $chord", chord >= least)
        }
    }

    @Test
    fun aDirectionPicksItsSectionAtAnyDistance() {
        for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            val s = shape(n, left)
            for (i in 0 until n) for (radius in listOf(29f, 123f, 5000f)) {
                val (x, y) = s.point(s.angle(i), radius)
                assertEquals("$n $left", i, s.nearest(x, y))
                // To just within both borders, and no farther.
                for (way in listOf(-1, 1)) {
                    val (bx, by) = s.point(s.angle(i) + way * (s.span / 2 - 0.001), radius)
                    assertEquals("$n $left $i", i, s.nearest(bx, by))
                    val (ox, oy) = s.point(s.angle(i) + way * (s.span / 2 + 0.001), radius)
                    assertEquals("$n $left $i", (i - way).coerceIn(0, n - 1), s.nearest(ox, oy))
                }
            }
            // Away from the ring, the nearer end: straight down the last, straight out the first.
            assertEquals(n - 1, s.nearest(0f, 100f))
            assertEquals(0, s.nearest(if (left) 100f else -100f, -1f))
        }
    }

    @Test
    fun aSmallSlipOverABorderKeepsTheSection() {
        for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            val s = shape(n, left)
            for (i in 0 until n - 1) {
                val border = s.angle(i) - s.span / 2
                val slip = s.point(border - Math.toRadians(1.5), 123f)
                assertEquals(i, s.nearest(slip.first, slip.second, held = i))
                assertEquals(i, s.at(slip.first, slip.second, held = i))
                // Without the finger there before, or farther on, the next one.
                assertEquals(i + 1, s.nearest(slip.first, slip.second))
                assertEquals(i + 1, s.at(slip.first, slip.second))
                val past = s.point(border - Math.toRadians(2.5), 123f)
                assertEquals(i + 1, s.nearest(past.first, past.second, held = i))
                assertEquals(i + 1, s.at(past.first, past.second, held = i))
            }
        }
    }

    @Test
    fun aTouchCountsOnTheRingOnly() {
        for (left in listOf(true, false)) {
            val s = shape(5, left)
            fun hit(degrees: Double, radius: Float) = at(degrees, radius, left).let { (x, y) -> s.at(x, y) }
            assertEquals(2, hit(45.0, 123f))
            assertEquals(2, hit(45.0, 83f))
            // The lit section's longer end counts too.
            assertEquals(2, hit(45.0, 168f))
            assertEquals(-1, hit(45.0, 170f))
            assertEquals(-1, hit(45.0, 80f))
            // A little past straight up and straight inside, then no more.
            assertEquals(0, hit(95.0, 123f))
            assertEquals(-1, hit(105.0, 123f))
            assertEquals(4, hit(-5.0, 123f))
            assertEquals(-1, hit(-15.0, 123f))
            assertEquals(-1, hit(180.0, 123f))
        }
    }

    // ------------------------------------------------------------------ the hint's place

    /** A window, the hub in its corner as the floating button is, and the room around it (dp). */
    private fun room(width: Float, height: Float, left: Boolean, top: Float = 24f, raised: Float = 0f): RingBox {
        val cx = if (left) width - 44 else 44f
        val cy = height - 68 - raised
        return RingBox(8 - cx, top + 8 - cy, width - 8 - cx, height - 32 - cy)
    }

    /** Words of a few long lines: as wide as [chars] letters on one line, or wrapped. */
    private fun words(chars: Int) = { size: Float, max: Float, words: RingWords ->
        val wide = chars * size * 0.5f
        val lines = kotlin.math.ceil(wide / max).toInt()
        when {
            words == RingWords.CUT -> minOf(wide, max) to size * 1.18f * (0.85f + minOf(lines, 2))
            lines > words.value -> null
            else -> minOf(wide, max) to size * 1.18f * (0.85f + lines)
        }
    }

    private fun plan(count: Int, left: Boolean, room: RingBox, scale: Float = 1f, chars: Int = 24, most: Float = 1f) =
        RingPlan.of(count, left, room, 1f, 16f * scale, 16f, most, words(chars))

    /** The hint, at every height, lies inside the window and clear of the ring, lit sections included. */
    private fun assertClear(what: String, plan: RingPlan, room: RingBox) {
        val hint = plan.hint.box
        assertTrue("$what: $hint in $room", hint.within(room))
        assertTrue("$what: 56 dp or more", hint.height >= 56f)
        val s = plan.shape
        assertTrue("$what: hint ${hint.distance(0f, 0f)} from the hub, ring ${s.outer + s.grow}", hint.distance(0f, 0f) > s.outer + s.grow)
        for (i in 0 until s.count) assertTrue("$what: section $i ${s.box(i)}", s.box(i).within(room.copy(left = room.left - 8, right = room.right + 8, bottom = room.bottom + 8)))
        assertTrue("$what: ring under the top", -s.outer - s.grow >= room.top)
        for (h in listOf(56f, hint.height)) assertTrue(what, plan.hint.shown(h).within(hint))
    }

    @Test
    fun theHintStandsAboveTheRingAtTheHandsEdgeAtEveryWidth() {
        for (width in listOf(320f, 360f, 384f, 412f, 600f, 924f, 1480f)) for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) for (scale in listOf(1f, 1.3f, 2f)) {
            val what = "$width dp, $n, ${if (left) "right" else "left"}-handed, $scale"
            val room = room(width, 640f, left)
            val plan = plan(n, left, room, scale)
            assertClear(what, plan, room)
            assertTrue(what, plan.hint.above)
            assertEquals(what, 164f, plan.shape.outer, 0f)
            // 14 dp over the ring, at the edge the hand is at, whatever the section.
            assertEquals(what, -178f, plan.hint.box.bottom, 0.01f)
            if (left) assertEquals(what, room.right, plan.hint.box.right, 0.01f) else assertEquals(what, room.left, plan.hint.box.left, 0.01f)
        }
    }

    @Test
    fun theRingGrowsWithTheWindowsSmallerSide() {
        for ((side, most) in listOf(320f to 1f, 411f to 1f, 600f to 1f, 720f to 1.2f, 900f to 1.5f, 910f to 1.5f, 1480f to 1.5f)) {
            assertEquals("$side dp", most, RingPlan.most(side), 0.001f)
        }
        // A larger ring starts half as much farther out, a smaller one in proportion.
        for ((share, inner) in listOf(0.5f to 41f, 1f to 82f, 1.2f to 90.2f, 1.5f to 102.5f)) assertEquals("$share", inner, RingPlan.inner(share), 0.01f)
    }

    /** Upright, on its side, split, and a smaller tablet's: windows with room for a larger ring. */
    private val roomy = listOf(910f to 1480f, 1480f to 910f, 740f to 910f, 800f to 1280f, 1280f to 800f)

    @Test
    fun aRoomyWindowsRingIsLargerAndKeepsTheHintAboveIt() {
        for ((width, height) in roomy) for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) for (scale in listOf(1f, 1.3f, 2f)) {
            val what = "$width x $height, $n, ${if (left) "right" else "left"}-handed, $scale"
            val room = room(width, height, left)
            val most = RingPlan.most(minOf(width, height))
            val plan = plan(n, left, room, scale, chars = 40, most = most)
            assertClear(what, plan, room)
            val s = plan.shape
            assertEquals(what, most, s.scale, 0.001f)
            assertEquals(what, 164f * most, s.outer, 0.01f)
            assertEquals(what, 5f * most, s.grow, 0.01f)
            assertTrue(what, plan.hint.above)
            assertEquals(what, 16f * scale, plan.text, 0f)
            assertEquals(what, -178f * most, plan.hint.box.bottom, 0.01f)
            if (left) assertEquals(what, room.right, plan.hint.box.right, 0.01f) else assertEquals(what, room.left, plan.hint.box.left, 0.01f)
            // Each section is wider than at the usual size, where it is narrowest too.
            val narrowest = { r: RingShape -> 2 * r.inner * sin(r.span / 2) }
            assertTrue(what, narrowest(s) > narrowest(shape(n)))
        }
    }

    @Test
    fun aRaisedButtonsRingGrowsOnlyAsFarAsTheHintLeavesRoom() {
        for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            val outer = listOf(0f, 480f, 520f, 540f, 560f).map { raised ->
                val room = room(910f, 910f, left, raised = raised)
                val plan = plan(n, left, room, most = 1.5f)
                assertClear("$raised, $n, $left", plan, room)
                assertTrue("$raised, $n, $left", plan.shape.outer in 164f..246f)
                plan.shape.outer
            }
            assertEquals(246f, outer.first(), 0.01f)
            assertEquals(outer.sortedDescending(), outer)
            assertTrue("$outer", outer.last() < 246f)
        }
    }

    @Test
    fun aLowWindowPutsTheHintBesideTheRing() {
        for (width in listOf(640f, 800f)) for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) for (scale in listOf(1f, 1.3f, 2f)) {
            val what = "$width x 360 dp, $n, $left, $scale"
            val room = room(width, 360f, left)
            val plan = plan(n, left, room, scale, chars = 40)
            assertClear(what, plan, room)
            assertEquals(what, 164f, plan.shape.outer, 0f)
            if (!plan.hint.above) assertEquals(what, -164f, plan.hint.box.top, 0.01f)
        }
        assertFalse(plan(5, true, room(640f, 360f, true), 2f, chars = 40).hint.above)
    }

    @Test
    fun aWindowTooSmallForBothShrinksTheRing() {
        for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            // Half a phone's screen on its side, and the smallest window the system makes, its button raised or not.
            for ((width, height) in listOf(360f to 260f, 320f to 280f)) {
                val room = room(width, height, left, top = 0f)
                val plan = plan(n, left, room, chars = 14)
                assertClear("$width x $height, $n, $left", plan, room)
                assertTrue(plan.shape.outer < 164f)
            }
        }
        // Where nothing fits, everything still has a place in the window.
        val tiny = room(180f, 180f, left = true)
        val plan = plan(6, true, tiny, chars = 60)
        assertEquals(82f, plan.shape.outer, 0.01f)
        assertTrue(plan.hint.box.width <= tiny.width)
        assertTrue(plan.hint.box.top >= tiny.top)
    }

    @Test
    fun longWordsShrinkBeforeTheyWrapFurther() {
        val room = room(360f, 640f, left = true)
        assertEquals(32f, plan(6, true, room, scale = 2f, chars = 20).text, 0f)
        val shrunk = plan(6, true, room, scale = 2f, chars = 44)
        assertTrue("${shrunk.text}", shrunk.text < 32f && shrunk.text > 16f)
        // Too long for two lines at any size: on three, as large as those let it.
        val wrapped = plan(6, true, room, scale = 2f, chars = 80)
        assertEquals(19.2f, wrapped.text, 0.01f)
        assertTrue(wrapped.hint.box.height > 3 * wrapped.text)
        assertEquals(listOf(20f, 19f, 18f, 17f, 16f), RingPlan.sizes(20f, 16f))
        // Text the user made smaller is not made larger.
        assertEquals(listOf(14f), RingPlan.sizes(14f, 14f))
    }

    @Test
    fun theHintIsNeverUnderTheFingerExceptAtTheScreensTop() {
        for ((width, height) in listOf(320f to 640f, 384f to 720f, 924f to 1480f, 640f to 360f, 800f to 360f) + roomy) for (left in listOf(true, false)) for (n in RingOptions.MIN..RingOptions.MAX) {
            val room = room(width, height, left)
            val plan = plan(n, left, room, scale = if (height == 360f) 2f else 1f, chars = 40, most = RingPlan.most(minOf(width, height)))
            val hint = plan.hint
            for (tall in listOf(56f, hint.box.height).distinct()) {
                // On every icon, the hint is in its own place.
                for (i in 0 until n) {
                    val (x, y) = plan.shape.center(i)
                    assertEquals(0f, hint.up(x, y, tall), 0.01f)
                    assertEquals(0f, hint.aside(x, y, tall), 0.01f)
                    assertTrue("$i", hint.shown(tall).distance(x, y) >= RingPlan.CLEAR_DP - 0.01f)
                }
                var x = room.left
                while (x <= room.right) {
                    var y = room.top
                    while (y <= room.bottom) {
                        val dx = hint.aside(x, y, tall)
                        val dy = hint.up(x, y, tall)
                        val b = hint.shown(tall).let { RingBox(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy) }
                        assertTrue("$b in $room", b.within(room))
                        val ends = if (hint.above) b.top <= room.top + 0.01f else if (left) b.left <= room.left + 0.01f else b.right >= room.right - 0.01f
                        assertTrue("$width x $height, $n, $left: finger $x, $y, hint $b", ends || b.distance(x, y) >= RingPlan.CLEAR_DP - 0.01f)
                        y += 7
                    }
                    x += 7
                }
            }
        }
    }

    // ------------------------------------------------------------------ the finger that opened it

    private fun gesture(left: Boolean = true, x0: Float = 0f) = RingGesture(shape(5, left), hub = 28f, slop = 8f, x0 = x0, y0 = 0f)

    @Test
    fun aFingerThatStaysOnTheHubOrWithinTheSlopIsATap() {
        val g = gesture()
        assertFalse(g.move(20f, 0f))
        assertFalse(g.move(-27f, 0f))
        assertFalse(g.dragging)
        // Pressed at the hub's edge: a few pixels out is still within the slop.
        val edge = gesture(x0 = -26f)
        assertFalse(edge.move(-31f, 0f))
        assertFalse(edge.dragging)
        assertEquals(-1, edge.picked)
    }

    @Test
    fun draggingPicksByAngleAndBackOnTheHubPicksNone() {
        val g = gesture()
        assertTrue(g.move(0f, -100f))
        assertTrue(g.dragging)
        assertEquals(0, g.picked)
        // The same section again changes nothing.
        assertFalse(g.move(3f, -300f))
        assertTrue(g.move(-100f, -100f))
        assertEquals(2, g.picked)
        assertTrue(g.move(-5000f, 10f))
        assertEquals(4, g.picked)
        assertTrue(g.move(5f, 5f))
        assertEquals(-1, g.picked)
        // Dragging stays dragging back on the hub.
        assertTrue(g.dragging)
    }

    @Test
    fun aFingerWaveringOnABorderChangesNothing() {
        for (left in listOf(true, false)) {
            val s = shape(5, left)
            val g = gesture(left)
            val border = s.angle(1) - s.span / 2
            fun move(degrees: Double) = s.point(border + Math.toRadians(degrees), 60f).let { (x, y) -> g.move(x, y) }
            assertTrue(move(5.0))
            assertEquals(1, g.picked)
            for (d in listOf(-1.0, 1.0, -1.5, 0.5, -1.9)) assertFalse("$d", move(d))
            assertTrue(move(-3.0))
            assertEquals(2, g.picked)
            for (d in listOf(1.0, -1.0, 1.5)) assertFalse("$d", move(d))
            assertTrue(move(3.0))
            assertEquals(1, g.picked)
        }
    }
}
