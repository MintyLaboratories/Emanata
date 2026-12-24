package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/** "Days read" and the streaks count every day a stretch of reading touched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReadingDaysTest {

    private lateinit var library: Library

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private fun at(day: Int, hour: Int, minute: Int): ZonedDateTime = ZonedDateTime.of(2026, 3, day, hour, minute, 0, 0, ZoneId.of("Europe/Brussels"))

    private fun daysAndBest() = library.stats().let { it.daysRead to it.bestStreak }

    @Test
    fun readingPastMidnightCountsBothDays() {
        library.addReading(5400, 20, until = at(6, 0, 30))
        assertEquals(2 to 2, daysAndBest())
        library.addReading(1800, 5, until = at(6, 9, 0))
        assertEquals(2 to 2, daysAndBest())
        assertEquals(7200L, library.stats().seconds)
        library.addReading(1800, 5, until = at(7, 0, 30))
        assertEquals("from midnight on", 3 to 3, daysAndBest())
    }

    @Test
    fun readingWithinADayCountsThatDay() {
        library.addReading(5400, 20, until = at(6, 23, 59))
        library.addReading(0, 1, until = at(8, 0, 0))
        assertEquals(2 to 1, daysAndBest())
    }

    /** The hour skipped as clocks go forward was never read in. */
    @Test
    fun theHourSkippedInSpringReachesNoFurtherBack() {
        library.addReading(3 * 3600L, 20, until = at(29, 4, 30))
        assertEquals(1, library.stats().daysRead)
    }
}
