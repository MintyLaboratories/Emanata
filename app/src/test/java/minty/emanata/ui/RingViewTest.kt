package minty.emanata.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.RingOption
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.IdentityHashMap

/** The view ring's drawing: lighting a section only picks what was made with the ring. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RingViewTest {
    private lateinit var activity: AppCompatActivity
    private val shape = RingShape(6, left = true, inner = 82f, outer = 164f, edge = 34f, grow = 5f)

    private val nobody = object : RingView.Listener {
        override fun onFinger(action: Int, dx: Float, dy: Float) = false
        override fun onFocus(i: Int) = Unit
        override fun onConfirm(down: Boolean) = Unit
        override fun onLeave() = Unit
        override fun onTapped(i: Int) = Unit
        override fun onHeld(i: Int) = Unit
    }

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(AboutActivity::class.java).setup().get()
    }

    /** Six sections, the last at its end. */
    private fun ring() = RingView(activity, shape, RingColors { MaterialColors.getColor(activity, it, 0) }, nobody).apply {
        bind(RingOption.entries.take(6).mapIndexed { i, option -> ViewRingOverlay.Item(option, R.drawable.ic_info, "$option", listOf("now"), if (i < 5) listOf("next") else null) })
        layout(0, 0, side, side)
    }

    /** Remembers each path drawn, as it was the first time. */
    private class Paths(side: Int) : Canvas(Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)) {
        val seen = IdentityHashMap<Path, FloatArray>()

        override fun drawPath(path: Path, paint: Paint) {
            val now = path.approximate(0.1f)
            assertArrayEquals("a path drawn before is another now", seen.getOrPut(path) { now }, now, 0f)
            super.drawPath(path, paint)
        }
    }

    @Test
    fun aSectionLitAgainDrawsThePathsItHad() {
        val ring = ring()
        val canvas = Paths(ring.side)
        fun round() = (-1 until shape.count).forEach {
            ring.light(it)
            ring.draw(canvas)
        }
        round()
        // Each section's two, and all in one for each lit one and for none.
        assertEquals(2 * shape.count + shape.count + 1, canvas.seen.size)
        round()
        assertEquals(2 * shape.count + shape.count + 1, canvas.seen.size)
    }

    @Test
    fun aSectionLooksTheSameWhicheverWasLitBefore() {
        fun pixels(ring: RingView) = Bitmap.createBitmap(ring.side, ring.side, Bitmap.Config.ARGB_8888).also { ring.draw(Canvas(it)) }
        val ring = ring()
        val fresh = (-1 until shape.count).associateWith { i -> pixels(ring().apply { light(i) }) }
        assertTrue(fresh.keys.all { it < 0 || !fresh.getValue(it).sameAs(fresh.getValue(-1)) })
        for (i in (-1 until shape.count) + (shape.count - 1 downTo -1)) {
            ring.light(i)
            assertTrue("section $i", pixels(ring).sameAs(fresh.getValue(i)))
        }
    }
}
