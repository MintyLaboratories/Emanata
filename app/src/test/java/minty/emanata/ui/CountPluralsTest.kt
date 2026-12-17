package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Counts said with a noun: singular for one, plural otherwise. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CountPluralsTest {
    private val res get() = ApplicationProvider.getApplicationContext<Application>().resources

    @Test
    fun theMissingBooksScanSaysEachCountWithItsOwnNoun() {
        fun said(folders: Int, books: Int) = res.getString(
            R.string.missing_scanning, "Comics",
            res.getQuantityString(R.plurals.missing_scanning_folders, folders, folders),
            res.getQuantityString(R.plurals.missing_scanning_books, books, books)
        )
        assertEquals("Comics · 1 folder · 2 books", said(1, 2))
        assertEquals("Comics · 3 folders · 1 book", said(3, 1))
    }

    @Test
    fun aTotalOfOneTakesTheSingular() {
        assertEquals("Checking for exact copies: 0 / 1 file", res.getQuantityString(R.plurals.dupes_progress, 1, 0, 1))
        assertEquals("Checking for exact copies: 2 / 5 files", res.getQuantityString(R.plurals.dupes_progress, 5, 2, 5))
        assertEquals("Similar books (probable; 0 of 1 book compared)", res.getQuantityString(R.plurals.dupes_similar_partial, 1, 0, 1))
        assertEquals("Similar books: 1 of 1 book not compared yet", res.getQuantityString(R.plurals.similar_unread, 1, 1, 1))
        assertEquals("Similar books: 2 of 3 books not compared yet", res.getQuantityString(R.plurals.similar_unread, 3, 2, 3))
        assertTrue(res.getQuantityString(R.plurals.calibration_text, 1, 1).endsWith("About 1 second."))
        assertTrue(res.getQuantityString(R.plurals.calibration_text, 25, 25).endsWith("About 25 seconds."))
    }
}
