package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.card.MaterialCardView
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.testing.idleUntil
import minty.emanata.theme.BackgroundAdjust
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.BackgroundVeil
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.Oklab
import minty.emanata.theme.ThemeBackground
import minty.emanata.theme.ThemeDerivation
import minty.emanata.theme.ThemeJson
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** The theme's image behind the library: drawn under the list, its text kept readable, and moved by hand over it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w600dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListActivityBackgroundTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val store = ThemeStore(context)
    private lateinit var controller: ActivityController<ListActivity>

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        LiveTheme.resetForTest()
        val dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        (1..3).forEach { File(dir, "Book $it.cbz").createNewFile() }
        Prefs(context).lastPath = dir.absolutePath
        store.select(ThemePresets.INK)
    }

    @After
    fun tearDown() {
        LiveTheme.resetForTest()
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
    }

    private fun settle() = repeat(2) {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    }

    private fun launch(): ListActivity {
        controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        return controller.get().also { it.awaitAll() }
    }

    private fun ListActivity.awaitAll() {
        idleUntil("the listing", step = ::settle) { listJob?.isCompleted == true }
        awaitImage()
    }

    private fun ListActivity.awaitImage() = idleUntil("the background", step = ::settle) { backdrop.drawable.job?.isCompleted != false }

    private fun ListActivity.recycler(): RecyclerView = findViewById(R.id.recycler)

    private fun ListActivity.cards(): List<MaterialCardView> = recycler().let { r -> (0 until r.childCount).mapNotNull { r.getChildAt(it) as? MaterialCardView } }

    private fun ListActivity.cardAlpha(): Int = cards().also { assertTrue(it.isNotEmpty()) }.map { Color.alpha(it.cardBackgroundColor.defaultColor) }.distinct().single()

    /** The window's background as it draws, apart from what lies over it. */
    private fun ListActivity.drawn(): Bitmap {
        val d = backdrop.drawable
        return Bitmap.createBitmap(d.bounds.width(), d.bounds.height(), Bitmap.Config.ARGB_8888).also { d.draw(Canvas(it)) }
    }

    private fun Bitmap.colors(): Set<Int> = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }.toSet()

    private fun ListActivity.overlay(): BackgroundAdjustOverlay? =
        findViewById<ViewGroup>(android.R.id.content).let { c -> (0 until c.childCount).firstNotNullOfOrNull { c.getChildAt(it) as? BackgroundAdjustOverlay } }

    private fun ListActivity.openEditor(): BackgroundAdjustOverlay {
        controller.newIntent(LibraryBackground.adjustIntent(context))
        awaitImage()
        return overlay()!!
    }

    /** One finger down at the first of [points] and up at the last. */
    private fun View.drag(vararg points: Pair<Float, Float>) {
        val t = SystemClock.uptimeMillis()
        fun send(action: Int, p: Pair<Float, Float>) = MotionEvent.obtain(t, t, action, p.first, p.second, 0).let { dispatchTouchEvent(it); it.recycle() }
        send(MotionEvent.ACTION_DOWN, points.first())
        points.drop(1).forEach { send(MotionEvent.ACTION_MOVE, it) }
        send(MotionEvent.ACTION_UP, points.last())
    }

    /** Two fingers from [from] to [to], each `x1, y1, x2, y2`; the first is lifted last. */
    private fun View.pinch(from: FloatArray, to: FloatArray) {
        val t = SystemClock.uptimeMillis()
        fun send(action: Int, at: FloatArray, count: Int) {
            val props = Array(count) { i -> MotionEvent.PointerProperties().apply { id = i } }
            val coords = Array(count) { i -> MotionEvent.PointerCoords().apply { x = at[i * 2]; y = at[i * 2 + 1]; pressure = 1f; size = 1f } }
            MotionEvent.obtain(t, t, action, count, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0).let { dispatchTouchEvent(it); it.recycle() }
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, from, 1)
        send(MotionEvent.ACTION_POINTER_DOWN or second, from, 2)
        send(MotionEvent.ACTION_MOVE, to, 2)
        send(MotionEvent.ACTION_POINTER_UP or second, to, 2)
        send(MotionEvent.ACTION_MOVE, to, 1)
        send(MotionEvent.ACTION_UP, to, 1)
    }

    @Test
    fun theThemesImageLiesBehindTheListAndCardsLetItThrough() {
        val list = launch()
        assertEquals(ThemePresets.background(ThemePresets.INK), list.backdrop.drawable.background)
        assertSame(list.backdrop.drawable, list.window.decorView.background)
        assertTrue(list.drawn().colors().size > 10)
        assertTrue(list.cardAlpha() in 128..254)
        // The list itself hides nothing.
        assertNull(list.recycler().background)
    }

    @Test
    fun aChangeOnTheThemeScreenShowsOnReturn() {
        val list = launch()
        val before = list.cardAlpha()
        controller.pause().stop()
        store.setBackground(ThemePresets.INK, store.background()!!.copy(opacity = 100))
        controller.start().resume()
        list.awaitAll()
        assertEquals(100, list.backdrop.drawable.background!!.opacity)
        assertTrue(list.cardAlpha() > before)
        controller.pause().stop()
        store.setBackground(ThemePresets.INK, null)
        controller.start().resume()
        list.awaitAll()
        assertEquals(setOf(list.backdrop.drawable.base), list.drawn().colors())
        assertEquals(255, list.cardAlpha())
        assertNull(list.findViewById<View>(R.id.empty_view).background)
    }

    @Test
    @Suppress("DEPRECATION")
    fun theSystemBarsStayReadableOverAnImage() {
        val list = launch()
        assertEquals(list.backdrop.drawable.base, list.window.statusBarColor)
        assertEquals(255, Color.alpha(list.window.statusBarColor))
        assertTrue(list.window.isNavigationBarContrastEnforced)
        controller.pause().stop()
        store.setBackground(ThemePresets.INK, null)
        controller.start().resume()
        assertEquals(Color.TRANSPARENT, list.window.statusBarColor)
        assertFalse(list.window.isNavigationBarContrastEnforced)
    }

    @Test
    fun textOnNoCardGetsAVeil() {
        store.setBackground(ThemePresets.INK, store.background()!!.copy(opacity = 100))
        val list = launch()
        val veil = list.findViewById<View>(R.id.empty_view).background as GradientDrawable
        assertTrue(Color.alpha(veil.color!!.defaultColor) > 128)
        assertEquals(list.backdrop.veil, Color.alpha(veil.color!!.defaultColor))
        // A row that is no card, as a section header, has it drawn under it; the cards do not.
        val recycler = list.recycler()
        val row = View(list)
        recycler.addView(row)
        row.layout(0, 600, recycler.width, 648)
        val out = Bitmap.createBitmap(recycler.width, recycler.height, Bitmap.Config.ARGB_8888)
        recycler.getItemDecorationAt(recycler.itemDecorationCount - 1).onDraw(Canvas(out), recycler, RecyclerView.State())
        assertEquals(list.backdrop.veil, Color.alpha(out.getPixel(recycler.width / 2, 624)))
        assertEquals(0, Color.alpha(out.getPixel(recycler.width / 2, 660)))
        val card = list.cards().first()
        assertEquals(0, Color.alpha(out.getPixel(card.left + 10, card.top + 10)))
    }

    private fun View.texts(): List<TextView> = when (this) {
        is TextView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).texts() }
        else -> emptyList()
    }

    /** Checks the texts [views] show on [surface] over any image at [opacity] percent: 4.5:1, or what the theme gives them. */
    private fun ListActivity.assertReadable(name: String, views: List<View>, surface: Int, opacity: Int) {
        val texts = views.flatMap { it.texts() }.filter { it.visibility == View.VISIBLE && it.background == null }
        assertTrue(name, texts.isNotEmpty())
        val opaque = ColorUtils.setAlphaComponent(surface, 255)
        for (pixel in listOf(Color.BLACK, Color.WHITE, Color.GRAY, Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)) {
            val under = BackgroundVeil.over(pixel, backdrop.drawable.base, BackgroundVeil.imageAlpha(opacity))
            val shown = BackgroundVeil.over(opaque, under, Color.alpha(surface))
            for (text in texts) {
                val color = text.currentTextColor
                val contrast = Oklab.contrast(color, shown)
                val wanted = minOf(ThemeDerivation.TEXT, Oklab.contrast(color, opaque))
                assertTrue("$name '${text.text}' ${ThemeJson.hex(color)} at $opacity %: $contrast over ${ThemeJson.hex(pixel)}", contrast >= wanted)
            }
        }
    }

    /** The library's own views and the colors they lie on, as laid out: cards on theirs, section headers and the empty note on the veil. */
    private fun textsStayReadable() {
        for (opacity in listOf(40, 100)) {
            store.setBackground(ThemePresets.INK, store.background()!!.copy(opacity = opacity))
            val list = launch()
            val card = list.cards().map { it.cardBackgroundColor.defaultColor }.distinct().single()
            assertTrue(Color.alpha(card) < 255)
            list.assertReadable("card", list.cards(), card, opacity)
            val veil = ColorUtils.setAlphaComponent(list.backdrop.drawable.base, list.backdrop.veil)
            val section = list.layoutInflater.inflate(R.layout.item_section, list.recycler(), false)
            list.assertReadable("section", listOf(section), veil, opacity)
            val empty = list.findViewById<ViewGroup>(R.id.empty_view)
            list.assertReadable("empty note", listOf(empty.findViewById(R.id.empty_text)), (empty.background as GradientDrawable).color!!.defaultColor, opacity)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun textsStayReadableInTheLight() = textsStayReadable()

    @Test
    @Config(qualifiers = "+night")
    fun textsStayReadableInTheDark() = textsStayReadable()

    @Test
    fun draggingMovesTheImageAndDoneStoresIt() {
        val list = launch()
        val still = list.drawn()
        val editor = list.openEditor()
        editor.drag(100f to 100f, 160f to 100f, 220f to 190f)
        val w = list.backdrop.drawable.bounds.width()
        val h = list.backdrop.drawable.bounds.height()
        assertEquals(120.0 / w, editor.adjust.dx, 1e-6)
        assertEquals(90.0 / h, editor.adjust.dy, 1e-6)
        // Followed live, stored only by Done.
        assertEquals(editor.adjust, list.backdrop.drawable.background!!.adjust)
        assertEquals(BackgroundAdjust.NONE, store.background()!!.adjust)
        editor.findViewById<View>(R.id.background_adjust_done).performClick()
        list.awaitImage()
        assertNull(list.overlay())
        assertEquals(120.0 / w, store.background()!!.adjust.dx, 1e-6)
        assertFalse(still.sameAs(list.drawn()))
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, list.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).importantForAccessibility)
    }

    @Test
    fun twoFingersScaleAndTurnAndADoubleTapResets() {
        val editor = launch().openEditor()
        // Twice as far apart, a quarter turn clockwise; the finger left behind moves nothing.
        editor.pinch(floatArrayOf(250f, 300f, 350f, 300f), floatArrayOf(300f, 200f, 300f, 400f))
        assertEquals(2.0, editor.adjust.scale, 1e-6)
        assertEquals(90.0, editor.adjust.angle, 1e-4)
        val t = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to 0, MotionEvent.ACTION_UP to 20, MotionEvent.ACTION_DOWN to 100, MotionEvent.ACTION_UP to 120)) {
            editor.dispatchTouchEvent(MotionEvent.obtain(t + (if (at < 100) 0 else 100), t + at, action, 200f, 200f, 0))
        }
        assertEquals(BackgroundAdjust.NONE, editor.adjust)
    }

    private fun View.key(code: Int) = dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)).also { dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code)) }

    @Test
    fun keysMoveScaleAndTurnTheImage() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val editor = launch().openEditor()
        assertTrue(editor.isFocused)
        repeat(3) { assertTrue(editor.key(KeyEvent.KEYCODE_DPAD_RIGHT)) }
        editor.key(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals(0.06, editor.adjust.dx, 1e-6)
        assertEquals(-0.02, editor.adjust.dy, 1e-6)
        editor.key(KeyEvent.KEYCODE_PLUS)
        assertEquals(1.05, editor.adjust.scale, 1e-6)
        editor.key(KeyEvent.KEYCODE_MINUS)
        editor.key(KeyEvent.KEYCODE_LEFT_BRACKET)
        assertEquals(1.0, editor.adjust.scale, 1e-6)
        assertEquals(-5.0, editor.adjust.angle, 1e-6)
        assertFalse(editor.key(KeyEvent.KEYCODE_Q))
        editor.key(KeyEvent.KEYCODE_0)
        assertEquals(BackgroundAdjust.NONE, editor.adjust)
        // On to the buttons, and back to the image, never to the library below.
        editor.key(KeyEvent.KEYCODE_ENTER)
        val done = editor.findViewById<View>(R.id.background_adjust_done)
        assertTrue(done.isFocused)
        assertSame(editor.findViewById(R.id.background_adjust_cancel), done.focusSearch(View.FOCUS_LEFT))
        assertSame(editor, done.focusSearch(View.FOCUS_UP))
    }

    @Test
    fun accessibilityActionsAdjustTheImage() {
        val editor = launch().openEditor()
        fun act(label: String) = editor.createAccessibilityNodeInfo().actionList.single { it.label == label }.let { assertTrue(editor.performAccessibilityAction(it.id, null)) }
        act("Larger")
        act("Move down")
        act("Turn right")
        assertEquals(1.05, editor.adjust.scale, 1e-6)
        assertEquals(5.0, editor.adjust.angle, 1e-6)
        assertTrue("${editor.adjust.dy}", editor.adjust.dy > 0)
        act("Reset")
        assertEquals(BackgroundAdjust.NONE, editor.adjust)
    }

    @Test
    fun aPinchKeepsWhatIsBetweenTheFingersUnderAStatusBar() {
        val list = launch()
        val editor = list.openEditor()
        // The editor starts below the bar, the image at the window's top.
        val bar = 40f
        list.findViewById<View>(android.R.id.content).translationY = bar
        editor.pinch(floatArrayOf(150f, 300f, 250f, 300f), floatArrayOf(100f, 300f, 300f, 300f))
        val bounds = list.backdrop.drawable.bounds
        val size = bounds.width() to bounds.height()
        // The centered image's middle goes twice as far from the fingers' middle.
        assertEquals(2.0, editor.adjust.scale, 1e-6)
        assertEquals((size.first / 2.0 - 200) / size.first, editor.adjust.dx, 1e-6)
        assertEquals((size.second / 2.0 - 300 - bar) / size.second, editor.adjust.dy, 1e-6)
    }

    @Test
    fun backAndCancelLeaveItAsItWas() {
        val list = launch()
        val still = list.drawn()
        @Suppress("DEPRECATION")
        val ways = listOf<(BackgroundAdjustOverlay) -> Unit>(
            { list.onBackPressed() },
            { it.findViewById<View>(R.id.background_adjust_cancel).performClick() },
        )
        for (leave in ways) {
            val editor = list.openEditor()
            editor.drag(100f to 100f, 300f to 300f)
            assertNotEquals(BackgroundAdjust.NONE, editor.adjust)
            leave(editor)
            list.awaitImage()
            assertNull(list.overlay())
            assertFalse(list.isFinishing)
            assertEquals(ThemePresets.background(ThemePresets.INK), store.background())
            assertTrue(still.sameAs(list.drawn()))
        }
    }

    @Test
    fun theEditorSurvivesTheScreenBeingMadeAgain() {
        val editor = launch().openEditor()
        editor.drag(100f to 100f, 160f to 130f)
        val moved = editor.adjust
        controller.recreate()
        val list = controller.get()
        list.awaitAll()
        val again = list.overlay()
        assertNotNull(again)
        assertEquals(moved, again!!.adjust)
        // Closed, it stays closed.
        again.findViewById<View>(R.id.background_adjust_cancel).performClick()
        controller.recreate()
        assertNull(controller.get().overlay())
    }

    @Test
    fun aPictureBeingAddedTakesThePlaceOfTheImageAdjusted() {
        val picture = ThemeBackground(BackgroundImage.File("0123456789abcdef0123456789abcdef"))
        val list = launch()
        for (landsFirst in listOf(false, true)) {
            store.setBackground(ThemePresets.INK, ThemePresets.background(ThemePresets.INK))
            val editor = list.openEditor()
            editor.drag(100f to 100f, 160f to 100f, 220f to 190f)
            val asked = store.askBackground(ThemePresets.INK)
            if (landsFirst) store.setBackground(ThemePresets.INK, picture, asked)
            editor.findViewById<View>(R.id.background_adjust_done).performClick()
            if (!landsFirst) {
                assertNotEquals(BackgroundAdjust.NONE, store.background()!!.adjust)
                store.setBackground(ThemePresets.INK, picture, asked)
            }
            assertEquals("lands first: $landsFirst", picture, store.background())
            list.awaitImage()
        }
    }

    @Test
    fun aThemeWithoutAnImageOpensNoEditor() {
        store.setBackground(ThemePresets.INK, null)
        val list = launch()
        controller.newIntent(LibraryBackground.adjustIntent(context))
        assertNull(list.overlay())
    }
}
