package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.preference.SeekBarPreference
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The tall page threshold's summary follows its slider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsTallThresholdTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): SettingsFragment {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        return controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
    }

    /** The threshold's row, laid out (again, after any rebind) in a list 1080 px wide. */
    private fun SettingsFragment.row(height: Int = 1600): View {
        val list = listView
        fun lay() {
            list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 1080, height)
        }
        lay()
        idle()
        lay()
        val position = (list.adapter as PreferenceGroup.PreferencePositionCallback).getPreferenceAdapterPosition(Prefs.KEY_TALL_THRESHOLD)
        return list.layoutManager!!.findViewByPosition(position)!!
    }

    /** A finger drag on [bar] from [from] to [to], values of a slider from [min] to [max]. */
    private fun drag(bar: SeekBar, min: Int, max: Int, from: Int, to: Int) {
        val track = bar.width - bar.paddingLeft - bar.paddingRight
        fun x(value: Int) = bar.paddingLeft + track * (value - min).toFloat() / (max - min)
        val y = bar.height / 2f
        val t = SystemClock.uptimeMillis()
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x(from), y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_MOVE, (x(from) + x(to)) / 2, y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 100, MotionEvent.ACTION_MOVE, x(to), y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 150, MotionEvent.ACTION_UP, x(to), y, 0))
        idle()
    }

    /** Swipes up from the middle of [bar]'s right half, as the list gets it. */
    private fun SettingsFragment.swipeUpFrom(bar: SeekBar) {
        val at = Rect(0, 0, bar.width, bar.height).also { listView.offsetDescendantRectToMyCoords(bar, it) }
        val x = at.left + at.width() * 0.75f
        val y = at.exactCenterY()
        val t = SystemClock.uptimeMillis()
        listView.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        for (i in 1..10) listView.dispatchTouchEvent(MotionEvent.obtain(t, t + 16 * i, MotionEvent.ACTION_MOVE, x + i, y - 30f * i, 0))
        listView.dispatchTouchEvent(MotionEvent.obtain(t, t + 176, MotionEvent.ACTION_UP, x + 10, y - 300f, 0))
        idle()
    }

    @Test
    fun aVerticalSwipeOverTheSliderLeavesItWhetherOrNotTheListScrolls() {
        val fragment = open()
        fragment.reveal(Prefs.KEY_TALL_THRESHOLD)
        val pref = fragment.findPreference<SeekBarPreference>(Prefs.KEY_TALL_THRESHOLD)!!
        val before = pref.value
        for ((height, scrolls) in listOf(1600 to true, 100_000 to false)) {
            val bar = fragment.row(height).findViewById<SeekBar>(androidx.preference.R.id.seekbar)
            assertEquals(scrolls, fragment.listView.canScrollVertically(1) || fragment.listView.canScrollVertically(-1))
            fragment.swipeUpFrom(bar)
            assertEquals(before, pref.value)
            assertEquals(before - pref.min, bar.progress)
        }
    }

    @Test
    fun draggingTheThresholdUpdatesItsSummary() {
        val fragment = open()
        fragment.reveal(Prefs.KEY_TALL_THRESHOLD)
        val pref = fragment.findPreference<SeekBarPreference>(Prefs.KEY_TALL_THRESHOLD)!!
        val row = fragment.row()
        val bar = row.findViewById<SeekBar>(androidx.preference.R.id.seekbar)
        assertTrue(bar.width > 0)
        assertTrue(row.findViewById<TextView>(android.R.id.summary).text.startsWith("1.20 "))
        drag(bar, pref.min, pref.max, from = 120, to = 150)
        assertEquals(150, pref.value)
        val summary = fragment.row().findViewById<TextView>(android.R.id.summary).text.toString()
        assertTrue(summary, summary.startsWith("1.50 "))
    }
}
