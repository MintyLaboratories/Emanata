package minty.emanata.reader

import minty.emanata.data.InsertedPages
import java.text.Normalizer
import java.util.Locale

/**
 * Two-page spreads: what each page of a book is ([classify]) and which pages share a
 * screen in two-page reading ([pair]). Works on page paths in reading order and, when
 * known, their `[width, height]`; free of Android types.
 *
 * Pages are numbered by their family: the pages whose names share everything before
 * their page number (the same issue, chapter and folder). A name's page number is its
 * leftmost number that, across the family, is mostly distinct and mostly rising, so
 * issue, volume, year and chapter numbers never count. Two numbers joined by a letter are the
 * first with a suffix (`001b2`), but two of their own where the first stays the same from page
 * to page (`E06P04`). A filename spread has one more
 * number right after its page number, one higher (`-023-024`, `p190-p191`, `22+23`),
 * where neither number is a page of its own. A foldout has one two or three higher
 * (`-010-012`), no number between them a page, on an image wide enough for them all.
 * What the book's ComicInfo says of its pages ([Mark]) goes above what names and shapes tell:
 * a page it calls a cover is one, however wide, and has no say on the pairs.
 *
 * The first screen is the first page alone, or with [Options.coverAlone] off the first two
 * pages, whatever their names, numbers or folders, unless one is a spread, wide or tall.
 * Seams and spreads have no say on it, only on the pages after it.
 *
 * Shown alone after that: cover blocks and variant covers, inserted
 * pages (`156b`), wide pages, filename spreads, scanner tags at the end and pages
 * outside any family. Pairing restarts after each of them. Within a run of story
 * pages, the left pages' parity comes from the seams between them when they tell
 * ([Options.seams]: the picture runs on from one page into the next, so those two share
 * a screen; one match alone tells only near the reader), else from what spreads say (a spread starts on a left page), else the run's
 * first page is a left page. In one-page reading, two pages
 * whose seam matches show as one ([merge]). The reader's own choices come first: a page
 * shown alone ([Options.alone]) breaks a run like a wide one; a page paired with the next
 * ([Options.paired]) shares a screen with it, whatever its kind, and the run after them
 * starts on a left page.
 *
 * Inserted pages pair like others, or are left out, as [Options.inserted] says; variant
 * covers share screens with [Options.pairVariants].
 */
object Spreads {

    enum class Kind {
        /** A numbered story page, paired with its neighbor. */
        STORY,

        /** A filename spread at least as wide as tall (or of unknown size). */
        SPREAD,

        /** A filename spread narrower than tall: a half of one, or a mislabeled page. */
        HALF_SPREAD,

        /** A wide page whose next page number is missing: a spread in one file. */
        SPREAD_WIDE,

        /** A wide page whose next page number exists, or without a number. */
        WIDE,

        /** A wide page numbered as three or four (`-010-012`): a folded-out sheet in one file. */
        FOLDOUT,

        /** Far taller than the book's pages: a strip. */
        TALL,
        FRONT_COVER,
        VARIANT_COVER,
        BACK_COVER,

        /** A page named as a cover in mid-book. */
        INTERIOR_COVER,

        /** An inner cover, as the book's ComicInfo has it: alone, the pages around it pairing as if it paired. */
        INNER_COVER,

        /** A page with a letter after its number among plain numbers (`156b`). */
        INSERTED,

        /** A scanner's tag page at the end (`zzzz`, `zTag-…`). */
        TAG,

        /** A page outside any family before the first numbered one. */
        FRONT_MATTER,

        /** Any other page outside a family. */
        EXTRA
    }

    /** A cover as ComicInfo's page [type] names it. */
    enum class Cover(val type: String) { FRONT("FrontCover"), INNER("InnerCover"), BACK("BackCover") }

    /** What the book's ComicInfo says of a page ([PageMarks]): a [cover] of a kind, or a [spread] in one file. */
    data class Mark(val cover: Cover? = null, val spread: Boolean = false)

    /**
     * One page: its [kind]; its [family] and [group] (families numbered as one, like the
     * chapters of an omnibus), -1 outside any; its page [number] and, for a filename
     * spread, the [last] number it covers (else [number]); [aspect] is width / height,
     * 0 when unknown. [twoPages] is true for an image as large as two of the book's pages
     * side by side, [full] for one that fills a screen alone by its shape or its [Mark], and
     * [doubles] for an inserted page whose number has a page of its own.
     */
    data class Page(
        val kind: Kind,
        val family: Int = -1,
        val group: Int = -1,
        val number: Long = -1,
        val last: Long = number,
        val aspect: Double = 0.0,
        val dir: String = "",
        val twoPages: Boolean = false,
        val full: Boolean = false,
        val doubles: Boolean = false
    ) {
        /** True for any page of a cover block, or named or marked as a cover. */
        val cover: Boolean
            get() = kind == Kind.FRONT_COVER || kind == Kind.VARIANT_COVER || kind == Kind.BACK_COVER || kind == Kind.INTERIOR_COVER || kind == Kind.INNER_COVER

        /** How many page numbers it covers. */
        val covers: Long get() = last - number + 1
    }

    /**
     * What [classify] found: every page, and whether the book is [landscape]: mostly wide
     * pages, which are then read one at a time.
     */
    class Analysis(val pages: List<Page>, val landscape: Boolean) {
        val size: Int get() = pages.size

        /** True when page [i] is wider than tall. */
        fun wide(i: Int): Boolean = pages.getOrNull(i)?.let { it.aspect > 1.0 } == true

        /**
         * True when page [i] is a spread in one file that can be shown as its two halves:
         * a wide spread or wide page, not a cover nor the book's first page, nor a foldout of
         * three pages, in a book of portrait pages.
         */
        fun splittable(i: Int): Boolean {
            val p = pages.getOrNull(i) ?: return false
            if (landscape || i == 0 || p.cover || p.aspect <= 1.0) return false
            return p.kind == Kind.SPREAD || p.kind == Kind.SPREAD_WIDE || p.kind == Kind.WIDE || p.kind == Kind.FOLDOUT && p.covers % 2 == 0L
        }

        /**
         * The covers wrapped around the book, front and back in one image: the pages of a cover
         * block that are as large as two pages ([Page.twoPages]). None in a [landscape] book.
         */
        fun wraparounds(): Set<Int> = if (landscape) emptySet() else pages.indices.filterTo(HashSet()) { i ->
            val p = pages[i]
            p.twoPages && (p.kind == Kind.FRONT_COVER || p.kind == Kind.VARIANT_COVER)
        }
    }

    /**
     * Pairing choices: [coverAlone], the first page shown alone ("First page alone", the book's
     * own or the setting), else with the second; the [seams] found so far, by page: the seam
     * between that page and the next in reading order, null where not checked. [visited]
     * holds the pages the reader has had on screen: a lone seam match settles a run only
     * within [NEAR] pages of one of them. Pages in [alone] (tall ones, and those the reader
     * chose to show alone) never share a screen. Each page in [paired] shares one with the
     * next, as the reader chose. [inserted] says what becomes of inserted pages; to hide them,
     * [runsOn] tells after each page whether the picture runs on into the next, read either way
     * (null where not checked), and those in [staying] are never left out. With
     * [pairVariants] variant covers in a row share screens two by two, whatever their numbers.
     */
    data class Options(
        val coverAlone: Boolean = true,
        val seams: List<SpreadSeams.Verdict?> = emptyList(),
        val visited: Set<Int> = emptySet(),
        val alone: Set<Int> = emptySet(),
        val paired: Set<Int> = emptySet(),
        val inserted: InsertedPages = InsertedPages.ALONE,
        val pairVariants: Boolean = false,
        val runsOn: List<Boolean?> = emptyList(),
        val staying: Set<Int> = emptySet()
    ) {
        /** True when the picture runs on from page [i] into the next. */
        fun joins(i: Int): Boolean = seams.getOrNull(i)?.match == true

        /** True when the seam after page [i] lies within [NEAR] pages of a page the reader has had on screen. */
        fun near(i: Int): Boolean = visited.isNotEmpty() && (i - NEAR..i + 1 + NEAR).any { it in visited }
    }

    /** Pages either way of a seam within which the reader sees it, so a lone match there may settle its run. */
    const val NEAR = 4

    /**
     * The fewest known page sizes a book is judged [landscape][Analysis.landscape] on (all of
     * a shorter book's): two one-file spreads beside the page a book opens on are not a
     * landscape book.
     */
    const val LANDSCAPE_SAMPLE = 5

    /** The fewest portrait pages of known size an image is judged [as large as two][Page.twoPages] by. */
    private const val SHAPE_SAMPLE = 3

    /** How far from twice the median page's width, and from its height, such an image may be. */
    private const val TWO_PAGES_WIDTH = 0.12
    private const val TWO_PAGES_HEIGHT = 0.08

    /** How much narrower than all its pages side by side, in pages, a foldout's image may be. */
    private const val FOLDOUT_SLACK = 0.6

    // ------------------------------------------------------------------ tokens

    /**
     * A number in a name: digits at [start] until [end], letter suffix until [endAll]; the suffix's
     * own digits from [second], -1 for none.
     */
    internal class Token(
        val start: Int,
        val end: Int,
        val endAll: Int,
        val value: Long,
        val prefix: Char?,
        val suffix: String,
        val second: Int = -1
    ) {
        /** True when its letter may join two numbers (`06P04`): not `a`, `b` or `v`, which mark variants (`000a1`). */
        val joinsTwo: Boolean get() = second >= 0 && suffix[0] !in "abv"
    }

    private val NUM = Regex("""([0-9]+)(?:([A-Za-z])(?:([0-9]+)|(?![A-Za-z]))|(_)(?=\s|$))?""")
    private val SEP = Regex("""^\s*[-+&,_~]\s*([A-Za-z])?$""")
    private val COVER_WORD = Regex("""(?i)(?<![a-z])(cover|variant)(?![a-z])""")
    private val TAG = Regex("""^(?:(?i:zz)|z[A-Z0-9_\-])""")
    private val DIGITS = Regex("[0-9]+")
    private val SPACES = Regex("\\s+")

    /** The numbers in [stem] at [from] and after, each with its one-letter prefix and letter suffix. */
    internal fun tokens(stem: String, from: Int = 0): List<Token> = NUM.findAll(stem, from).map { m ->
        val digits = m.groups[1]!!
        val s = digits.range.first
        val before = stem.getOrNull(s - 1)
        val prefix = before?.takeIf { it.isLetter() && stem.getOrNull(s - 2)?.isLetter() != true }?.lowercaseChar()
        val suffix = (m.groupValues[2] + m.groupValues[3] + m.groupValues[4]).lowercase(Locale.ROOT)
        val value = if (digits.value.length > 18) -1L else digits.value.toLong()
        Token(s, digits.range.last + 1, m.range.last + 1, value, prefix, suffix, m.groups[3]?.range?.first ?: -1)
    }.toList()

    /** The folder part of [path], inner archives included. */
    private fun dirOf(path: String): String {
        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        return if (slash >= 0) path.substring(0, slash) else ""
    }

    /** The last component of [path] without its extension. */
    internal fun stemOf(path: String): String {
        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        val name = path.substring(slash + 1)
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    /** What comes before a number, normalized: lowercase NFC, numbers without leading zeros, spaces collapsed. */
    private fun prefixKey(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
            .replace(DIGITS) { it.value.trimStart('0').ifEmpty { "0" } }
            .replace(SPACES, " ").trimEnd()

    private class Name(val dir: String, val stem: String) {
        var tokens: List<Token> = tokens(stem)
            private set
        private var keys = arrayOfNulls<String>(tokens.size)

        /** The family key of token [i]: [dir] and the normalized text before it, made once. */
        fun key(i: Int): String = keys[i] ?: (dir + '\u0000' + prefixKey(stem.substring(0, tokens[i].start))).also { keys[i] = it }

        /** Makes token [i] end before its suffix, whose digits start a number of their own. */
        fun split(i: Int) {
            val t = tokens[i]
            tokens = tokens.take(i) + Token(t.start, t.end, t.end, t.value, t.prefix, "") + tokens(stem, t.second)
            keys = arrayOfNulls(tokens.size)
        }
    }

    /** The token right after [i] in [n] when the two read as one range (`23-24`, `p190-p191`, `22+23`). */
    private fun adjacentNext(n: Name, i: Int): Token? {
        val b = n.tokens.getOrNull(i + 1) ?: return null
        return b.takeIf { joined(n.stem, n.tokens[i], it) }
    }

    /** True when [a] and [b], the number after it in [stem], read as one range. */
    internal fun joined(stem: String, a: Token, b: Token): Boolean {
        if (a.suffix.isNotEmpty() && a.suffix != "_") return false
        val m = SEP.matchEntire(stem.substring(a.endAll, b.start)) ?: return false
        val letter = m.groups[1]?.value?.single()?.lowercaseChar()
        return letter == null || letter == a.prefix
    }

    // ------------------------------------------------------------------ classify

    private class Member(val page: Int, val token: Token, val next: Token?)

    private class Family(val id: Int, val key: String, val members: MutableList<Member> = ArrayList()) {
        var group = -1
        val min get() = members.minOf { it.token.value }
        val max get() = members.maxOf { it.next?.value ?: it.token.value }
    }

    /**
     * The shapes of a book's pages: each one's [aspects] (0 when unknown), whether it is clearly
     * [wide] or as large as two pages ([twoPages]), all judged against the [median] portrait aspect.
     */
    private class Shapes(val aspects: DoubleArray, val median: Double, val wide: BooleanArray, val twoPages: BooleanArray)

    private fun shapes(sizes: List<IntArray?>, n: Int): Shapes {
        val known = List(n) { i -> sizes.getOrNull(i)?.takeIf { it.size >= 2 && it[0] > 0 && it[1] > 0 } }
        val aspects = DoubleArray(n) { i -> known[i]?.let { it[0].toDouble() / it[1] } ?: 0.0 }
        // Portrait shape of the book: wide and tall pages are judged against it.
        val portrait = known.filterNotNull().filter { it[0] < it[1] }
        fun median(values: List<Double>) = values.sorted()[values.size / 2]
        val m = if (portrait.isEmpty()) 0.66 else median(portrait.map { it[0].toDouble() / it[1] })
        val enough = portrait.size >= SHAPE_SAMPLE
        val w = if (enough) 2 * median(portrait.map { it[0].toDouble() }) else 0.0
        val h = if (enough) median(portrait.map { it[1].toDouble() }) else 0.0
        return Shapes(
            aspects, m,
            // Wider than tall, and clearly wider than the book's pages.
            wide = BooleanArray(n) { aspects[it] > 1.0 && aspects[it] >= 1.45 * m },
            twoPages = BooleanArray(n) { i ->
                val s = known[i]
                enough && s != null && s[0] > s[1] && Math.abs(s[0] - w) <= TWO_PAGES_WIDTH * w && Math.abs(s[1] - h) <= TWO_PAGES_HEIGHT * h
            }
        )
    }

    /**
     * Classifies the pages at [paths], in reading order; [sizes] (`[width, height]` each, null
     * when unknown, missing entries unknown) find wide and tall pages, and [marks] say what the
     * book's ComicInfo has of each (null or missing: nothing).
     */
    fun classify(paths: List<String>, sizes: List<IntArray?> = emptyList(), marks: List<Mark?> = emptyList()): Analysis {
        val n = paths.size
        val names = paths.map { Name(dirOf(it), stemOf(it)) }
        while (splitJoined(names)) Unit
        val shapes = shapes(sizes, n)
        val aspects = shapes.aspects
        val families = families(names)
        val slotOf = arrayOfNulls<Member>(n)
        val familyOf = IntArray(n) { -1 }
        for (f in families) for (m in f.members) {
            slotOf[m.page] = m
            familyOf[m.page] = f.id
        }
        groupFamilies(families)

        val known = aspects.count { it > 0 }
        val landscape = known > 0 && known >= minOf(n, LANDSCAPE_SAMPLE) && shapes.wide.count { it } * 10 >= known * 6

        val kinds = arrayOfNulls<Kind>(n)
        val last = LongArray(n) { -1 }
        val doubles = BooleanArray(n)
        for (f in families) classifyFamily(f, names, shapes, marks, kinds, last, doubles)

        // Pages outside every family.
        val firstAssigned = (0 until n).firstOrNull { familyOf[it] >= 0 } ?: n
        val mostlyNumbered = familyOf.count { it >= 0 } * 2 >= n
        for (i in 0 until n) {
            if (kinds[i] != null) continue
            val a = aspects[i]
            val cover = when (marks.getOrNull(i)?.cover) {
                Cover.FRONT -> when {
                    i == 0 -> Kind.FRONT_COVER
                    (0 until i).all { kinds[it] == Kind.FRONT_COVER || kinds[it] == Kind.VARIANT_COVER } -> Kind.VARIANT_COVER
                    else -> Kind.INTERIOR_COVER
                }
                Cover.BACK -> if (i == n - 1) Kind.BACK_COVER else Kind.INTERIOR_COVER
                // Without numbers nothing holds its place in the pairs: it pairs like the rest.
                Cover.INNER, null -> null
            }
            kinds[i] = when {
                shapes.wide[i] || markedSpread(marks.getOrNull(i), a) -> cover ?: Kind.WIDE
                a > 0 && a < 0.4 * shapes.median -> Kind.TALL
                isTrailingTag(i, names, familyOf) -> Kind.TAG
                !mostlyNumbered -> cover ?: Kind.STORY
                i < firstAssigned -> Kind.FRONT_MATTER
                else -> Kind.EXTRA
            }
        }
        val pages = (0 until n).map { i ->
            val member = slotOf[i]
            val fam = familyOf[i]
            Page(
                kind = kinds[i]!!,
                family = fam,
                group = if (fam >= 0) families[fam].group else -1,
                number = member?.token?.value ?: -1,
                last = if (last[i] >= 0) last[i] else member?.token?.value ?: -1,
                aspect = aspects[i],
                dir = names[i].dir,
                twoPages = shapes.twoPages[i],
                full = shapes.wide[i] || markedSpread(marks.getOrNull(i), aspects[i]),
                doubles = doubles[i]
            )
        }
        return Analysis(pages, landscape)
    }

    /** True when [mark] makes a page of [aspect] (0 when unknown) a spread in one file: never one known not to be wider than tall. */
    private fun markedSpread(mark: Mark?, aspect: Double): Boolean = mark?.spread == true && (aspect == 0.0 || aspect > 1.0)

    /**
     * The scanner tag pages ([Kind.TAG]) that end the book of pages [paths], judged by name
     * alone: none unless a numbered page comes before them. Leaving them out moves no other page.
     */
    fun trailingTags(paths: List<String>): Set<Int> {
        val pages = classify(paths).pages
        var first = pages.size
        while (first > 0 && pages[first - 1].kind == Kind.TAG) first--
        if (first == pages.size || (0 until first).none { pages[it].family >= 0 }) return emptySet()
        return (first until pages.size).toSet()
    }

    /** True when page [i] is outside every family, named like a tag, with only such pages after it in its folder. */
    private fun isTrailingTag(i: Int, names: List<Name>, familyOf: IntArray): Boolean {
        if (!TAG.containsMatchIn(names[i].stem)) return false
        for (j in i + 1 until names.size) {
            if (names[j].dir != names[i].dir) break
            if (familyOf[j] >= 0) return false
        }
        return true
    }

    /**
     * Splits the numbers of [names] joined by a letter ([Name.split]) where, of those with the same
     * text before them, most are joined and the first number alone is not mostly distinct; one a
     * name at most, and none where another number is the page's. False when there are none.
     */
    private fun splitJoined(names: List<Name>): Boolean {
        if (names.none { n -> n.tokens.any { it.joinsTwo } }) return false
        val byKey = HashMap<String, MutableList<Token>>()
        for (name in names) for (i in name.tokens.indices) byKey.getOrPut(name.key(i)) { ArrayList() } += name.tokens[i]
        val apart = byKey.filterValues { f ->
            f.size >= 3 && f.count { it.joinsTwo } * 4 >= f.size * 3 && f.distinctBy { it.value }.size * 4 < f.size * 3
        }.keys
        if (apart.isEmpty()) return false
        val numbers = arrayOfNulls<Token>(names.size)
        for (f in families(names)) for (m in f.members) numbers[m.page] = m.token
        var any = false
        for ((page, name) in names.withIndex()) {
            val number = numbers[page]
            val i = name.tokens.indices.firstOrNull {
                val t = name.tokens[it]
                t.joinsTwo && (number == null || number === t) && name.key(it) in apart
            } ?: continue
            name.split(i)
            any = true
        }
        return any
    }

    /** Families of the page numbers in [names]: each name's leftmost number that numbers pages. */
    private fun families(names: List<Name>): List<Family> {
        val candidates = HashMap<String, MutableList<Pair<Int, Token>>>()
        for ((page, name) in names.withIndex()) {
            for (i in name.tokens.indices) candidates.getOrPut(name.key(i)) { ArrayList() } += page to name.tokens[i]
        }
        val qualifies = HashMap<String, Boolean>()
        fun qualifies(key: String): Boolean = qualifies.getOrPut(key) {
            val f = candidates[key].orEmpty()
            if (f.size < 3) return@getOrPut false
            val distinct = f.map { it.second.value to it.second.suffix }.toSet().size
            if (distinct * 4 < f.size * 3) return@getOrPut false
            val rising = f.zipWithNext().count { (a, b) -> b.second.value >= a.second.value }
            rising * 10 >= (f.size - 1) * 9
        }
        val byKey = LinkedHashMap<String, Family>()
        for ((page, name) in names.withIndex()) {
            val i = name.tokens.indices.firstOrNull { qualifies(name.key(it)) } ?: continue
            val key = name.key(i)
            val family = byKey.getOrPut(key) { Family(byKey.size, key) }
            family.members += Member(page, name.tokens[i], adjacentNext(name, i))
        }
        return byKey.values.toList()
    }

    /** Numbers families as one group when they read as one numbering (keys alike but for numbers, ranges rising). */
    private fun groupFamilies(families: List<Family>) {
        val lastOf = HashMap<String, Family>()
        var groups = 0
        for (f in families) {
            val masked = f.key.replace(DIGITS, "#")
            val prev = lastOf[masked]
            f.group = if (prev != null && prev.max < f.min) prev.group else groups++
            lastOf[masked] = f
        }
    }

    private fun classifyFamily(f: Family, names: List<Name>, shapes: Shapes, marks: List<Mark?>, kinds: Array<Kind?>, last: LongArray, doubles: BooleanArray) {
        val members = f.members
        val withNext = members.filter { it.next != null }
        val constSuffix = members.groupingBy { it.token.suffix }.eachCount()
            .filter { (s, c) -> s.isNotEmpty() && c * 2 >= members.size }.keys.firstOrNull()
        // Every page carries a second number: dual numbering, never spreads.
        val dual = withNext.size * 2 >= members.size
        val values = members.filter { it.next == null && (it.token.suffix.isEmpty() || it.token.suffix == constSuffix) }
            .mapTo(HashSet()) { it.token.value }
        val suffixed = members.count { it.token.suffix.isNotEmpty() && it.token.suffix != constSuffix }
        val m0 = members.minOf { it.token.value }
        val m0Count = members.count { it.token.value == m0 }
        val lastPage = members.last().page
        var frontSeen = false
        var storySeen = false
        for (member in members) {
            val page = member.page
            val t = member.token
            val a = shapes.aspects[page]
            val mark = marks.getOrNull(page)
            val ownSuffix = t.suffix.isNotEmpty() && t.suffix != constSuffix
            val b = member.next?.value
            val filenameSpread = !dual && b != null && b == t.value + 1 && t.value !in values && b !in values &&
                (t.value - 1 in values || b + 1 in values)
            val foldout = !dual && b != null && b - t.value in 2..3 && a >= (b - t.value + 1 - FOLDOUT_SLACK) * shapes.median &&
                (t.value - 1 in values || b + 1 in values) && members.none { it !== member && it.token.value in t.value..b }
            val keyword = COVER_WORD.containsMatchIn(names[page].stem)
            val blockCover = !storySeen && ((t.value == m0 && (ownSuffix || m0Count > 1)) || t.value == 0L || keyword || mark?.cover == Cover.FRONT)
            val marked = markedSpread(mark, a)
            val spread = when {
                // Called a cover: no spread of the story, whatever its name and shape.
                mark?.cover != null -> null
                filenameSpread -> if (a > 0 && a < 1.0) Kind.HALF_SPREAD else Kind.SPREAD
                foldout -> Kind.FOLDOUT
                (shapes.wide[page] || marked) && !blockCover -> if (t.value + 1 in values) Kind.WIDE else if (marked) Kind.SPREAD else Kind.SPREAD_WIDE
                else -> null
            }
            if (filenameSpread || foldout) last[page] = b!!
            else if (spread == Kind.SPREAD || spread == Kind.SPREAD_WIDE) last[page] = t.value + 1
            val kind = spread ?: when {
                blockCover -> if (frontSeen) Kind.VARIANT_COVER else Kind.FRONT_COVER.also { frontSeen = true }
                (keyword || mark?.cover == Cover.BACK) && page == lastPage -> Kind.BACK_COVER
                mark?.cover == Cover.INNER -> Kind.INNER_COVER
                keyword || mark?.cover != null -> Kind.INTERIOR_COVER
                ownSuffix && (t.value in values || suffixed * 2 < members.size) -> Kind.INSERTED.also { doubles[page] = t.value in values }
                else -> Kind.STORY
            }
            if (kind != Kind.FRONT_COVER && kind != Kind.VARIANT_COVER) storySeen = true
            kinds[page] = kind
        }
    }

    // ------------------------------------------------------------------ pair

    /** Breaks after which pairing keeps the parity it had, rather than starting over, but where one fills a screen ([Page.full]). */
    private val SOFT = setOf(Kind.INSERTED, Kind.INTERIOR_COVER, Kind.INNER_COVER)

    private fun soft(p: Page) = p.kind in SOFT && !p.full

    /**
     * A run of pages that may share screens: story pages, [numbered] or paired by position, or
     * [variants]. [soft]: right after a soft break, a run before it. [from]: the inner cover that
     * opened the numbering before it, -1 for none.
     */
    private class Segment(val pages: List<Int>, val numbered: Boolean, val group: Int, val soft: Boolean, val from: Int, val variants: Boolean)

    /**
     * The screens of a two-page reader: each a list of one or two page indices in reading
     * order, covering every page once, in order, but for those left out ([leftOut]).
     */
    fun pair(analysis: Analysis, options: Options = Options()): List<IntArray> = arranged(analysis, options, ::pairs)

    /**
     * The inserted pages paged reading leaves out ([InsertedPages.HIDE]): those of known size
     * beside a page of the same number, once both seams with the pages next to them were checked
     * and neither runs on ([Options.runsOn]); a wide page beside one is no half of its picture.
     */
    fun leftOut(analysis: Analysis, options: Options): Set<Int> {
        if (options.inserted != InsertedPages.HIDE) return emptySet()
        fun apart(i: Int) = i < 0 || i + 1 >= analysis.size || analysis.wide(i) || analysis.wide(i + 1) || options.runsOn.getOrNull(i) == false
        return analysis.pages.indices.filterTo(HashSet()) { i ->
            mayHide(analysis.pages[i]) && analysis.pages[i].aspect > 0 && i !in options.staying && apart(i - 1) && apart(i)
        }
    }

    /** The first pages of the seams that decide what [leftOut] leaves out: those on both sides of each page it may. */
    fun besideInserted(analysis: Analysis): Set<Int> {
        val out = HashSet<Int>()
        for ((i, p) in analysis.pages.withIndex()) if (mayHide(p)) {
            if (i > 0) out += i - 1
            if (i + 1 < analysis.size) out += i
        }
        return out
    }

    private fun mayHide(p: Page) = p.kind == Kind.INSERTED && p.doubles

    /** The screens [lay] makes of the pages as [Options.inserted] has them. */
    private fun arranged(analysis: Analysis, options: Options, lay: (Analysis, Options) -> List<IntArray>): List<IntArray> {
        if (options.inserted == InsertedPages.NORMAL) return lay(counted(analysis), options)
        val out = leftOut(analysis, options)
        if (out.isEmpty()) return lay(analysis, options)
        val shown = analysis.pages.indices.filter { it !in out }
        val at = IntArray(analysis.size) { -1 }.also { for ((k, i) in shown.withIndex()) it[i] = k }
        fun kept(pages: Set<Int>) = pages.mapNotNullTo(HashSet()) { p -> at.getOrNull(p)?.takeIf { it >= 0 } }
        val seams = shown.indices.map { k -> if (shown.getOrNull(k + 1) == shown[k] + 1) options.seams.getOrNull(shown[k]) else null }
        val of = options.copy(seams = seams, visited = kept(options.visited), alone = kept(options.alone), paired = kept(options.paired))
        return lay(Analysis(shown.map { analysis.pages[it] }, analysis.landscape), of).map { v -> IntArray(v.size) { shown[v[it]] } }
    }

    /**
     * [analysis] with each inserted page a story page counted after the one before it, a spread
     * by its last number: the pages after it in its group number one higher. The first page of a
     * number none has plain keeps it.
     */
    private fun counted(analysis: Analysis): Analysis {
        if (analysis.pages.none { it.kind == Kind.INSERTED }) return analysis
        val ahead = HashMap<Int, Long>()
        val before = HashMap<Int, Long>()
        return Analysis(
            analysis.pages.map { p ->
                if (p.group < 0 || p.number < 0) return@map p
                val inserted = p.kind == Kind.INSERTED
                if (inserted && before[p.group] == p.number) ahead.merge(p.group, 1L, Long::plus)
                before[p.group] = p.last
                val by = ahead[p.group] ?: 0L
                p.copy(kind = if (inserted) Kind.STORY else p.kind, number = p.number + by, last = p.last + by)
            },
            analysis.landscape
        )
    }

    private fun pairs(analysis: Analysis, options: Options): List<IntArray> {
        val pages = analysis.pages
        val forced = forcedPairs(pages.size, options)
        val fixed = if (opensPaired(analysis, options, forced)) forced + 0 else forced
        val out = ArrayList<IntArray>(pages.size)
        var at = 0
        // The pages before [until]: each alone but for the first screen's pair and those the reader chose.
        fun fill(until: Int) {
            while (at < until) {
                out += if (at in fixed) intArrayOf(at, at + 1).also { at += 2 } else intArrayOf(at++)
            }
        }
        if (analysis.landscape) {
            fill(pages.size)
            return out
        }
        val pairable = pairable(pages, options, fixed)
        if (options.pairVariants) for (i in pages.indices) if (pages[i].kind == Kind.VARIANT_COVER) pairable[i] = mayPair(i, pages, options, fixed)
        val segments = segments(pages, pairable, fixed)
        val sections = sections(pages)
        val votes = votes(pages, sections)
        var previousParity = -1
        var previousGroup = -2
        for (seg in segments) {
            fill(seg.pages.first())
            // Right after a pair the reader chose, a run starts on a left page.
            val anchored = seg.pages.first() - 2 in forced
            val pairs = if (seg.variants) {
                previousGroup = -2
                pairPositional(seg.pages, 0)
            } else if (seg.numbered) {
                val carried = when {
                    seg.soft && seg.group == previousGroup -> previousParity
                    seg.from >= 0 && pages[seg.from].group == seg.group -> parity(pages[seg.from].number)
                    else -> -1
                }
                val bySeams = if (!anchored) seamSide(numberedSeams(seg, pages, options)) else null
                val parity = if (anchored) parity(pages[seg.pages.first()].number)
                else bySeams ?: parityOf(seg, pages, votes[seg.group to sections[seg.pages.first()]], carried)
                previousParity = parity
                previousGroup = seg.group
                pairNumbered(seg.pages, pages, parity)
            } else {
                previousGroup = -2
                val offset = (if (!anchored) seamSide(positionalSeams(seg, options)) else null) ?: 0
                pairPositional(seg.pages, offset)
            }
            out += pairs
            at = seg.pages.last() + 1
        }
        fill(pages.size)
        return out
    }

    /**
     * The first pages of the pairs the reader chose ([Options.paired]) among [count] pages: each
     * with a next page, none overlapping the one before.
     */
    private fun forcedPairs(count: Int, options: Options): Set<Int> {
        if (options.paired.isEmpty()) return emptySet()
        val out = HashSet<Int>()
        for (p in options.paired.sorted()) if (p >= 0 && p + 1 < count && p - 1 !in out) out += p
        return out
    }

    /** Kinds that never share the first screen. */
    private val NEVER_FIRST_PAIR = setOf(Kind.SPREAD, Kind.HALF_SPREAD, Kind.SPREAD_WIDE, Kind.WIDE, Kind.FOLDOUT, Kind.TALL)

    /**
     * True when the first two pages share the first screen without [Options.coverAlone]: neither
     * a spread, wide or tall, in [Options.alone] or in a pair the reader chose ([forced]). Never
     * in a landscape book.
     */
    private fun opensPaired(analysis: Analysis, options: Options, forced: Set<Int>): Boolean =
        !options.coverAlone && !analysis.landscape && analysis.size >= 2 && 0 !in forced && 1 !in forced &&
            (0..1).all { it !in options.alone && !analysis.wide(it) && analysis.pages[it].kind !in NEVER_FIRST_PAIR }

    /**
     * Pages that pair within their run: story pages after the first page; never wide ones, nor
     * [Options.alone], nor those of a pair already made ([fixed], by first page).
     */
    private fun pairable(pages: List<Page>, options: Options, fixed: Set<Int>) = BooleanArray(pages.size) { i ->
        pages[i].kind == Kind.STORY && mayPair(i, pages, options, fixed)
    }

    /** True for page [i] after the first, not wide, nor in [Options.alone] or a pair already made ([fixed]). */
    private fun mayPair(i: Int, pages: List<Page>, options: Options, fixed: Set<Int>): Boolean =
        i > 0 && i !in fixed && i - 1 !in fixed && i !in options.alone && pages[i].aspect <= 1.0

    /**
     * The screens of a one-page reader: each page alone, but for two pages that may share
     * a screen whose seam matches ([Options.seams]), shown as one, first come first, and the
     * pairs the reader chose ([Options.paired]); none for a page left out ([leftOut]).
     */
    fun merge(analysis: Analysis, options: Options): List<IntArray> = arranged(analysis, options, ::merged)

    private fun merged(analysis: Analysis, options: Options): List<IntArray> {
        val pages = analysis.pages
        val forced = forcedPairs(pages.size, options)
        val bySeams = !analysis.landscape && options.seams.any { it?.match == true }
        if (!bySeams && forced.isEmpty()) return pages.indices.map { intArrayOf(it) }
        val pairable = pairable(pages, options, forced)
        val opens = opensPaired(analysis, options, forced)
        val out = ArrayList<IntArray>(pages.size)
        var i = 0
        while (i < pages.size) {
            val maySeam = i + 1 < pages.size && (if (i == 0) opens else pairable[i] && pairable[i + 1])
            val seam = bySeams && maySeam && pages[i].dir == pages[i + 1].dir && options.joins(i)
            if (i in forced || seam) {
                out += intArrayOf(i, i + 1)
                i += 2
            } else {
                out += intArrayOf(i++)
            }
        }
        return out
    }

    /** The screens of [views] (page indices in reading order) whose two pages are one picture, by their seam. */
    fun joined(views: List<IntArray>, options: Options): Set<Int> =
        views.indices.filterTo(HashSet()) { v -> views[v].size == 2 && views[v][1] == views[v][0] + 1 && options.joins(views[v][0]) }

    /** A seam that runs on: the side, 0 or 1, that puts its first page on the left, how sure it is, and whether the reader is [near] it. */
    private class SeamVote(val side: Int, val confidence: Double, val near: Boolean)

    /** Seams that run on between consecutive numbers of [seg], each voting the parity of its first page's number. */
    private fun numberedSeams(seg: Segment, pages: List<Page>, options: Options): List<SeamVote> =
        seg.pages.zipWithNext().mapNotNull { (a, b) ->
            val v = options.seams.getOrNull(a)
            if (v?.match == true && pages[b].number == pages[a].number + 1) {
                SeamVote(parity(pages[a].number), v.confidence, options.near(a))
            } else {
                null
            }
        }

    /** Seams that run on within [seg], each voting the offset that puts its first page on the left. */
    private fun positionalSeams(seg: Segment, options: Options): List<SeamVote> =
        seg.pages.withIndex().toList().dropLast(1).mapNotNull { (k, a) ->
            val v = options.seams.getOrNull(a)
            if (v?.match == true) SeamVote(k % 2, v.confidence, options.near(a)) else null
        }

    /**
     * The side seams settle: one with at least two matches and three times the other's, or
     * a lone [SpreadSeams.STRONG] match with none against it near the reader
     * ([Options.near]); null when they do not tell.
     */
    private fun seamSide(votes: List<SeamVote>): Int? {
        if (votes.isEmpty()) return null
        for (side in 0..1) {
            val mine = votes.filter { it.side == side }
            val other = votes.size - mine.size
            if (mine.size >= 2 && mine.size >= 3 * other) return side
            if (mine.size == 1 && other == 0 && mine[0].confidence >= SpreadSeams.STRONG && mine[0].near) return side
        }
        return null
    }

    /** Runs of pairable pages, broken by every other page, by those of a pair already made ([fixed]) and by a change of group, folder or kind. */
    private fun segments(pages: List<Page>, pairable: BooleanArray, fixed: Set<Int>): List<Segment> {
        val out = ArrayList<Segment>()
        var run = ArrayList<Int>()
        var soft = false
        var nextSoft = false
        var from = -1
        var nextFrom = -1
        fun close() {
            if (run.isEmpty()) return
            val numbered = run.all { pages[it].number >= 0 && pages[it].group >= 0 }
            out += Segment(run, numbered, pages[run[0]].group, soft, from, variants = pages[run[0]].kind == Kind.VARIANT_COVER)
            run = ArrayList()
        }
        for (i in pages.indices) {
            if (!pairable[i]) {
                val wasRun = run.isNotEmpty()
                close()
                // A soft break only carries parity on when nothing harder came between.
                nextSoft = soft(pages[i]) && (wasRun || nextSoft)
                nextFrom = when {
                    nextSoft || !soft(pages[i]) -> -1
                    nextFrom >= 0 -> nextFrom
                    pages[i].kind == Kind.INNER_COVER && i > 0 && i !in fixed && i - 1 !in fixed -> i
                    else -> -1
                }
                continue
            }
            val p = pages[i]
            val prev = run.lastOrNull()?.let { pages[it] }
            if (prev != null && (prev.group != p.group || prev.dir != p.dir || prev.kind != p.kind)) {
                close()
                nextSoft = false
            }
            if (run.isEmpty()) {
                soft = nextSoft
                from = nextFrom
                nextSoft = false
                nextFrom = -1
            }
            run += i
        }
        close()
        return out
    }

    /** A spread's say on which parity left pages have: [parity] with [weight], from the page numbered [at]. */
    private class Vote(val parity: Int, val weight: Int, val at: Long)

    private fun parity(number: Long): Int = Math.floorMod(number, 2L).toInt()

    /**
     * How many foldouts of an odd count of numbers come before each page in its group. Left
     * pages change parity over each, so votes on one side of it say nothing of the other.
     */
    private fun sections(pages: List<Page>): IntArray {
        val folded = HashMap<Int, Int>()
        return IntArray(pages.size) { i ->
            val p = pages[i]
            (folded[p.group] ?: 0).also { if (p.kind == Kind.FOLDOUT && p.covers % 2 == 1L) folded[p.group] = it + 1 }
        }
    }

    /**
     * The votes of every group's [sections]: filename spreads (strong when wide), wide spreads
     * (strong when as large as two pages) and foldouts, the page after one a left page too.
     */
    private fun votes(pages: List<Page>, sections: IntArray): Map<Pair<Int, Int>, List<Vote>> {
        val out = HashMap<Pair<Int, Int>, MutableList<Vote>>()
        for ((i, p) in pages.withIndex()) {
            if (p.group < 0 || p.number < 0) continue
            val weight = when (p.kind) {
                Kind.SPREAD -> 3
                Kind.SPREAD_WIDE -> if (p.twoPages) 3 else 2
                Kind.FOLDOUT -> 2
                Kind.HALF_SPREAD -> 1
                else -> continue
            }
            fun vote(section: Int, number: Long) {
                out.getOrPut(p.group to section) { ArrayList() } += Vote(parity(number), weight, number)
            }
            vote(sections[i], p.number)
            if (p.kind == Kind.FOLDOUT && p.covers % 2 == 1L) vote(sections[i] + 1, p.last + 1)
        }
        return out
    }

    /**
     * The parity of left pages in [seg]: the votes' when one side has at least twice the
     * weight, the nearest vote's when they conflict, else [carried] from a soft break, else
     * the segment's first page is a left page.
     */
    private fun parityOf(seg: Segment, pages: List<Page>, votes: List<Vote>?, carried: Int): Int {
        val first = pages[seg.pages.first()].number
        if (!votes.isNullOrEmpty()) {
            val odd = votes.filter { it.parity == 1 }.sumOf { it.weight }
            val even = votes.filter { it.parity == 0 }.sumOf { it.weight }
            if (odd >= 2 * even) return 1
            if (even >= 2 * odd) return 0
            return votes.minByOrNull { Math.abs(it.at - first) }!!.parity
        }
        if (carried >= 0) return carried
        return parity(first)
    }

    /** Pairs consecutive numbers whose first has [parity]; gaps and the odd one out stand alone. */
    private fun pairNumbered(seg: List<Int>, pages: List<Page>, parity: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        var i = 0
        while (i < seg.size) {
            val p = pages[seg[i]]
            val q = seg.getOrNull(i + 1)?.let { pages[it] }
            if (q != null && q.number == p.number + 1 && Math.floorMod(p.number - parity, 2L) == 0L) {
                out += intArrayOf(seg[i], seg[i + 1])
                i += 2
            } else {
                out += intArrayOf(seg[i])
                i++
            }
        }
        return out
    }

    /** Pairs by position, after [offset] pages shown alone. */
    private fun pairPositional(seg: List<Int>, offset: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        val lead = minOf(offset, seg.size)
        for (i in 0 until lead) out += intArrayOf(seg[i])
        seg.drop(lead).chunked(2).forEach { out += it.toIntArray() }
        return out
    }
}
