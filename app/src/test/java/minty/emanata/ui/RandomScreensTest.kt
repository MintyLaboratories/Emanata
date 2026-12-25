package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.OfflineDownloads
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.TreeMap
import kotlin.random.Random

/**
 * The app's own screens walked at random ([RandomScreens]): taps, long presses, keys and typing on whatever
 * shows, the device turned, resized, darkened and set to another language, screens left, ended and made again.
 * After each step nothing has crashed or leaked, what showed still shows, and all of it is named and in the
 * app's language. A failure prints its seed and the shortest sequence of steps found that still fails.
 *
 * A few fixed seeds run by default. `-Demanata.screens.minutes=13 -Demanata.screens.seed=1000` searches from that
 * seed on for as long, telling as it goes in the file `-Demanata.screens.log` names; `-Demanata.screens.steps` sets how many steps
 * each has. `-Demanata.screens.replay` names a file with a seed and steps as a failure prints them, and does those;
 * it fails where a rule breaks, or a step's view is not there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RandomScreensTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val downloads = OfflineDownloads()

    private lateinit var world: ScreensWorld

    @Before
    fun setUp() {
        world = ScreensWorld(ApplicationProvider.getApplicationContext<Application>(), tmp.root)
    }

    @After
    fun tearDown() = world.close()

    private fun given(name: String): String? = System.getProperty("emanata.screens.$name")

    private val log = given("log")?.let(::File)

    private fun tell(text: String) = log?.appendText(text + "\n") ?: println(text)

    /** What was seen how often, for a long search to tell. */
    private val tally = TreeMap<String, Int>()

    private fun walk(seed: Long, steps: List<ScreenStep>): RandomScreens = RandomScreens(world, seed, steps).also { it.run() }

    /** Set once a walk ended in an exception: the walks after it in this test would tell nothing. */
    private var stuck = false

    /** The fewest of [steps], each named by what it did, found that still break [rule]. */
    private fun shrunk(seed: Long, steps: List<ScreenStep>, rule: String): List<ScreenStep> {
        var least = steps
        var left = given("shrink")?.toInt() ?: SHRINK_RUNS
        fun holds(tried: List<ScreenStep>): Boolean {
            if (left-- <= 0 || stuck) return false
            val run = walk(seed, tried)
            stuck = run.stuck
            val at = run.broken[rule]?.step ?: return false
            least = run.done.take(at + 1)
            return true
        }
        if (!holds(steps)) return steps
        var piece = least.size / 2
        while (piece > 0) {
            var i = 0
            while (i < least.size) if (!holds(least.filterIndexed { k, _ -> k !in i until i + piece })) i += piece
            piece /= 2
        }
        return least
    }

    /** Walks [seed] and tells each rule broken that is not in [known] yet, cut down. */
    private fun search(seed: Long, count: Int, known: MutableMap<String, String>) {
        log?.appendText("seed $seed\n")
        val steps = ScreenStep.random(Random(seed), count)
        val from = System.nanoTime()
        val run = walk(seed, steps)
        stuck = run.stuck
        log?.appendText("  ${(System.nanoTime() - from) / 1_000_000} ms: ${run.tally.keys.joinToString()}\n")
        for ((what, times) in run.tally) tally.merge(what, times, Int::plus)
        for ((rule, broken) in run.broken) {
            if (rule in known) continue
            val least = shrunk(seed, run.done.take(broken.step + 1), rule)
            val again = (if (stuck) null else walk(seed, least).broken[rule]) ?: broken
            known[rule] = "$rule\n${again.what.take(MOST_TOLD)}\nseed $seed\n" + least.joinToString("\n")
            tell("FOUND ${known[rule]}\n")
        }
    }

    @Test
    fun everyScreenKeepsItsPlaceWhateverIsTapped() {
        given("replay")?.let { file ->
            val lines = File(file).readLines().filter { it.isNotBlank() }.dropWhile { !it.startsWith("seed ") }
            val run = RandomScreens(world, lines[0].removePrefix("seed ").trim().toLong(), lines.drop(1).map(ScreenStep::of), trace = ::tell)
            run.run()
            val told = run.broken.map { (rule, b) -> "BROKEN at step ${b.step + 1}: $rule\n${b.what}" } + run.missed.map { "NOT THERE at step ${it + 1}: ${run.done[it]}" }
            told.forEach(::tell)
            if (told.isNotEmpty()) fail(told.joinToString("\n\n", "\n"))
            return
        }
        val minutes = given("minutes")?.toLong() ?: 0
        val count = given("steps")?.toInt() ?: STEPS
        val from = given("seed")?.toLong()
        val found = LinkedHashMap<String, String>()
        if (minutes == 0L) {
            for (seed in from?.let(::listOf) ?: SEEDS) search(seed, count, found)
            assertFalse("a walk broke off: ${tally.keys.filter { "gave out" in it }}", stuck && found.isEmpty())
        } else {
            val end = System.nanoTime() + minutes * 60_000_000_000
            var seed = from ?: 1
            while (System.nanoTime() < end && !stuck) search(seed++, count, found)
            if (stuck) tell("STUCK at seed ${seed - 1}: ${tally.keys.filter { "gave out" in it }}")
            tell("${seed - (from ?: 1)} walks of $count steps: ${found.size} kinds of failures")
            for ((what, times) in tally) tell("$times $what")
        }
        if (found.isNotEmpty()) fail(found.values.joinToString("\n\n", "\n"))
    }

    private companion object {
        val SEEDS = listOf(10L, 35L, 46L, 91L)
        const val STEPS = 40

        /** The letters told at most of what broke a rule. */
        const val MOST_TOLD = 4000

        /** How many shorter sequences are tried at most. */
        const val SHRINK_RUNS = 80
    }
}
