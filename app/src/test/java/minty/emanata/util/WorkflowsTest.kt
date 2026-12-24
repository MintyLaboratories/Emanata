package minty.emanata.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What the GitHub Actions workflows must hold to, read from their files. */
class WorkflowsTest {

    private val ci = File("../.github/workflows/ci.yml").readText()

    /** The one number [pattern] finds in ci.yml. */
    private fun number(pattern: Regex): Int = pattern.findAll(ci).single().groupValues[1].toInt()

    /** The builds before the tests and lint after them need their own time, or a slow run is cut off with no reason given. */
    @Test
    fun theJobOutlastsItsTests() {
        val job = number(Regex("""timeout-minutes: (\d+)"""))
        val tests = number(Regex("""-PtestTimeoutMin=(\d+)"""))
        assertTrue("$job minutes for $tests minutes of tests", job - tests >= 60)
    }

    /** A job past its time counts as canceled, not failed. */
    @Test
    fun reportsOfACutOffRunAreKept() {
        val upload = ci.substringAfter("- name: Upload test and lint reports").substringBefore("- name:")
        assertEquals("failure() || cancelled()", Regex("""\n\s+if: (.+)""").find(upload)?.groupValues?.get(1))
    }
}
