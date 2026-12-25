package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Made-up books read by made-up sequences of turns, jumps, layout changes and settings, each step checked
 * against a small model of where it must lead ([RandomReader]). A failure prints its seed, its books and the
 * shortest sequence found that still fails.
 *
 * A few fixed seeds run by default. `-Demanata.reading.minutes=13 -Demanata.reading.seed=1000` searches from that seed on for as
 * long; `-Demanata.reading.seed=1000` alone runs that one, `-Demanata.reading.steps` sets how many steps each has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityRandomReadingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** What [case] did wrong, with what it showed on the way; null when nothing. */
    private fun failure(case: ReadingCase): Pair<String, List<String>>? {
        val reader = RandomReader(ApplicationProvider.getApplicationContext<Application>(), tmp.newFolder(), case)
        return try {
            reader.run()
            null
        } catch (e: Throwable) {
            (if (e is Wrong) e.message.orEmpty() else e.stackTraceToString()) to reader.log
        }
    }

    /** [case] failed with [first]: the shortest one like it, told in full. */
    private fun told(case: ReadingCase, first: String): String {
        val small = shrink(case, SHRINK_RUNS) { failure(it) != null }
        val (message, log) = failure(small) ?: (first to emptyList())
        return "$message\n$small\nshowed:\n${log.joinToString("\n")}\n"
    }

    @Test
    fun everyStepLeadsWhereItMust() {
        val seed = System.getProperty("emanata.reading.seed")?.toLong()
        val minutes = System.getProperty("emanata.reading.minutes")?.toLong() ?: 0
        val steps = System.getProperty("emanata.reading.steps")?.toInt() ?: STEPS
        if (minutes == 0L) {
            for (s in seed?.let { listOf(it) } ?: SEEDS) {
                val case = ReadingCase.of(s, steps)
                failure(case)?.let { fail(told(case, it.first)) }
            }
            return
        }
        // A long search goes on past a failure, and reports all of them; the first few alike are shortened.
        val found = ArrayList<String>()
        val alike = HashMap<String, Int>()
        val end = System.nanoTime() + minutes * 60_000_000_000
        var at = seed ?: SEEDS.first()
        val out = System.getProperty("emanata.buildDir")?.let { File(it, "random-reading.txt") }
        out?.writeText("")
        while (System.nanoTime() < end) {
            val case = ReadingCase.of(at++, steps)
            failure(case)?.let { (message, _) ->
                val times = alike.merge(message.lineSequence().first().replace(Regex("\\d+"), "").take(40), 1, Int::plus)!!
                found += if (times <= 3) told(case, message) else "$message (seed ${case.seed})"
                out?.appendText(found.last() + "\n----------------\n")
            }
        }
        val runs = at - (seed ?: SEEDS.first())
        out?.appendText("$runs runs of $steps steps, ${found.size} failed\n")
        if (found.isNotEmpty()) fail("${found.size} of $runs runs failed:\n" + found.joinToString("\n\n"))
    }

    private companion object {
        val SEEDS = listOf(2L, 56L, 91L, 159L, 70005L)
        const val STEPS = 40

        /** How many shorter sequences are tried at most. */
        const val SHRINK_RUNS = 150
    }
}
