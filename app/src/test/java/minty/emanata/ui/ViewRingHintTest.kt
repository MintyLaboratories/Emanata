package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Typeface
import android.os.Environment
import android.os.Looper
import android.os.SystemClock
import android.text.Spanned
import android.text.StaticLayout
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.core.graphics.Insets
import androidx.core.view.descendants
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import com.google.android.material.floatingactionbutton.FloatingActionButton
import minty.emanata.R
import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.RingOption
import minty.emanata.data.RingOptions
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TitleDisplay
import minty.emanata.theme.UiFont
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.time.Duration
import kotlin.math.roundToInt

/**
 * The view ring's hint, set with real text: every option's longest value and what a tap makes
 * it show whole, in one place and width, clear of the ring and (stood-in) system bars, at font
 * scales 1.0, 1.3 and 2.0, on phones, small windows and a tablet, for both hands, and in the
 * pseudo-locales, whose words are as long as a translation's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewRingHintTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        // The wider font.
        prefs.uiFont = UiFont.SYSTEM
        val dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        File(dir, "Book 01.cbz").createNewFile()
        prefs.lastPath = dir.absolutePath
        longest()
    }

    /** The longest values: sort by reading direction, an extra large list, comfortable details, a middle-cut title; six options. */
    private fun longest() {
        prefs.setSort(Prefs.TAB_BROWSE, prefs.sort(Prefs.TAB_BROWSE).copy(by = SortLevel(SortKey.DIRECTION)))
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        prefs.setDensity(Prefs.TAB_BROWSE, ListDensity.EXTRA_LARGE)
        prefs.setDetail(Prefs.TAB_BROWSE, DetailDisplay.COMFORTABLE)
        prefs.titleDisplay = TitleDisplay.SINGLE
        prefs.ringOptions = RingOptions.DEFAULT.with(RingOption.SECTIONS, false).with(RingOption.TITLE_LINES, true).moved(3, 0)
    }

    private fun idle(ms: Long = 300) = repeat(3) {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun box(v: View): RingBox {
        val at = IntArray(2).also { v.getLocationInWindow(it) }
        return RingBox(at[0].toFloat(), at[1].toFloat(), (at[0] + v.width).toFloat(), (at[1] + v.height).toFloat())
    }

    /** A status bar and, on an upright screen, none beside it; on its side, cutouts there. */
    private fun bars(list: ListActivity): Insets = (list.resources.displayMetrics.density).let { d ->
        val side = if (list.resources.configuration.run { screenWidthDp > screenHeightDp }) (24 * d).toInt() else 0
        Insets.of(side, (24 * d).toInt(), side, 0)
    }

    private fun open(qualifiers: String, scale: Float, left: Boolean = false): ListActivity {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(scale)
        prefs.leftHanded = left
        val list = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        idle()
        list.viewRing.barInsets = { bars(list) }
        assertTrue(list.findViewById<FloatingActionButton>(R.id.fab).performLongClick())
        idle()
        return list
    }

    private fun ListActivity.finger(action: Int, option: RingOption) {
        val ring = viewRing.ring()!!
        val (x, y) = viewRing.plan()!!.shape.center(viewRing.section(option))
        val t = SystemClock.uptimeMillis()
        MotionEvent.obtain(t, t, action, ring.width / 2f + x, ring.height / 2f + y, 0).let {
            assertTrue(ring.dispatchTouchEvent(it))
            it.recycle()
        }
    }

    /** The hint shown is whole, its value on at most [lines], and lies in its place within the window. */
    private fun assertWhole(what: String, list: ListActivity, lines: Int) {
        val hint = list.viewRing.hint()!!
        val plan = list.viewRing.plan()!!
        val words = hint.shown
        assertTrue("$what shows", words != null)
        val layouts = listOf<StaticLayout>(words!!.name, words.value)
        for (l in layouts) for (line in 0 until l.lineCount) assertEquals("$what: \"${hint.text}\" whole", 0, l.getEllipsisCount(line))
        assertTrue("$what: \"${hint.text}\" on ${words.value.lineCount} lines", words.value.lineCount <= lines)
        val dp = list.resources.displayMetrics.density
        // Set as wide as the hint has room for, to the pixel.
        for (l in layouts) assertEquals("$what: \"${hint.text}\"", (plan.hint.box.width - (RingPlan.HINT_ICON_DP + RingPlan.HINT_END_DP) * dp).roundToInt(), l.width)
        assertTrue("$what: \"${hint.text}\" is ${words.width} wide of ${plan.hint.box.width}", words.width <= plan.hint.box.width - (RingPlan.HINT_ICON_DP + RingPlan.HINT_END_DP) * dp + 1)
        assertTrue("$what: \"${hint.text}\" is ${words.height} high of ${plan.hint.box.height}", words.height + RingPlan.HINT_PAD_DP * dp <= plan.hint.box.height + 1)
        val bars = bars(list)
        val screen = box(list.window.decorView).let { RingBox(it.left + bars.left, it.top + bars.top, it.right - bars.right, it.bottom - bars.bottom) }
        assertTrue("$what: ${box(hint)} on $screen", box(hint).within(screen))
        val hub = box(list.viewRing.hub()!!).let { (it.left + it.right) / 2 to (it.top + it.bottom) / 2 }
        assertTrue("$what: clear of the ring", box(hint).distance(hub.first, hub.second) >= plan.shape.outer + plan.shape.grow)
    }

    /** Opens the ring on a screen of [qualifiers] at [scale], and presses and taps every option through values: every hint shows whole. Returns the value's text size over the one asked for. */
    private fun check(qualifiers: String, scale: Float, left: Boolean, lines: Int = 2): Float {
        longest()
        val what = "$qualifiers at $scale${if (left) ", left-handed" else ""}"
        val list = open(qualifiers, scale, left)
        val place = box(list.viewRing.hint()!!)
        val options = ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)
        assertEquals(what, 6, options.size)
        for (o in options) repeat(if (o == RingOption.TITLE_LINES) 6 else 2) {
            list.finger(MotionEvent.ACTION_DOWN, o)
            assertWhole("$what, $o", list, lines)
            list.finger(MotionEvent.ACTION_UP, o)
            if (list.viewRing.hint()!!.shown != null) assertWhole("$what, $o tapped", list, lines)
        }
        // One place and width for them all.
        assertEquals(what, place, box(list.viewRing.hint()!!))
        val size = list.viewRing.plan()!!.text / list.resources.displayMetrics.density / RingPlan.TEXT_DP
        list.viewRing.close(animate = false)
        return size / scale
    }

    @Test
    fun aPhonesHintsAreWholeAtEveryFontScale() {
        for (width in listOf(360, 411)) for (scale in listOf(1.0f, 1.3f, 2.0f)) for (left in listOf(false, true)) {
            assertEquals("$width at $scale", 1f, check("w${width}dp-h800dp-xxhdpi", scale, left), 0.001f)
        }
    }

    @Test
    fun narrowAndLowWindowsHintsAreWhole() {
        for (left in listOf(false, true)) {
            for (scale in listOf(1.0f, 2.0f)) check("w320dp-h640dp-xxhdpi", scale, left)
            for (scale in listOf(1.0f, 1.3f, 2.0f)) for (width in listOf(640, 800)) check("w${width}dp-h360dp-land-xhdpi", scale, left)
        }
    }

    @Test
    fun aTabletsHintsAreWholeAtEveryFontScale() {
        for (scale in listOf(1.0f, 1.3f, 2.0f)) for (left in listOf(false, true)) {
            assertEquals("at $scale", 1f, check("w924dp-h1480dp-xhdpi", scale, left), 0.001f)
        }
    }

    /** Its icons too; the button and the hint's text keep their size. */
    @Test
    fun theRingIsLargerWhereTheWindowHasTheRoom() {
        for ((window, share) in listOf("w360dp-h800dp-xhdpi" to 1f, "w740dp-h910dp-xhdpi" to 740f / 600, "w910dp-h1480dp-xhdpi" to 1.5f, "w1480dp-h910dp-land-xhdpi" to 1.5f)) {
            for (left in listOf(false, true)) {
                val list = open(window, 1f, left)
                val plan = list.viewRing.plan()!!
                assertEquals(window, 164f * share, plan.shape.outer / 2, 0.1f)
                assertEquals(window, share, plan.shape.scale, 0.001f)
                assertEquals(window, 32f, plan.text, 0f)
                assertEquals(window, list.findViewById<View>(R.id.fab).width, list.viewRing.hub()!!.width)
                list.viewRing.close(animate = false)
            }
        }
    }

    /** Words longer than most translations', and right to left. */
    @Test
    fun thePseudoLocalesHintsAreWhole() {
        for (locale in listOf("en-rXA" to "", "ar-rXB" to "ldrtl-")) for (left in listOf(false, true)) for (scale in listOf(1.0f, 2.0f)) {
            check("${locale.first}-${locale.second}w360dp-h800dp-xxhdpi", scale, left, lines = 3)
            check("${locale.first}-${locale.second}w924dp-h1480dp-xhdpi", scale, left)
        }
    }

    /** The system's display size setting makes densities whose dp are no whole pixels. */
    @Test
    fun hintsAreWholeAtFractionalDensities() {
        for (dpi in listOf(288, 456, 476, 536, 576, 616)) for (scale in listOf(1.0f, 1.3f)) {
            check("en-rXA-w360dp-h800dp-${dpi}dpi", scale, left = false, lines = 3)
            check("en-rXA-w411dp-h800dp-${dpi}dpi", scale, left = true, lines = 3)
        }
    }

    @Test
    fun aFractionalDensityKeepsTheFullestFormThatFits() {
        prefs.ringOptions = RingOptions.DEFAULT
        prefs.setGrid(Prefs.TAB_BROWSE, true)
        prefs.setSort(Prefs.TAB_BROWSE, prefs.sort(Prefs.TAB_BROWSE).copy(by = SortLevel(SortKey.YEAR)))
        // The full words fit one line on the wider screen alone.
        for ((width, value) in listOf(360 to "Year newest→oldest", 411 to "Year newest first→oldest first")) for (dpi in listOf(320, 288, 536, 576)) {
            val list = open("w${width}dp-h800dp-${dpi}dpi", 1.3f)
            list.finger(MotionEvent.ACTION_DOWN, RingOption.SORT)
            assertEquals("$width dp at $dpi dpi", "Sort\n$value", list.viewRing.hint()!!.text)
            list.viewRing.close(animate = false)
        }
    }

    /** Android 14 scales text nonlinearly. */
    @Test
    @Config(sdk = [34])
    fun aPhonesHintsAreWholeAtTwiceTheFontSizeOnAndroid14() {
        // From Android 11 the list asks for all-files access, which reads the first storage volume.
        ShadowEnvironment.addExternalDir("emulated")
        shadowOf(context).grantPermissions(Manifest.permission.MANAGE_EXTERNAL_STORAGE)
        for (left in listOf(false, true)) check("w360dp-h800dp-xxhdpi", 2.0f, left)
    }

    /** Opens the ring with a gray section among its six, and slides a finger over all and back; [each] hears every section come to. */
    private fun slide(qualifiers: String, scale: Float, each: (ListActivity, RingOption) -> Unit) {
        prefs.setDensity(Prefs.TAB_BROWSE, ListDensity.HUGE)
        val list = open(qualifiers, scale)
        val options = ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)
        assertEquals(6, options.size)
        // Pressed beside the first section visited, so that one is come to as well.
        list.finger(MotionEvent.ACTION_DOWN, options[1])
        for (o in options + options.reversed().drop(1)) {
            list.finger(MotionEvent.ACTION_MOVE, o)
            each(list, o)
        }
        list.viewRing.close(animate = false)
    }

    @Test
    fun aFingerSlidingOnFindsEveryHintReady() {
        for ((qualifiers, scale) in listOf("w924dp-h1480dp-xhdpi" to 1f, "w360dp-h800dp-xxhdpi" to 2f)) {
            var laid = -1
            slide(qualifiers, scale) { list, option ->
                val ring = list.viewRing
                if (laid < 0) laid = ring.textsLaid()
                assertTrue("$option", ring.hint()!!.text.startsWith(RingLabels(list).nameOf(option) + "\n"))
                assertEquals("$option: texts laid out", laid, ring.textsLaid())
                val waiting = (sequenceOf(list.window.decorView) + (list.window.decorView as ViewGroup).descendants).filter { it.isShown && it.isLayoutRequested }.toList()
                assertEquals("$option: waiting for a layout", emptyList<View>(), waiting)
            }
        }
    }

    /** Each option's hint under a finger: its words and how it looks. */
    private fun ListActivity.hints(options: List<RingOption>): List<Pair<String, Bitmap>> = options.map { o ->
        finger(MotionEvent.ACTION_DOWN, o)
        val hint = viewRing.hint()!!
        val look = Bitmap.createBitmap(hint.width, hint.height, Bitmap.Config.ARGB_8888).also { hint.draw(Canvas(it)) }
        val text = hint.text
        finger(MotionEvent.ACTION_CANCEL, o)
        text to look
    }

    @Test
    fun afterEachTapTheHintsAreThoseOfARingOpenedAnew() {
        prefs.setDensity(Prefs.TAB_BROWSE, ListDensity.LARGE)
        val list = open("w360dp-h800dp-xxhdpi", 1f)
        val options = ViewRing.options(Prefs.TAB_BROWSE, prefs.ringOptions)
        val seen = HashSet<String>()
        // Larger more often than it goes: a section turns gray and, with Smaller, colored again.
        for (tapped in options + List(4) { RingOption.LARGER } + RingOption.SMALLER) {
            list.finger(MotionEvent.ACTION_DOWN, tapped)
            list.finger(MotionEvent.ACTION_UP, tapped)
            val now = list.hints(options)
            list.viewRing.close(animate = false)
            assertTrue(list.findViewById<FloatingActionButton>(R.id.fab).performLongClick())
            idle()
            val anew = list.hints(options)
            assertEquals("after $tapped", anew.map { it.first }, now.map { it.first })
            for ((i, o) in options.withIndex()) assertTrue("$o after $tapped", now[i].second.sameAs(anew[i].second))
            now.mapTo(seen) { it.first }
        }
        assertTrue("$seen", seen.size > options.size + 6)
    }

    @Test
    fun theHintsShadowIsMadeAnewOnceForAnotherHeightOnly() {
        var made = 0
        var height = 0f
        val changes = ArrayList<Boolean>()
        // Long words: some values take two lines there, some one.
        slide("en-rXA-w360dp-h800dp-xxhdpi", 2f) { list, option ->
            val hint = list.viewRing.hint()!!
            val now = hint.shown!!.height
            if (height == 0f) {
                val own = hint.outlineProvider
                hint.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        made++
                        own.getOutline(view, outline)
                    }
                }
            } else {
                assertEquals("$option", if (now == height) 0 else 1, made)
                changes += now != height
            }
            made = 0
            height = now
        }
        assertEquals(setOf(false, true), changes.toSet())
    }

    @Test
    fun theNextValueIsBoldInTheHintsColorsAndServicesHearTheFullWords() {
        val list = open("w924dp-h1480dp-xhdpi", 1f)
        list.finger(MotionEvent.ACTION_DOWN, RingOption.SORT)
        val hint = list.viewRing.hint()!!
        assertEquals("Sort\nReading direction LTR→RTL", hint.text)
        val value = hint.shown!!.value
        val text = value.text as Spanned
        val colors = RingColors { MaterialColors.getColor(list, it, 0) }
        val from = text.indexOf("RTL")
        val bold = text.getSpans(0, text.length, StyleSpan::class.java).single()
        assertEquals(Typeface.BOLD, bold.style)
        assertEquals(from, text.getSpanStart(bold))
        assertEquals(colors.litHint.next, text.getSpans(from, from + 1, ForegroundColorSpan::class.java).single().foregroundColor)
        assertEquals(colors.litHint.now, value.paint.color)
        val node = list.viewRing.ring()!!.accessibilityNodeProvider.createAccessibilityNodeInfo(list.viewRing.section(RingOption.SORT))!!
        assertEquals("Sort: Reading direction – left-to-right first, tap for Reading direction – right-to-left first", node.contentDescription.toString())
    }
}
