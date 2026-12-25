package minty.emanata.ui

import minty.emanata.reader.Half
import java.util.TreeSet

/** What the reader did that its model does not allow. */
internal class Wrong(message: String) : AssertionError(message)

/** Page [page] of book [book] of the shelf, or one [half] of it. */
internal data class Cell(val book: Int, val page: Int, val half: Half = Half.WHOLE) {
    override fun toString() = "$book:$page" + when (half) {
        Half.WHOLE -> ""
        Half.LEFT -> "L"
        Half.RIGHT -> "R"
    }
}

/**
 * The reader as it is seen: book [book], the [items] it is laid out in, which [item] shows and with it
 * the page [read], the one its indicator names, by its number or the one of its screen ([screens]). [cells] are the
 * pages drawn on the screen, in reading order; one that [pans] may move before the reader turns it. A strip's [rows]
 * tell where its cells lie, and it is [atEnd] when it goes no further down.
 */
internal class Seen(
    val book: Int, val paged: Boolean, val rtl: Boolean, val upright: Boolean, val items: List<List<Cell>>, val item: Int,
    val cells: List<Cell>, val read: Int, val pans: Boolean, val screens: Boolean = false,
    val rows: List<IntRange> = emptyList(), val height: Int = 0, val atEnd: Boolean = false
) {
    val last: Boolean get() = item == items.size - 1

    /** What a strip scrolled [on] or back is read at: its first page whole on the screen, or the first there; the last one once at the very end. */
    fun ruled(on: Boolean): Cell =
        if (on && atEnd) cells.last() else cells[rows.indexOfFirst { it.first >= 0 && it.last <= height }.coerceAtLeast(0)]

    override fun toString() = "book $book ${if (!paged) "strip" else if (upright) "up" else if (rtl) "rtl" else "ltr"} item $item of $items shows $cells, reads $read"
}

/** What a reader of [case] must show, worked out from the docs alone: which pages, in which mode and direction, and where each book was left. */
internal class ReadingModel(val case: ReadingCase) {
    val shelf = case.shelf
    var c = case.choices
    var folderDir: Kept? = null
    val own = shelf.map { b -> b.own?.let { Kept(it) } }.toTypedArray()

    /** Books kept as strips for themselves, as continuous was picked for all while their contents say right to left. */
    val strip = BooleanArray(shelf.size)

    /** Continuous was picked since the book opened, or Auto while it showed so, and nothing else since. */
    var picked = false
    val firstAlone = arrayOfNulls<Boolean>(shelf.size)
    val hidden = shelf.map { TreeSet<Int>() }
    val marks = shelf.map { TreeSet<Int>() }

    /** Books with pages shown alone or paired by hand: how the others pair is not judged. */
    val chosen = BooleanArray(shelf.size)

    /** The layout kept for the folder ("Apply to: This folder"), or null; of [Choices], what the reader sheet groups as layout. */
    var frozen: Choices? = null

    /** The layout the open book goes by: the folder's, unless it keeps a direction of its own, else the settings'. */
    val layout: Choices get() = frozen?.takeIf { own[book] == null } ?: c

    /** Changes the layout as the reader sheet does: for the folder when it keeps one, else for all books. */
    fun pick(change: Choices.() -> Choices) {
        val folder = frozen
        if (folder != null && own[book] == null) frozen = folder.change() else c = c.change()
    }

    /** Where each book was left: a page, [END], or null when never opened. */
    val place = arrayOfNulls<Int>(shelf.size)
    val finished = BooleanArray(shelf.size)
    val again = BooleanArray(shelf.size)

    var book = case.first

    /** The page read, and the half of it: what every change of the layout must keep on screen. */
    var page = 0
    var half = Half.WHOLE
    var second = false

    /** The page gone to where the layout leaves it out, an inserted one: [page] shows in its place until a layout shows it. */
    var leftOut: Int? = null

    /** The device is held in landscape. */
    var held = false

    /** The orientation picked: system, portrait or landscape. */
    var lock = "system"
    val landscape: Boolean get() = if (lock == "system") held else lock == "landscape"

    /** Turned back to from the next book: its last page counts as read once come to again. */
    var landed = false

    /** The end card waits, as the last page was turned back to, until it is turned past or come to again. */
    var cardWaits = false

    /** The last page was turned past with the next book not opening by itself, which shows the end card; null when it may have moved only. */
    var asked: Boolean? = false
    var backs = 0
    var backAt = 0L

    /** False once anything but a back came after the last one. */
    var backsSure = false

    /** How a book of tall pages is seen to read: its direction, and paged or not. */
    var wildDir = "ltr"
    var wildPaged = true

    /** Read on into in the strip of a book of tall pages, it stays one though it would page by itself. */
    var carried = false
    private val wild get() = wild(book) || carried

    /** Mostly tall pages show of book [b]. */
    fun wild(b: Int = book): Boolean {
        if (MadeBook(shown(b).map { shelf[b].pages[it] }).wild) everWild[b] = true
        return everWild[b]
    }

    /** Books that showed mostly tall pages once: what was answered or found then is kept. */
    private val everWild = BooleanArray(shelf.size)

    fun loose() = shelf[book].loose || wild

    /** The direction set for the open book or its folder, as it reads now. */
    fun kept(): Kept? = (own[book] ?: folderDir)?.shownIn(layout.mode)

    /** The open book reads as a strip against its contents. */
    private fun staysStrip(): Boolean {
        if (kept() != null || layout !== c) return false
        if (picked && c.mode == ReaderModes.CONTINUOUS && c.detect && shelf[book].manga) strip[book] = true
        return strip[book]
    }

    fun dir(): String {
        if (wild) return wildDir
        kept()?.let { return it.dir }
        // Continuous kept for the folder reads top to bottom, whatever the book's contents tell.
        if (staysStrip() || layout !== c && layout.mode == ReaderModes.CONTINUOUS) return "ttb"
        return if (c.detect && shelf[book].manga) "rtl" else if (layout.mode == ReaderModes.PAGED) c.before ?: c.dir else c.dir
    }

    fun paged(): Boolean = if (wild) wildPaged else dir() != "ttb" || layout.mode == ReaderModes.PAGED && !staysStrip()

    /** Direction [to] is picked in the sheet, or Auto when null. */
    fun turn(to: String?) {
        if (to != null && kept()?.dir == to) return
        if (to == "ltr" || to == "rtl") {
            strip[book] = false
            picked = false
            if (layout !== c) frozen = frozen!!.copy(mode = ReaderModes.PAGED)
        }
        if (to == null && kept()?.dir == "ttb" && layout.mode == ReaderModes.CONTINUOUS) picked = true
        if (own[book] != null) own[book] = to?.let { Kept(it) } else folderDir = to?.let { Kept(it) }
    }

    /** [mode] is picked in the sheet. */
    fun flow(mode: String) {
        picked = mode == ReaderModes.CONTINUOUS
        if (!picked) strip[book] = false
        kept()?.picked(mode)?.let { if (own[book] != null) own[book] = it else folderDir = it }
        if (layout !== c) frozen = frozen!!.copy(mode = mode) else c = c.inMode(mode)
    }
    fun sideways() = dir() != "ttb"
    fun pairs() = paged() && sideways() && (layout.twoPage == "on" || layout.twoPage == "landscape" && landscape)

    /** The pages of book [b] shown, in order. */
    fun shown(b: Int = book): List<Int> {
        val pages = shelf[b].pages
        val tags = if (c.hideTags && pages.count { !it.tag } >= 3) pages.indices.filter { pages[it].tag } else emptyList()
        return pages.indices.filter { it !in hidden[b] && it !in tags }.ifEmpty { pages.indices.toList() }
    }

    /** The pages of book [b] not hidden by hand: as the library counts them. */
    fun counted(b: Int): List<Int> = shelf[b].pages.indices.filter { it !in hidden[b] }

    fun onePage() = shown().size == 1
    fun advances() = book + 1 < shelf.size && (c.autoNext || onePage())

    /** Where book [b] opens by itself. */
    fun opensAt(b: Int): Int {
        val shown = shown(b)
        val at = place[b]
        return if (at == null || at == END || c.resume == "no" || finished[b] && !again[b] || at !in shown) shown.first() else at
    }

    /** A page mostly wide: pages show one at a time and none is split. */
    fun mostlyWide(b: Int = book): Boolean {
        val pages = shown(b).map { shelf[b].pages[it] }
        val known = pages.filter { it.decodes }
        return known.isNotEmpty() && known.size >= minOf(pages.size, 5) && known.count { it.wide } * 10 >= known.size * 6
    }

    fun tall(page: Int, b: Int = book) = shelf[b].pages[page].let { it.decodes && it.tall }
    fun wide(page: Int, b: Int = book) = shelf[b].pages[page].let { it.decodes && it.wide }

    /** The items the open book is laid out in with one page a screen. */
    fun singles(): List<List<Cell>> {
        val halves = if (dir() == "rtl") listOf(Half.RIGHT, Half.LEFT) else listOf(Half.LEFT, Half.RIGHT)
        val splits = paged() && sideways() && layout.split && !mostlyWide()
        return shown().flatMapIndexed { i, p ->
            // The page numbered 0 is a cover, where there are enough to tell that they are numbered.
            val cover = shelf[book].pages[p].let { of -> of.file.startsWith("p000") && shown().count { shelf[book].pages[it].folder == of.folder } >= 3 }
            if (splits && i > 0 && wide(p) && !cover) halves.map { listOf(Cell(book, p, it)) } else listOf(listOf(Cell(book, p)))
        }
    }

    /** Hides [page] of the open book: a bookmark on it goes to the next page. */
    fun hide(page: Int) {
        hidden[book] += page
        val counted = counted(book)
        if (marks[book].remove(page)) marks[book] += counted.firstOrNull { it > page } ?: counted.last()
        anew()
    }

    /** The book opens, or opens again; [atEnd] when turned back to from the next one. */
    fun anew(atEnd: Boolean = false) {
        landed = atEnd
        cardWaits = atEnd
        asked = false
        picked = false
    }

    /** Leaves the open book as [seen]. */
    fun leave(seen: Seen) {
        place[book] = if (seen.last) END else seen.read
        again[book] = !seen.last && finished[book] && seen.read != shown().first()
    }

    companion object {
        const val END = -1
    }
}
