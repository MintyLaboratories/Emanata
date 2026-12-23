package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.reader.DecodeException
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** "Page colors" going on into the system bars' strips, above and below the reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageStripsTest {
    class HostActivity : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Emanata_Viewer)
            super.onCreate(savedInstanceState)
        }
    }

    private val red = Color.rgb(200, 40, 30)
    private val blue = Color.rgb(20, 60, 190)
    private val green = Color.rgb(20, 90, 40)

    private val tan = Color.rgb(200, 176, 144)

    /**
     * A narrow page, red left and blue right; a wide one, green above and white below; one that never comes;
     * a tan one; one dark but for its white right edge.
     */
    private val source = object : PageSource {
        override val pageCount = 5

        override fun loadPage(index: Int, target: Target): Bitmap = when (index) {
            0 -> halves(100, 300, red, blue, across = true)
            1 -> halves(400, 100, green, Color.WHITE, across = false)
            3 -> halves(100, 300, tan, tan, across = true)
            4 -> halves(100, 300, Color.BLACK, Color.WHITE, across = true)
            else -> throw DecodeException("broken")
        }

        override fun close() {}
    }

    private fun halves(w: Int, h: Int, first: Int, second: Int, across: Boolean): Bitmap =
        Bitmap.createBitmap(IntArray(w * h) { if (if (across) it % w < w / 2 else it / w < h / 2) first else second }, w, h, Bitmap.Config.ARGB_8888)

    private lateinit var activity: HostActivity
    private lateinit var root: FrameLayout
    private lateinit var pager: ViewPager2
    private lateinit var adapter: PageAdapter
    private lateinit var strips: PageStrips
    private var told = 0

    /** The reader between a bar of [TOP] pixels above it and one of [BOTTOM] below. */
    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(HostActivity::class.java).setup().get()
        pager = ViewPager2(activity)
        root = FrameLayout(activity).apply { addView(pager, FrameLayout.LayoutParams(-1, -1)) }
        activity.setContentView(FrameLayout(activity).apply {
            setPadding(0, TOP, 0, BOTTOM)
            addView(root, FrameLayout.LayoutParams(-1, -1))
        })
        adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 1)
        adapter.pageColors = true
        adapter.onAround = { told++ }
        strips = PageStrips(Color.BLACK, root, pager)
        activity.window.setBackgroundDrawable(strips)
    }

    @After
    fun tearDown() = adapter.release()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun show(page: Int) {
        pager.adapter = adapter
        pager.setCurrentItem(page, false)
        settle()
    }

    private fun settle() {
        idle()
        idleUntil("the pages and their colors") { !adapter.decoding && !adapter.findingEdges }
        idle()
    }

    private fun drawn(): Bitmap {
        val at = IntArray(2).also(root::getLocationInWindow)
        assertEquals("the strip above", TOP, at[1])
        return Bitmap.createBitmap(root.width, TOP + root.height + BOTTOM, Bitmap.Config.ARGB_8888).also {
            strips.setBounds(0, 0, it.width, it.height)
            strips.draw(Canvas(it))
        }
    }

    private fun assertNear(what: String, expected: Int, actual: Int) {
        val d = listOf(16, 8, 0).maxOf { abs((expected shr it and 0xFF) - (actual shr it and 0xFF)) }
        assertTrue("$what: expected ${Integer.toHexString(expected)}, was ${Integer.toHexString(actual)}", d <= 6)
    }

    @Test
    fun aGradientAcrossGoesOnIntoBothStrips() {
        show(0)
        val out = drawn()
        for (y in listOf(0, TOP - 1, out.height - BOTTOM, out.height - 1)) {
            assertNear("left at $y", red, out.getPixel(0, y))
            assertNear("right at $y", blue, out.getPixel(out.width - 1, y))
        }
        assertEquals("nothing under the pages", Color.BLACK, out.getPixel(5, TOP + 5))
        assertFalse(strips.statusLight() || strips.navigationLight(BELOW))
        assertTrue(told > 0)
    }

    @Test
    fun aGradientDownGivesEachStripItsEndsColor() {
        show(1)
        val out = drawn()
        for (x in listOf(0, out.width / 2, out.width - 1)) {
            assertNear("above at $x", green, out.getPixel(x, 0))
            assertNear("below at $x", Color.WHITE, out.getPixel(x, out.height - 1))
        }
        assertFalse(strips.statusLight())
        assertTrue(strips.navigationLight(BELOW))
        // Under the night filter as the pages are.
        strips.dim = Color.argb(204, 0, 0, 0)
        assertNear("dimmed", Color.rgb(51, 51, 51), drawn().getPixel(5, out.height - 1))
        assertFalse(strips.navigationLight(BELOW))
    }

    @Test
    fun midTonesTakeTheIconsOfHigherContrast() {
        show(3)
        assertNear("the strip", tan, drawn().getPixel(5, 0))
        assertTrue(strips.statusLight() && strips.navigationLight(BELOW))
        fun ratio(icons: Int, strip: Int) = ColorUtils.calculateContrast(icons, strip)
        for (color in listOf(tan, Color.rgb(210, 180, 140), Color.rgb(135, 176, 216), Color.rgb(200, 40, 30), Color.rgb(20, 90, 40)) + (0..255).map { Color.rgb(it, it, it) }) {
            assertEquals(Integer.toHexString(color), ratio(Color.BLACK, color) > ratio(Color.WHITE, color), PageStrips.darkIconsOn(listOf(color)))
        }
    }

    @Test
    fun aGradientTakesTheIconsThatReadOnMostOfIt() {
        // Light but for one end, and dark but for one.
        assertTrue(PageStrips.darkIconsOn(listOf(Color.WHITE, tan, Color.rgb(60, 60, 60))))
        assertFalse(PageStrips.darkIconsOn(listOf(tan, Color.rgb(60, 60, 60), Color.BLACK)))
    }

    @Test
    fun aNavigationBarAtTheSideTakesThatSidesColor() {
        show(4)
        assertTrue(strips.navigationLight(Insets.of(0, 0, 48, 0)))
        assertFalse(strips.navigationLight(Insets.of(48, 0, 0, 0)))
        // One below wins over a cutout's side.
        assertEquals(strips.statusLight(), strips.navigationLight(Insets.of(0, 0, 48, 24)))
    }

    @Test
    fun aPageTurnedOnItsSideTurnsItsColors() {
        adapter.turnsImage = { it == 1 }
        adapter.imageTurn = 1
        show(1)
        val out = drawn()
        // Clockwise: the page's top is at the right.
        for (y in listOf(0, out.height - 1)) {
            assertNear("left at $y", Color.WHITE, out.getPixel(0, y))
            assertNear("right at $y", green, out.getPixel(out.width - 1, y))
        }
    }

    @Test
    fun theStripsMoveWithThePages() {
        show(0)
        assertTrue(pager.beginFakeDrag())
        pager.fakeDragBy(-pager.width / 2f)
        settle()
        val out = drawn()
        val edge = (pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(1)!!.itemView.left
        assertTrue("$edge", edge in out.width / 4..out.width * 3 / 4)
        assertNear("the first page's right end", blue, out.getPixel(edge - 2, 0))
        assertNear("the next page's top", green, out.getPixel(edge + 2, 0))
        assertNear("the next page's bottom", Color.WHITE, out.getPixel(out.width - 1, out.height - 1))
        pager.endFakeDrag()
    }

    @Test
    fun aPageWithoutColorsLeavesTheStripsPlain() {
        show(2)
        val out = drawn()
        assertEquals(setOf(Color.BLACK), listOf(0, TOP - 1, out.height - 1).map { out.getPixel(out.width / 2, it) }.toSet())
        assertFalse(strips.statusLight())
        pager.adapter = null
        assertEquals(Color.BLACK, drawn().getPixel(0, 0))
    }

    private companion object {
        const val TOP = 40
        const val BOTTOM = 30

        /** A navigation bar below the reader. */
        val BELOW: Insets = Insets.of(0, 0, 0, BOTTOM)
    }
}
