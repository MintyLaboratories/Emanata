package minty.emanata.ui

import kotlin.random.Random

/**
 * A page of a made-up book: its name, its size in pixels, and whether it [decodes]. Of [art], its edges are
 * a picture rather than blank, which goes on into the next page where it [joins] it.
 */
internal data class MadePage(
    val name: String, val width: Int, val height: Int, val decodes: Boolean = true, val art: Boolean = false, val joins: Boolean = false
) {
    val wide: Boolean get() = width > height
    val tall: Boolean get() = height > 2 * width
    val tag: Boolean get() = file.startsWith("zz")

    /** Inserted among the numbered ones, as p003b. */
    val inserted: Boolean get() = file.contains("b.")
    val file: String get() = name.substringAfterLast('/')
    val folder: String get() = name.substringBeforeLast('/', "")

    override fun toString() = name + when {
        !decodes -> " unreadable"
        wide -> " wide"
        tall -> " tall"
        else -> ""
    } + if (joins) " joins" else if (art) " art" else ""
}

/**
 * A made-up book. [manga]: its ComicInfo says right to left. [own]: the direction kept for it alone, or null.
 * [solid]: its archive is read in order only, page sizes known as pages load.
 */
internal data class MadeBook(val pages: List<MadePage>, val manga: Boolean = false, val own: String? = null, val solid: Boolean = false) {

    /** Mostly tall pages: slices of one strip or not, a question may be asked, and the reader decides how they read. */
    val wild: Boolean get() = pages.count { it.tall } * 2 >= pages.count { it.decodes } && pages.any { it.tall }

    /** How its pages pair, join or split is not told by their names and sizes alone. */
    val loose: Boolean get() = solid || wild || pages.any { it.art || it.inserted }

    override fun toString() =
        "book(${pages.joinToString(", ")}${if (manga) "; manga" else ""}${own?.let { "; own $it" }.orEmpty()}${if (solid) "; solid" else ""})"
}

/** What the reader is set to, as the model keeps it. */
internal data class Choices(
    val mode: String = ReaderModes.PAGED,
    val dir: String = "ltr",
    /** The direction from before continuous. */
    val before: String? = null,
    val twoPage: String = "off",
    val split: Boolean = false,
    val firstAlone: Boolean = true,
    val autoNext: Boolean = true,
    val hideTags: Boolean = false,
    val detect: Boolean = true,
    val backs: Int = 2,
    val resume: String = "yes",
    val widePages: String = "image",
    val fit: String = "screen",
    val crop: Boolean = false,
    val gap: Int = 0,
    val inserted: String = "alone",
    val fronts: Boolean = false,
    val join: Boolean = true
)

/** Direction [dir] as set for a folder or book, with the one [before] continuous turned it. */
internal data class Kept(val dir: String, val before: String? = null) {
    /** As it reads in [mode]. */
    fun shownIn(mode: String) = if (mode == ReaderModes.CONTINUOUS) this else Kept(before ?: dir)

    /** Once [mode] is picked. */
    fun picked(mode: String) = if (mode == ReaderModes.PAGED) shownIn(mode) else if (dir == "ttb") this else Kept("ttb", dir)
}

internal object ReaderModes {
    const val PAGED = "paged"
    const val CONTINUOUS = "continuous"
}

/** How a turn is asked for. */
internal enum class By { BUTTON, KEY, TAP, SWIPE }

/** One thing done to the reader. Numbers are taken modulo what there is, so a step holds in any sequence. */
internal sealed interface Step {
    data class Turn(val by: By, val on: Boolean) : Step

    /** Scrolls a strip by [tenths] of the screen, back when negative; nothing while paged. */
    data class Scroll(val tenths: Int) : Step
    data class Seek(val to: Int) : Step

    /** Turns [times] pages on or back faster than they show, within the book. */
    data class Rush(val times: Int, val on: Boolean) : Step
    data class GoTo(val to: Int) : Step
    data class PickInGrid(val to: Int) : Step
    data object Bookmark : Step
    data class OpenBookmark(val which: Int) : Step
    data class Chapter(val next: Boolean) : Step
    data class Hide(val which: Int) : Step

    /** Leaves, has another window hide a page, and comes back. */
    data class HideElsewhere(val which: Int) : Step

    /** Goes to a chapter inside the book from the drawer; nothing where it has none. */
    data class Part(val which: Int) : Step

    /** Picks a screen in the strip of previews over the seek bar. */
    data class Preview(val which: Int) : Step

    /** Double-taps the middle of the page, which zooms in or back. */
    data object Zoom : Step

    /** "Apply to": this folder, or all books. */
    data class Scope(val folder: Boolean) : Step
    data object UnhideAll : Step
    data class Alone(val which: Int) : Step
    data class Direction(val to: String) : Step
    data class Mode(val to: String) : Step
    data class TwoPages(val to: String) : Step
    data class Split(val on: Boolean) : Step
    data object FirstAlone : Step

    /** Picks an orientation lock: system, portrait or landscape. */
    data class Lock(val to: String) : Step

    /** Turns the device to landscape or back. */
    data object Rotate : Step
    data object LeaveAndReturn : Step

    /** Leaves, and opens book [which] from the library, resuming where asked. */
    data class Reopen(val which: Int, val resume: Boolean) : Step

    /** The system ends the app, and makes the reader again from what it saved. */
    data object ProcessDeath : Step

    /** Opens the next book or the one before, and before it shows: the app ends, the device turns or setting [key] changes. */
    data class Hasty(val next: Boolean, val key: String, val value: Int) : Step

    /** Turns the page, and before it shows does as [Hasty] does. */
    data class Dash(val on: Boolean, val key: String, val value: Int) : Step
    data class PageInfo(val which: Int) : Step

    /** Changes one setting, while the reader shows or [away] from it. */
    data class Setting(val key: String, val value: Int, val away: Boolean) : Step
}

/** A folder of books, the settings it opens with, and what is done to the reader; the same for one [seed]. */
internal data class ReadingCase(val seed: Long, val shelf: List<MadeBook>, val choices: Choices, val first: Int, val steps: List<Step>) {
    override fun toString() = buildString {
        appendLine("seed $seed, $choices, opens book $first of")
        shelf.forEachIndexed { i, b -> appendLine("  $i: $b") }
        appendLine("steps:")
        steps.forEachIndexed { i, s -> appendLine("  ${i + 1}. $s") }
    }

    companion object {
        val DIRS = listOf("ltr", "rtl", "ttb")
        val TWO = listOf("off", "on", "landscape")
        val LOCKS = listOf("system", "portrait", "landscape")

        val SETTINGS = listOf(
            "mode", "dir", "twoPage", "split", "firstAlone", "autoNext", "hideTags", "detect", "backs", "widePages", "fit", "crop", "gap", "inserted", "fronts", "join"
        )

        /** The case of [seed], of [steps] steps. */
        fun of(seed: Long, steps: Int): ReadingCase {
            val r = Random(seed)
            val shelf = List(r.nextInt(1, 5)) { book(r) }
            var choices = Choices(resume = listOf("yes", "yes", "no", "ask").random(r), autoNext = r.nextInt(4) > 0)
            if (r.nextInt(3) == 0) choices = choices.copy(dir = "ttb", mode = ReaderModes.CONTINUOUS)
            repeat(r.nextInt(6)) { choices = choices.with(SETTINGS.random(r), r.nextInt(12)) }
            return ReadingCase(seed, shelf, choices, r.nextInt(shelf.size), List(steps) { step(r) })
        }

        private fun book(r: Random): MadeBook {
            val count = when (r.nextInt(10)) {
                0, 1 -> 1
                2, 3 -> r.nextInt(2, 5)
                else -> r.nextInt(5, 13)
            }
            val from = r.nextInt(2)
            val art = r.nextInt(4) == 0
            val solid = r.nextInt(6) == 0
            // In folders, numbered on or anew.
            val part = if (count >= 6 && r.nextInt(3) == 0) r.nextInt(3, 6) else 0
            val anew = r.nextBoolean()
            // Some books are all alike, others a mix, some a strip in slices.
            val mixed = r.nextInt(4) > 0
            val slices = r.nextInt(6) == 0
            val pages = List(count) { i ->
                val number = from + if (part > 0 && anew) i % part else i
                val name = (if (part > 0) "c${i / part}/" else "") + "p%03d.png".format(number)
                if (slices) return@List MadePage(name, 40, if (r.nextInt(6) == 0) 60 else 90 + r.nextInt(40))
                if (art) return@List MadePage(name, if (r.nextInt(12) == 0) 400 else 200, 300, art = true, joins = r.nextInt(3) == 0)
                when (if (mixed) r.nextInt(20) else 19) {
                    0, 1, 2 -> MadePage(name, 90, 60)
                    3 -> MadePage(name, 40, 120)
                    4 -> MadePage(name, 0, 0, decodes = false)
                    // Clearly wide, or clearly not: in between, how it shows depends on the others' shapes.
                    5, 6 -> MadePage(name, 60, listOf(42, 69).random(r))
                    else -> MadePage(name, 60, 90)
                }
            }
            // A book half tall would ask how to read it.
            val tall = pages.count { it.tall }
            val calm = if (!slices && tall * 2 >= count - 1) pages.map { if (it.tall) it.copy(width = 60, height = 90) else it } else pages
            val more = if (count >= 5 && r.nextInt(5) == 0) calm.flatMap { p ->
                if (r.nextInt(5) == 0 && p.decodes) listOf(p, p.copy(name = p.name.replace(".", "b."), joins = false)) else listOf(p)
            } else calm
            val tags = if (count >= 3 && part == 0 && r.nextInt(4) == 0) List(r.nextInt(1, 3)) { MadePage("zz_tag$it.png", 60, 90) } else emptyList()
            return MadeBook((more + tags).take(MAX_PAGES), manga = r.nextInt(8) == 0, own = if (r.nextInt(8) == 0) DIRS.random(r) else null, solid = solid)
        }

        /** As many as [RandomReader] has colors for. */
        const val MAX_PAGES = 15

        private fun hasty(r: Random): Step =
            (SETTINGS + listOf("death", "death", "rotate")).random(r).let { key ->
                when (r.nextInt(3)) {
                    0 -> Step.Rush(r.nextInt(2, 7), r.nextInt(3) > 0)
                    1 -> Step.Hasty(r.nextBoolean(), key, r.nextInt(12))
                    else -> Step.Dash(r.nextInt(3) > 0, key, r.nextInt(12))
                }
            }

        private fun step(r: Random): Step = when (r.nextInt(100)) {
            in 0 until 30 -> Step.Turn(By.entries.random(r), r.nextInt(3) > 0)
            in 30 until 34 -> if (r.nextBoolean()) hasty(r) else listOf(Step.HideElsewhere(r.nextInt(100)), Step.Part(r.nextInt(100)), Step.Preview(r.nextInt(100)), Step.Zoom, Step.Scope(r.nextBoolean())).random(r)
            in 34 until 40 -> Step.Scroll(r.nextInt(-30, 25))
            in 40 until 44 -> Step.Seek(r.nextInt(100))
            in 44 until 47 -> Step.GoTo(r.nextInt(100))
            in 47 until 50 -> Step.PickInGrid(r.nextInt(100))
            in 50 until 53 -> Step.Bookmark
            in 53 until 55 -> Step.OpenBookmark(r.nextInt(100))
            in 55 until 59 -> Step.Chapter(r.nextBoolean())
            in 59 until 62 -> Step.Hide(r.nextInt(2))
            in 62 until 64 -> Step.UnhideAll
            in 64 until 66 -> Step.Alone(r.nextInt(2))
            in 66 until 71 -> Step.Direction((DIRS + "ttb" + "auto").random(r))
            in 71 until 75 -> Step.Mode(if (r.nextInt(3) > 0) ReaderModes.CONTINUOUS else ReaderModes.PAGED)
            in 75 until 79 -> Step.TwoPages(TWO.random(r))
            in 79 until 82 -> Step.Split(r.nextBoolean())
            in 82 until 84 -> Step.FirstAlone
            in 84 until 87 -> if (r.nextInt(4) == 0) Step.Lock(LOCKS.random(r)) else Step.Rotate
            in 87 until 89 -> Step.LeaveAndReturn
            in 89 until 91 -> Step.Reopen(r.nextInt(100), r.nextBoolean())
            in 91 until 94 -> Step.ProcessDeath
            94 -> Step.PageInfo(r.nextInt(2))
            else -> Step.Setting(SETTINGS.random(r), r.nextInt(12), r.nextBoolean())
        }
    }
}

/** These choices with [mode] picked: continuous reads top to bottom, paged as before it. */
internal fun Choices.inMode(mode: String): Choices =
    if (mode == this.mode) this else Kept(dir, before).picked(mode).let { copy(mode = mode, dir = it.dir, before = it.before) }

/** These choices with [key] at its value number [value]. */
internal fun Choices.with(key: String, value: Int): Choices = when (key) {
    "mode" -> inMode(if (value % 2 == 0) ReaderModes.PAGED else ReaderModes.CONTINUOUS)
    "dir" -> ReadingCase.DIRS[value % 3].let { if (it == dir) this else copy(dir = it, mode = if (it == "ttb") mode else ReaderModes.PAGED, before = null) }
    "twoPage" -> copy(twoPage = ReadingCase.TWO[value % 3])
    "split" -> copy(split = value % 2 == 0)
    "firstAlone" -> copy(firstAlone = value % 2 == 0)
    "autoNext" -> copy(autoNext = value % 2 == 0)
    "hideTags" -> copy(hideTags = value % 2 == 0)
    "detect" -> copy(detect = value % 2 == 0)
    "backs" -> copy(backs = listOf(0, 2, 3)[value % 3])
    "widePages" -> copy(widePages = listOf("image", "orientation", "nothing")[value % 3])
    "fit" -> copy(fit = listOf("screen", "width", "height", "stretch")[value % 4])
    "crop" -> copy(crop = value % 2 == 0)
    "gap" -> copy(gap = listOf(0, 8, 24)[value % 3])
    "inserted" -> copy(inserted = listOf("alone", "normal", "hide")[value % 3])
    "fronts" -> copy(fronts = value % 2 == 0)
    "join" -> copy(join = value % 2 == 0)
    else -> throw IllegalArgumentException(key)
}

/** [pages] less [page], the ones after it numbered on without a gap where that keeps each what it is. */
private fun without(pages: List<MadePage>, page: Int): List<MadePage> = pages.indices.filter { it != page }.let { left ->
    if (pages.any { it.inserted }) left.map { pages[it] } else left.mapIndexed { i, p -> if (pages[p].tag) pages[p] else pages[p].copy(name = pages[i].name) }
}

/**
 * The shortest sequence found that still fails as [fails] tells: leaves out ever smaller runs of steps,
 * then books and pages, until none can go.
 */
internal fun shrink(case: ReadingCase, budget: Int, fails: (ReadingCase) -> Boolean): ReadingCase {
    var best = case
    var left = budget
    fun attempt(c: ReadingCase): Boolean {
        if (left <= 0) return false
        left--
        return fails(c).also { if (it) best = c }
    }
    var run = best.steps.size / 2
    while (run > 0) {
        var at = 0
        var any = false
        while (at < best.steps.size) {
            val steps = best.steps
            if (attempt(best.copy(steps = steps.subList(0, at) + steps.subList(minOf(steps.size, at + run), steps.size)))) any = true else at += run
        }
        if (!any || run > 1) run /= 2
    }
    var book = best.shelf.size - 1
    while (book >= 0) {
        if (best.shelf.size > 1 && book != best.first) {
            attempt(best.copy(shelf = best.shelf.filterIndexed { i, _ -> i != book }, first = if (book < best.first) best.first - 1 else best.first))
        }
        book--
    }
    for (b in best.shelf.indices) {
        var page = best.shelf[b].pages.size - 1
        while (page >= 0) {
            val pages = best.shelf[b].pages
            if (pages.size > 1) {
                attempt(best.copy(shelf = best.shelf.mapIndexed { i, m -> if (i == b) m.copy(pages = without(pages, page)) else m }))
            }
            page--
        }
    }
    return best
}
