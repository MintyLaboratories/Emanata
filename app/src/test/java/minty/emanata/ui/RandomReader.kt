package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.BookId
import minty.emanata.data.FolderLayout
import minty.emanata.data.InsertedPages
import minty.emanata.data.Library
import minty.emanata.data.PageAction
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.SpreadDisplay
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Half
import minty.emanata.reader.SyntheticArt
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import kotlin.math.abs

/** Runs [case] on a real reader in [dir], checking each step against the model; [run] throws [Wrong] at the first step the two disagree on. */
internal class RandomReader(private val context: Application, private val dir: File, private val case: ReadingCase) {

    /** What each step showed. */
    val log = ArrayList<String>()

    /** The page the last step was sent to by its number, though it may share the screen; null for none. */
    private var aimed: Int? = null

    private val model = ReadingModel(case)
    private val prefs = Prefs(context)
    private val library = Library(context)
    private lateinit var files: List<File>
    private lateinit var ids: List<BookId>
    private lateinit var controller: ActivityController<ViewerActivity>
    private val viewer: ViewerActivity get() = controller.get()

    /** The intent the reader was started with, as the system keeps it for a reader made again. */
    private lateinit var started: Intent
    private lateinit var seen: Seen

    /** The orientation the reader last asked for. */
    private var asked = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    /** What failed on any thread: coroutines hand it to the thread, not to the looper. */
    @Volatile
    private var crash: Throwable? = null

    fun run() {
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        val mine = Thread.currentThread().uncaughtExceptionHandler
        val catch = Thread.UncaughtExceptionHandler { _, e -> crash = e }
        Thread.setDefaultUncaughtExceptionHandler(catch)
        Thread.currentThread().uncaughtExceptionHandler = catch
        try {
            prepare()
            model.page = model.opensAt(model.book)
            launch(case.first)
            settle()
            answerResume(resume = true)
            check(moved = true)
            log += "opened: $seen"
            for ((i, step) in case.steps.withIndex()) {
                log += "${i + 1}. $step"
                val moved = take(step)
                if (step !is Step.Turn) model.backsSure = false
                check(moved)
                log += "   $seen"
            }
            close()
        } finally {
            runCatching { if (::controller.isInitialized && !viewer.isDestroyed) controller.pause().stop().destroy() }
            RuntimeEnvironment.setQualifiers("+port")
            // Dialogs shown are kept, and their readers with them.
            ShadowDialog.reset()
            Thread.setDefaultUncaughtExceptionHandler(handler)
            Thread.currentThread().uncaughtExceptionHandler = mine
        }
        crash?.let { throw Wrong("crashed: ${it.stackTraceToString()}") }
    }

    // ------------------------------------------------------------------ the shelf

    private fun prepare() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        RuntimeEnvironment.setQualifiers("+port")
        files = case.shelf.mapIndexed { b, book ->
            val pages = book.pages.mapIndexed { p, page -> Fixtures.entry(page.name, if (page.decodes) encoded(b, p) else byteArrayOf(0)) }
            val info = if (book.manga) listOf(Fixtures.entry("ComicInfo.xml", "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray())) else emptyList()
            // Unlike any other case's, so nothing kept for that one is this one's.
            val salt = Fixtures.entry("salt.txt", "${dir.name} $b".toByteArray())
            val entries = (pages + info + salt).toTypedArray()
            if (book.solid) Fixtures.solidSevenZip(File(dir, "book$b.cb7"), *entries) else Fixtures.zip(File(dir, "book$b.cbz"), *entries)
        }
        ids = files.map { bookId(it) }
        case.shelf.forEachIndexed { b, book -> book.own?.let { library.setBookLayout(ref(files[b]), FolderLayout.Direction(it)) } }
        // One page after another is asked for as fast as the test turns them.
        prefs.volumeKeys = true
        prefs.suggestRepack = false
        for (key in ReadingCase.SETTINGS) store(key)
        prefs.resumeMode = ResumeMode.of(model.c.resume)
    }

    /** Stores the model's value of setting [key]. */
    private fun store(key: String) {
        val c = model.c
        when (key) {
            "mode" -> prefs.pageMode = c.mode
            "dir" -> prefs.readingDir = c.dir
            "twoPage" -> prefs.twoPage = TwoPage.of(c.twoPage)
            "split" -> prefs.spreads = if (c.split) SpreadDisplay.SPLIT else SpreadDisplay.MERGE
            "firstAlone" -> prefs.coverAlone = c.firstAlone
            "autoNext" -> prefs.autoNext = c.autoNext
            "hideTags" -> prefs.hideScannerTags = c.hideTags
            "detect" -> prefs.detectDirection = c.detect
            "backs" -> prefs.prevChapterBacks = c.backs
            "widePages" -> prefs.widePages = WidePages.of(c.widePages)
            "fit" -> prefs.fit = c.fit
            "crop" -> prefs.autoCrop = c.crop
            "gap" -> prefs.pageSpacing = c.gap
            "inserted" -> prefs.insertedPages = InsertedPages.of(c.inserted)
            "fronts" -> prefs.coverFronts = c.fronts
            "join" -> prefs.joinSpreads = c.join
        }
    }

    /** Each page its own color, so what is on the screen tells which it is. */
    private fun color(book: Int, page: Int) = Color.rgb(40 + 55 * book, 20 + 15 * page, 200 - 12 * page)

    /** The right half of a wide page is of another tone than its left: too near to it to be taken for a border. */
    private fun rightTone(color: Int) = Color.rgb(Color.red(color) + TONE, Color.green(color), Color.blue(color))

    /** Page [p] of book [b], encoded: its color, and with art a picture down both edges, going on from the page before or into the next. */
    private fun encoded(b: Int, p: Int): ByteArray {
        val pages = case.shelf[b].pages
        val page = pages[p]
        // Each picture lies across the gutter between two pages; one that does not join has its own on either side of it.
        val left = if (!page.art) 0L else if (p > 0 && pages[p - 1].joins) 100L * b + p else 10_000L + 100 * b + p
        val right = if (!page.art) 0L else if (page.joins) 100L * b + p + 1 else 20_000L + 100 * b + p
        return images.getOrPut(listOf(page.width, page.height, color(b, p), left, right)) {
            val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888).apply { eraseColor(color(b, p)) }
            if (page.wide) {
                val half = page.width - page.width / 2
                bitmap.setPixels(IntArray(half * page.height) { rightTone(color(b, p)) }, 0, half, page.width / 2, 0, half, page.height)
            }
            if (page.art) {
                fun strip(seed: Long, from: Int) = SyntheticArt.columns(pictures.getOrPut(seed) { SyntheticArt.art(2 * EDGE, page.height, seed) }, 2 * EDGE, from, from + EDGE)
                bitmap.setPixels(strip(left, EDGE), 0, EDGE, 0, 0, EDGE, page.height)
                bitmap.setPixels(strip(right, 0), 0, EDGE, page.width - EDGE, 0, EDGE, page.height)
            }
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }

    // ------------------------------------------------------------------ the reader

    private fun launch(book: Int) {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, files[book].absolutePath)
        started = Intent(intent)
        controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        model.anew()
        model.backs = 0
        model.carried = false
        // A lock is the open reader's alone.
        model.lock = "system"
        aimed = model.page
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun pager(): ViewPager2 = viewer.findViewById(R.id.viewer_pager)

    private fun strip(): RecyclerView = viewer.findViewById(R.id.viewer_vertical)

    private fun seek(): SeekBar = viewer.findViewById(R.id.viewer_seek)

    /** Waits until all that is under way is done: books opening, pages decoding, the pager and glides coming to rest, the screen turning. */
    private fun settle() {
        var still = 0
        idleUntil("the reader at rest", step = {
            pass(20)
            crash?.let { throw Wrong("crashed: ${it.stackTraceToString()}") }
            system()
            answerTall()
        }) {
            val rest = viewer.isFinishing || viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE &&
                viewer.openSettled() && viewer.scansStarted && viewer.pageAdapter?.measures == 0 &&
                pager().scrollState == ViewPager2.SCROLL_STATE_IDLE && strip().scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                images().none { it.flinging }
            still = if (rest) still + 1 else 0
            still >= 3
        }
    }

    /** Answers whether a book of tall pages reads as a strip, when asked: now yes, now no. */
    private fun answerTall() {
        val dialog = latestDialogOrNullOf(viewer) as? AlertDialog ?: return
        if (!dialog.isShowing || dialog.findViewById<TextView>(android.R.id.message)?.text != viewer.getString(R.string.tall_strip_ask)) return
        dialog.getButton(if (log.size % 4 < 2) AlertDialog.BUTTON_POSITIVE else AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    /** What the system does for the reader: opens the books it asks for in it, and turns the screen as it asks or as the device is held. */
    private fun system() {
        while (true) {
            val intent = shadowOf(viewer).nextStartedActivity ?: break
            if (intent.component?.className == ViewerActivity::class.java.name) controller.pause().newIntent(intent).resume()
        }
        val now = viewer.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val wanted = when (viewer.requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED -> model.held
            ActivityInfo.SCREEN_ORIENTATION_LOCKED -> now
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT -> false
            else -> true
        }
        if (viewer.requestedOrientation != asked) {
            asked = viewer.requestedOrientation
            // The reader waits to see whether the screen turns.
            if (wanted == now) pass(1_500)
        }
        if (wanted == now) return
        RuntimeEnvironment.setQualifiers(if (wanted) "+land" else "+port")
        controller.configurationChange()
    }

    private fun images(): List<ZoomImageView> {
        val list = if (pager().visibility == View.VISIBLE) pager().getChildAt(0) as RecyclerView else strip()
        return (0 until list.childCount).flatMap { (list.getChildViewHolder(list.getChildAt(it)) as? PageAdapter.PageHolder)?.images.orEmpty() }
    }

    /** The item [position] of the pager as it lies there. */
    private fun holder(position: Int): PageAdapter.PageHolder =
        (pager().getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(position) as? PageAdapter.PageHolder ?: throw Wrong("nothing at item $position")

    // ------------------------------------------------------------------ what is seen

    private fun need(ok: Boolean, what: () -> String) {
        if (!ok) throw Wrong(what())
    }

    /** The page [image] shows, and which half of it, told by its color or by the name on its error page. */
    private fun pictured(image: ZoomImageView, where: String): Cell {
        when (val d = image.drawable) {
            null -> throw Wrong("blank page at $where")
            is ErrorPageDrawable -> {
                val name = nameOn(d)
                return Cell(model.book, case.shelf[model.book].pages.indexOfFirst { it.name == name })
            }
            is BitmapDrawable -> {
                val bitmap = d.bitmap
                // To either side of the middle, where a wide page changes its tone.
                val left = bitmap.getPixel(bitmap.width * 2 / 5, bitmap.height / 2)
                val right = bitmap.getPixel(bitmap.width * 3 / 5, bitmap.height / 2)
                fun like(c: Int, e: Int) = abs(Color.red(c) - Color.red(e)) < 5 && abs(Color.green(c) - Color.green(e)) < 5 && abs(Color.blue(c) - Color.blue(e)) < 5
                for ((b, book) in case.shelf.withIndex()) for ((p, page) in book.pages.withIndex()) {
                    val e = color(b, p)
                    if (like(left, e) && like(right, e)) return Cell(b, p, if (page.wide) Half.LEFT else Half.WHOLE)
                    if (!page.wide) continue
                    if (like(left, e) && like(right, rightTone(e))) return Cell(b, p)
                    if (like(left, rightTone(e)) && like(right, rightTone(e))) return Cell(b, p, Half.RIGHT)
                }
                throw Wrong("a page of no book at $where: ${Integer.toHexString(left)}, ${Integer.toHexString(right)}")
            }
            else -> throw Wrong("no page at $where: $d")
        }
    }

    /** The page an error page names. */
    private fun nameOn(d: ErrorPageDrawable) = d.layouts[1].text.toString()

    private fun observe(): Seen {
        need(!viewer.isFinishing) { "the reader closed" }
        val book = files.indexOfFirst { it.absolutePath == viewer.intent.getStringExtra(ViewerActivity.EXTRA_PATH) }
        need(book == model.book) { "book $book is open, not ${model.book}" }
        need(viewer.supportActionBar?.title.toString() == "book$book") { "the title is ${viewer.supportActionBar?.title}" }
        val shown = model.shown()
        val (number, total) = numbers(viewer.findViewById<TextView>(R.id.viewer_page_text).text.toString())
        val paged = pager().visibility == View.VISIBLE
        if (model.wild(book) || model.carried) {
            model.wildPaged = paged
            model.wildDir = if (!paged || pager().orientation == ViewPager2.ORIENTATION_VERTICAL) "ttb" else if (pager().layoutDirection == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"
        }
        need(paged == model.paged()) { if (paged) "paged, not a strip" else "a strip, not paged" }
        return if (paged) observePaged(book, shown, number, total) else observeStrip(book, shown, number, total)
    }

    private fun numbers(text: String): Pair<Int, Int> =
        Regex("\\d+").findAll(text).map { it.value.toInt() }.toList().let { if (it.size == 2) it[0] to it[1] else throw Wrong("the indicator says '$text'") }

    private fun observePaged(book: Int, shown: List<Int>, number: Int, total: Int): Seen {
        val pager = pager()
        val upright = pager.orientation == ViewPager2.ORIENTATION_VERTICAL
        val rtl = pager.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val dir = if (upright) "ttb" else if (rtl) "rtl" else "ltr"
        need(dir == model.dir()) { "reads $dir, not ${model.dir()}" }
        val layout = ViewerActivity::class.java.getDeclaredField("layout").apply { isAccessible = true }.get(viewer) as PageLayout
        fun onScreen(item: Int) = layout.parts(item, shown.size).map { part -> part?.let { Cell(book, shown[it.page], it.half) } }
        fun inOrder(cells: List<Cell?>) = cells.filterNotNull().let { if (rtl) it.reversed() else it }
        val laid = List(layout.itemCount(shown.size)) { inOrder(onScreen(it)) }
        // A cover shown by its front alone has no other half.
        val both = laid.flatten().groupingBy { it.page }.eachCount()
        val items = laid.map { cells -> cells.map { if (model.c.fronts && both[it.page] == 1) it.copy(half = Half.WHOLE) else it } }

        val item = pager.currentItem
        need(pager.adapter?.itemCount == items.size) { "${pager.adapter?.itemCount} items for $items" }
        need(item in items.indices) { "item $item of ${items.size}" }
        val holder = holder(item)
        val at = IntArray(2)
        holder.itemView.getLocationInWindow(at)
        val edge = IntArray(2)
        pager.getLocationInWindow(edge)
        need(at.contentEquals(edge)) { "item $item lies at ${at.toList()} in a pager at ${edge.toList()}" }
        for ((slot, cell) in onScreen(item).withIndex()) {
            val image = holder.images.getOrNull(slot)
            if (cell == null) {
                need(image?.drawable == null || image.visibility != View.VISIBLE) { "a page in the empty slot $slot of item $item" }
                continue
            }
            val pictured = pictured(image ?: throw Wrong("no slot $slot in item $item"), "item $item")
            need(pictured == cell || image.drawable is ErrorPageDrawable && pictured.page == cell.page) { "item $item shows $pictured for $cell" }
        }
        // Pages split in two, or left out one page a screen: screens are numbered instead.
        val halved = items.any { cells -> cells.any { it.half != Half.WHOLE } }
        val screens = total == items.size && (halved || total != shown.size)
        need(if (screens) number == item + 1 else total == shown.size && number in 1..total) { "the indicator says $number / $total at item $item of ${items.size}, ${shown.size} pages" }
        val read = if (screens) items[item].first().page else shown[number - 1]
        need(seek().max == items.size - 1 && seek().progress == item) { "the seek bar is at ${seek().progress} of ${seek().max} at item $item of ${items.size}" }
        return Seen(book, true, rtl, upright, items, item, items[item], read, holder.images.any { pans(it, upright, holder.joined) }, screens)
    }

    /** True when a drag across the pager may move the page of [image], or the two [joined], first: larger than the view that way, or drawn turned and larger at all. */
    private fun pans(image: ZoomImageView, upright: Boolean, joined: Boolean): Boolean {
        val d = image.drawable?.takeIf { image.visibility == View.VISIBLE } ?: return false
        val w = image.width.toFloat() / d.intrinsicWidth / if (joined) 2 else 1
        val h = image.height.toFloat() / d.intrinsicHeight
        val along = image.fitMode == ZoomImageView.FitMode.WIDTH && w > h * 1.001f
        val across = image.fitMode == ZoomImageView.FitMode.HEIGHT && h > w * 1.001f
        return if (image.isZoomed) true else if (image.turn != 0) along || across else if (upright) along else across
    }

    private fun observeStrip(book: Int, shown: List<Int>, number: Int, total: Int): Seen {
        val strip = strip()
        need(total == shown.size && number in 1..total) { "the indicator says $number / $total of ${shown.size} pages" }
        need(seek().max == shown.size - 1 && seek().progress == number - 1) { "the seek bar is at ${seek().progress} of ${seek().max} at page $number" }
        val rows = (0 until strip.childCount).map { strip.getChildAt(it) }.filter { it.bottom > 0 && it.top < strip.height }
        need(rows.isNotEmpty()) { "a blank strip" }
        need(rows.first().top <= 0) { "a gap of ${rows.first().top} above the strip" }
        need(rows.last().bottom >= strip.height || !strip.canScrollVertically(1)) { "a gap below the strip" }
        for ((a, b) in rows.zipWithNext()) {
            need(strip.getChildAdapterPosition(b) == strip.getChildAdapterPosition(a) + 1 && b.top == a.bottom) { "a gap in the strip" }
        }
        val images = rows.map { (strip.getChildViewHolder(it) as PageAdapter.PageHolder).images[0] }
        val cells = images.mapIndexed { i, image -> pictured(image, "strip item ${strip.getChildAdapterPosition(rows[i])}") }.toMutableList()
        // An error page names its page only: its book is that of the page beside it.
        for ((i, image) in images.withIndex()) {
            val name = (image.drawable as? ErrorPageDrawable)?.let(::nameOn) ?: continue
            val all = listOf(book, book - 1, book + 1).filter { it in case.shelf.indices }
                .flatMap { b -> case.shelf[b].pages.indices.filter { case.shelf[b].pages[it].let { p -> p.name == name && !p.decodes } }.map { Cell(b, it) } }
            cells[i] = all.firstOrNull { c ->
                (i == 0 || follows(cells[i - 1], c)) && (i == cells.size - 1 || images[i + 1].drawable is ErrorPageDrawable || follows(c, cells[i + 1]))
            } ?: throw Wrong("an error page out of place: $name")
        }
        for ((a, b) in cells.zipWithNext()) need(follows(a, b)) { "$b comes after $a: $cells" }
        need(cells.all { it.half == Half.WHOLE }) { "half a page in the strip: $cells" }
        return Seen(
            book, false, false, true, shown.map { listOf(Cell(book, it)) }, number - 1, cells, shown[number - 1], true,
            rows = rows.map { it.top..it.bottom }, height = strip.height, atEnd = !strip.canScrollVertically(1)
        )
    }

    /** True when page [b] is the one read after [a]. */
    private fun follows(a: Cell, b: Cell): Boolean {
        val shown = model.shown(a.book)
        return if (a.book == b.book) shown.indexOf(b.page) == shown.indexOf(a.page) + 1
        else b.book == a.book + 1 && a.page == shown.last() && b.page == model.shown(b.book).first()
    }

    /**
     * Sees what the reader shows and checks it: the page read is on screen, and where one page shows at a time,
     * it is the one the reader has. [moved]: the last step went to a page, which is the one read from now on.
     */
    private fun check(moved: Boolean) {
        val s = observe()
        // Scrolled back up a strip to the book read past, the next one's first page stays the one read.
        val past = !s.paged && s.cells.all { it.book == model.book - 1 } && s.read == model.shown().first()
        val open = if (past) listOf(Cell(s.book, s.read)) else s.cells.filter { it.book == model.book }

        need(open.any { it.page == s.read }) { "the indicator names page ${s.read}, on screen are ${s.cells}" }
        model.page = model.leftOut?.takeIf { p -> open.any { it.page == p } } ?: standing(model.page, s)
        need(open.any { it.page == model.page }) { "page ${model.page} is not on screen: $s" }
        if (!moved && s.items.all { it.size == 1 }) need(s.read == model.page) { "page ${s.read} is read, not ${model.page}: $s" }
        val half = s.cells.singleOrNull()?.half ?: Half.WHOLE
        val second = half == (if (s.rtl) Half.LEFT else Half.RIGHT)
        if (!moved && s.cells.singleOrNull()?.page == model.page && half != Half.WHOLE && model.half != Half.WHOLE) {
            // The half on screen stays, whichever way it reads now; shown whole in between, the first or the second is come back to.
            if (seen.cells.singleOrNull()?.half == model.half) need(half == model.half) { "the $half half shows, not the ${model.half} one" }
            else need(second == model.second) { "the $half half shows, not the ${if (model.second) "second" else "first"} one" }
        }
        checkItems(s)
        checkPart(s)
        if (moved || s.read == model.page && half != Half.WHOLE) {
            model.half = half
            model.second = second
        }
        if (moved) {
            model.page = aimed?.let { standing(it, s) } ?: s.read
            model.leftOut = aimed?.takeIf { it != model.page }
        }
        aimed = null
        if (!s.last) model.landed = false
        if (s.last && !model.landed) model.finished[model.book] = true
        val b = model.book
        need(library.isRead(ids[b]) || !model.finished[b]) { "at its end, book $b is not marked read" }
        // A strip may have been at its end on the way.
        model.finished[b] = library.isRead(ids[b])
        need(library.hiddenPages(ids[b]) == model.hidden[b]) { "hidden: ${library.hiddenPages(ids[b])}, not ${model.hidden[b]}" }
        val marks = library.bookmarksFor(ids[b]).map { model.counted(b)[it.page] }
        need(marks == model.marks[b].toList()) { "bookmarks on $marks, not ${model.marks[b]}" }
        val card = viewer.findViewById<View>(R.id.viewer_end).visibility == View.VISIBLE
        // Come back to from the next book, the last page shows none until it is come to again.
        if (!s.last) model.asked = false
        if (if (s.paged) !s.last else !s.atEnd) model.cardWaits = false
        val ends = !model.advances() && !model.onePage()
        val end = if (s.paged) s.last else s.atEnd
        val due = ends && (model.asked == true || end && !model.cardWaits)
        // On its way to the end a strip may have been there; the card asked for goes as it moves.
        val either = ends && (model.asked == null || !s.paged && (model.cardWaits || model.asked == true))
        need(card == due || either) { "${if (card) "an" else "no"} end card at $s, ${if (end) "at" else "before"} the end" }
        crash?.let { throw Wrong("crashed: ${it.stackTraceToString()}") }
        seen = s
    }

    /** [page], or the page shown in its place where [s] leaves it out: an inserted one, hidden. */
    private fun standing(page: Int, s: Seen): Int {
        val pages = s.items.flatten().map { it.page }
        if (page in pages || !model.shelf[s.book].pages[page].inserted) return page
        return pages.firstOrNull { it > page } ?: pages.last()
    }

    /** The bar names the folder of the page read, in a book of folders. */
    private fun checkPart(s: Seen) {
        val text = viewer.findViewById<TextView>(R.id.viewer_chapter_text)
        val parts = parts()
        if (parts.size < 2) return need(text.visibility != View.VISIBLE) { "chapter ${text.text} of none" }
        val folder = model.shelf[s.book].pages[s.read].folder
        need(text.visibility == View.VISIBLE && text.text.toString() == folder) { "chapter ${text.text}, not $folder" }
    }

    /** The first page of each folder in the open book, as they follow each other. */
    private fun parts(): List<Int> {
        val pages = model.shelf[model.book].pages
        return model.shown().let { shown -> shown.filterIndexed { i, p -> i == 0 || pages[p].folder != pages[shown[i - 1]].folder } }
    }

    /** Pages by art, inserted ones and those of unknown size: each still once and in order, however they pair. */
    private fun checkLoose(s: Seen) {
        val pages = model.shelf[model.book].pages
        val laid = s.items.flatten()
        val out = model.shown().filter { p -> laid.none { it.page == p } }
        need(out.isEmpty() || model.c.inserted == "hide" && out.all { pages[it].inserted }) { "pages $out are left out: ${s.items}" }
        need(laid.map { it.page }.distinct() == model.shown() - out.toSet()) { "out of order: ${s.items}" }
        val halves = if (s.rtl) listOf(Half.RIGHT, Half.LEFT) else listOf(Half.LEFT, Half.RIGHT)
        for ((page, cells) in laid.groupBy { it.page }) {
            need(cells.map { it.half }.let { it == listOf(Half.WHOLE) || it == halves && model.layout.split }) { "page $page is laid out as $cells: ${s.items}" }
        }
        need(s.items.all { it.size in 1..2 }) { "laid out as ${s.items}" }
        if (model.chosen[model.book]) return
        val art = model.c.join && !model.layout.split && model.sideways() && pages.any { it.art }
        if (!model.pairs() && !art) need(s.items.all { it.size == 1 } || viewer.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) { "pages pair one page a screen: ${s.items}" }
        if (model.pairs() && (model.firstAlone[model.book] ?: model.c.firstAlone)) need(s.items[0].size == 1) { "the first page is paired: ${s.items}" }
    }

    /** Every page is laid out once, in order, alone or paired as the settings say. */
    private fun checkItems(s: Seen) {
        if (s.paged && model.loose()) return checkLoose(s)
        val flat = s.items.flatten()
        val singles = model.singles()
        // Turned for a wide page, the screen says nothing of how pages pair.
        val held = viewer.requestedOrientation in setOf(ActivityInfo.SCREEN_ORIENTATION_LOCKED, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
        if (held && model.layout.twoPage == "landscape" && s.items == singles) return
        if (s.items.all { it.size == 1 } && !model.pairs()) {
            if (!model.chosen[model.book]) need(s.items == singles) { "laid out as ${s.items}, not $singles" }
            return
        }
        need(flat == model.shown().map { Cell(model.book, it) }) { "laid out as ${s.items}: not each page once, in order" }
        need(s.items.all { it.size in 1..2 }) { "laid out as ${s.items}" }
        if (model.chosen[model.book]) return
        if (!model.pairs()) {
            need(held && model.layout.twoPage == "landscape") { "pages pair one page a screen: ${s.items}" }
            return
        }
        if (held && model.layout.twoPage == "landscape") return
        if (model.mostlyWide()) return need(s.items.all { it.size == 1 }) { "pages of a wide book pair: ${s.items}" }
        fun whole(p: Int) = model.wide(p) || model.tall(p)
        for (cells in s.items) if (cells.size == 2) need(cells.none { whole(it.page) }) { "a wide or tall page shares a screen: ${s.items}" }
        val alone = model.firstAlone[model.book] ?: model.c.firstAlone
        val shown = model.shown()
        if (alone) need(s.items[0].size == 1) { "the first page is paired: ${s.items}" }
        else if (shown.size > 1 && shown.take(2).none { whole(it) }) need(s.items[0].size == 2) { "the first page is alone: ${s.items}" }
        // The first alone, one on the right and one on the left facing none, may follow each other.
        fun lone(cells: List<Cell>) = cells.size == 1 && cells.none { whole(it.page) || model.shelf[model.book].pages[it.page].tag }
        val folders = model.shelf[model.book].pages.map { it.folder }
        val rows = s.items.windowed(4).filter { w -> w.all(::lone) && w.last()[0].page == w.first()[0].page + 3 && folders[w.last()[0].page] == folders[w.first()[0].page] }
        need(rows.isEmpty()) { "four pages in a row are alone: ${s.items}" }
    }

    // ------------------------------------------------------------------ steps

    /** Does [step] and has the model follow; true when it went to a page. */
    private fun take(step: Step): Boolean = when (step) {
        is Step.Turn -> turn(step)
        is Step.Scroll -> scroll(step.tenths)
        is Step.Seek -> jump(step.to % seen.items.size) { v ->
            seek().progress = v
            shadowOf(seek()).onSeekBarChangeListener.onProgressChanged(seek(), v, true)
        }
        is Step.Rush -> rush(step)
        is Step.Hasty -> hasty(step)
        is Step.Dash -> dash(step)
        is Step.GoTo -> goTo(step.to)
        is Step.PickInGrid -> pickInGrid(step.to)
        is Step.Bookmark -> bookmark()
        is Step.OpenBookmark -> openBookmark(step.which)
        is Step.Chapter -> chapter(step.next)
        is Step.Hide -> hide(step.which)
        is Step.HideElsewhere -> hideElsewhere(step.which)
        is Step.Part -> part(step.which)
        is Step.Preview -> jump(step.which % seen.items.size, ::preview)
        is Step.Zoom -> stay {
            tap(0.5f, 0.5f, wait = 150)
            tap(0.5f, 0.5f)
        }
        is Step.Scope -> scope(step.folder)
        is Step.UnhideAll -> unhideAll()
        is Step.Alone -> alone(step.which)
        is Step.Direction -> direction(step.to)
        is Step.Mode -> mode(step.to)
        is Step.TwoPages -> twoPages(step.to)
        is Step.Split -> split(step.on)
        is Step.FirstAlone -> firstAlone()
        is Step.Lock -> stay(loose = !seen.paged) {
            sheet(if (step.to == "system") R.id.btn_orient_default else if (step.to == "portrait") R.id.btn_orient_portrait else R.id.btn_orient_landscape)
            model.lock = step.to
        }
        is Step.Rotate -> stay(loose = !seen.paged) { model.held = !model.held }
        is Step.LeaveAndReturn -> stay(still = true) {
            controller.pause().stop()
            checkSaved()
            controller.restart().start().resume()
        }
        is Step.Reopen -> reopen(step)
        is Step.ProcessDeath -> stay(loose = !seen.paged) { remake(::checkSaved) }
        is Step.PageInfo -> pageInfo(step.which)
        is Step.Setting -> setting(step)
    }

    /**
     * Does [act], which goes to no page. [loose]: a strip whose pages change size keeps some page on screen, not always
     * the one read. [still]: a strip does not move at all.
     */
    private fun stay(loose: Boolean = false, still: Boolean = false, act: () -> Unit): Boolean {
        val before = seen
        act()
        settle()
        val shown = model.shown()
        if (model.page !in shown) {
            // Of two on the screen, the other one stays; else the next one shows, from its start.
            val beside = before.cells.firstOrNull { before.paged && it.page in shown }?.page
            model.page = beside ?: shown.firstOrNull { it > model.page } ?: shown.last()
            model.half = Half.WHOLE
            val now = observe()
            val first = now.items.indexOfFirst { cells -> cells.any { it.page == model.page } }
            need(!now.paged || now.item == first || now.cells.none { it.page == model.page }) { "page ${model.page} shows from its second half: $now" }
        }
        if (still && !before.paged) observe().let { now ->
            need(now.cells == before.cells && now.rows == before.rows && now.read == before.read) { "$before at ${before.rows} moved to $now at ${now.rows}" }
        }
        if (!loose) return false
        val now = observe()
        need(now.cells.any { it in before.cells }) { "$before turned to $now" }
        if (now.paged) return false
        // The page read stays the one read while it shows, but for a strip that ends on the screen now.
        val ended = now.atEnd && now.last
        need(now.read == before.read || ended || Cell(now.book, before.read) !in now.cells) { "$before turned to $now, though page ${before.read} still shows" }
        need(now.read == before.read || Cell(now.book, now.read) in listOf(now.ruled(true), now.ruled(false))) { "$before turned to $now" }
        model.page = now.read
        return true
    }

    /** Turns pages with nothing shown in between; one tall page scrolls first, so may not all be gone past. */
    private fun rush(step: Step.Rush): Boolean {
        val item = seen.item
        val target = if (step.on) minOf(item + step.times, seen.items.size - 1) else maxOf(item - step.times, 0)
        if (target == item) return false
        val before = seen
        repeat(abs(target - item)) { viewer.findViewById<View>(if (step.on) R.id.btn_next_page else R.id.btn_prev_page).performClick() }
        settle()
        val way = if (step.on) item..target else target..item
        val slow = before.paged && before.items.subList(way.first, way.last + 1).any { cells -> cells.size == 1 && model.tall(cells[0].page) }
        model.backs = 0
        model.page = before.items[target].first().page
        if (!slow && !model.loose()) return true
        // Somewhere on the way there.
        model.page = observe().read
        need(before.items.subList(way.first, way.last + 1).flatten().any { it.page == model.page }) { "rushed from $before to page ${model.page}" }
        return true
    }

    /** Opens the book beside this one, and does something else before it shows. */
    private fun hasty(step: Step.Hasty): Boolean {
        val target = model.book + if (step.next) 1 else -1
        if (target !in files.indices) return false
        viewer.findViewById<View>(if (step.next) R.id.btn_next_chapter else R.id.btn_prev_chapter).performClick()
        val leaving = seen
        system()
        model.leave(leaving)
        model.carried = false
        model.book = target
        meanwhile(step.key, step.value)
        settle()
        model.anew()
        model.backs = 0
        model.page = model.opensAt(target)
        model.half = Half.WHOLE
        aimed = model.page
        return true
    }

    /** Turns to the page beside this one, and does something else before it shows. */
    private fun dash(step: Step.Dash): Boolean {
        val target = seen.item + if (step.on) 1 else -1
        // A page longer than the screen may scroll first; a strip turned with the device keeps some page, not always that one.
        if (target !in seen.items.indices || seen.paged && (seen.cells.any { model.tall(it.page) }) || !seen.paged && step.key == "rotate") return false
        viewer.findViewById<View>(if (step.on) R.id.btn_next_page else R.id.btn_prev_page).performClick()
        model.page = seen.items[target].first().page
        model.backs = 0
        meanwhile(step.key, step.value)
        settle()
        val shown = model.shown()
        if (model.page !in shown) model.page = shown.firstOrNull { it > model.page } ?: shown.last()
        aimed = model.page
        return true
    }

    /** Ends the app, turns the device or changes setting [key], at once. */
    private fun meanwhile(key: String, value: Int) {
        when (key) {
            "death" -> remake()
            "rotate" -> {
                model.held = !model.held
                system()
            }
            else -> {
                model.c = model.c.with(key, value)
                store(key)
            }
        }
    }

    /** Ends the app and makes the reader again from what it saved, as the system does; [left] runs in between. */
    private fun remake(left: () -> Unit = {}) {
        val state = Bundle()
        controller.pause().stop().saveInstanceState(state)
        left()
        val asked = viewer.requestedOrientation
        controller.destroy()
        controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(started))
        // The system keeps the orientation asked for.
        viewer.requestedOrientation = asked
        controller.setup(state)
        model.anew()
        model.backs = 0
    }

    /** Book [book] opens in the reader, where it was left or [atEnd]. */
    private fun opens(book: Int, atEnd: Boolean = false, on: Boolean = false) {
        model.leave(seen)
        // What a solid book says of its direction is read too late to tell before it is read on into.
        model.carried = on && !seen.paged && (model.carried || model.wild() || case.shelf[book].solid)
        checkSaved(library.historyFor(ids[model.book])?.page, library.historyFor(ids[model.book])?.total)
        model.book = book
        model.page = if (atEnd) model.shown().last() else model.opensAt(book)
        model.half = Half.WHOLE
        model.anew(atEnd)
        model.backs = 0
        aimed = model.page
    }

    private fun turn(step: Step.Turn): Boolean {
        val before = seen
        if (!before.paged && step.by == By.SWIPE) return swipeStrip(step.on)
        val target = before.item + if (step.on) 1 else -1
        // Past the wait for a second tap.
        if (step.by == By.TAP || step.by == By.SWIPE) pass(400)
        val now = SystemClock.uptimeMillis()
        when (step.by) {
            By.BUTTON -> viewer.findViewById<View>(if (step.on) R.id.btn_next_page else R.id.btn_prev_page).performClick()
            By.KEY -> KeyEvent(KeyEvent.ACTION_DOWN, if (step.on) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN).let { viewer.onKeyDown(it.keyCode, it) }
            By.TAP -> {
                val far = step.on != before.rtl
                val along = if (far) 0.95f else 0.05f
                tap(if (before.upright) 0.5f else along, if (before.upright) along else 0.5f)
            }
            By.SWIPE -> swipePaged(step.on != before.rtl, before.upright)
        }
        settle()
        // A strip's taps only toggle the bars.
        if (!before.paged && step.by == By.TAP) return false
        // A page longer than the screen moves along itself first.
        val pansFirst = before.paged && (before.pans && step.by == By.SWIPE || before.cells.size == 1 && model.tall(before.cells[0].page))
        if (target in before.items.indices) {
            if (pansFirst && openBook() == model.book && pager().currentItem == before.item) return false
            model.backs = 0
            model.page = before.items[target].first().page
            val s = observe()
            // The screen turning with the page may lay out the pages after it anew.
            val same = s.cells == before.items[target] || s.items != before.items && s.cells.first() == before.items[target].first()
            if (before.paged) need(model.loose() || same) { "turned from $before to $s" }
            else need(s.read == model.page) { "turned from $before to $s" }
            return true
        }
        return if (step.on) atEnd(pansFirst, step.by) else atStart(now, pansFirst || !before.paged, step.by == By.SWIPE)
    }

    private fun openBook() = files.indexOfFirst { it.absolutePath == viewer.intent.getStringExtra(ViewerActivity.EXTRA_PATH) }

    /** A turn past the last page was asked for. [maybe]: it may have moved the page only. */
    private fun atEnd(maybe: Boolean, by: By): Boolean {
        val next = model.advances()
        if (!next && by != By.SWIPE && model.book + 1 in files.indices) model.asked = if (maybe) null else true
        if (!next || maybe && openBook() == model.book) return false
        need(openBook() == model.book + 1) { "the end of book ${model.book} opened book ${openBook()}" }
        opens(model.book + 1, on = true)
        return true
    }

    /** A turn before the first page was asked for at [now], or [swiped] for. [maybe]: it may have moved the page only. */
    private fun atStart(now: Long, maybe: Boolean, swiped: Boolean): Boolean {
        val opened = openBook() != model.book
        val need = if (model.onePage()) 1 else model.c.backs
        if (now - model.backAt > RepeatedBack.WINDOW_MS) model.backs = 0
        val sure = model.backsSure || model.backs == 0
        model.backs++
        model.backAt = now
        // Zoomed, or longer than the screen, the page may have moved instead.
        model.backsSure = !(maybe && seen.paged)
        val expected = model.book > 0 && need > 0 && model.backs >= need
        if (opened) {
            need(expected || !sure) { "back number ${model.backs} of $need opened another book" }
            need(openBook() == model.book - 1) { "back from book ${model.book} opened book ${openBook()}" }
            opens(model.book - 1, atEnd = true)
            return true
        }
        need(!expected || maybe || !sure) { "back number ${model.backs} of $need opened no book" }
        // Turned back to all the same, the first page is the one read; a swipe goes nowhere.
        if (seen.paged && maybe || swiped) return false
        model.page = model.shown().first()
        return true
    }

    /** A finger taps the pages at ([x], [y]), fractions of the screen they take. */
    private fun tap(x: Float, y: Float, wait: Long = 400) {
        val list = if (pager().visibility == View.VISIBLE) pager().getChildAt(0) else strip()
        val t = SystemClock.uptimeMillis()
        for ((after, action) in listOf(0L to MotionEvent.ACTION_DOWN, 60L to MotionEvent.ACTION_UP)) {
            MotionEvent.obtain(t, t + after, action, x * list.width, y * list.height, 0).let {
                list.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        // Where a second tap may follow, it acts only after the wait for one.
        pass(wait)
    }

    /** A finger drags the page across the pager: toward its start when [ahead], as turning on left to right does. */
    private fun swipePaged(ahead: Boolean, upright: Boolean) {
        val list = pager().getChildAt(0) as RecyclerView
        val (from, to) = if (ahead) 0.9f to 0.1f else 0.1f to 0.9f
        if (upright) drag(list, list.width / 2f, list.height * from, list.width / 2f, list.height * to)
        else drag(list, list.width * from, list.height / 2f, list.width * to, list.height / 2f)
    }

    private fun drag(rv: RecyclerView, x0: Float, y0: Float, x1: Float, y1: Float) {
        val t = SystemClock.uptimeMillis()
        fun send(after: Long, action: Int, x: Float, y: Float) = MotionEvent.obtain(t, t + after, action, x, y, 0).let {
            rv.dispatchTouchEvent(it)
            it.recycle()
        }
        send(0, MotionEvent.ACTION_DOWN, x0, y0)
        for (i in 1..10) send(16L * i, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * i / 10, y0 + (y1 - y0) * i / 10)
        send(16L * 11, MotionEvent.ACTION_UP, x1, y1)
    }

    /** A flick on the strip: on, or back. It may go far, but only its way, and past the end only into the next book. */
    private fun swipeStrip(on: Boolean): Boolean {
        val strip = strip()
        val end = !strip.canScrollVertically(1)
        val start = !strip.canScrollVertically(-1)
        val zoomed = images().any { it.isZoomed }
        val now = SystemClock.uptimeMillis()
        drag(strip, strip.width / 2f, strip.height * if (on) 0.8f else 0.2f, strip.width / 2f, strip.height * if (on) 0.2f else 0.8f)
        settle()
        if (on && end) return atEnd(zoomed, By.SWIPE).also { if (!it) model.page = seen.read }
        if (!on && start && model.shown().first() == seen.cells.first { it.book == model.book }.page) return atStart(now, maybe = true, swiped = true)
        return scrolled(on)
    }

    private fun scroll(tenths: Int): Boolean {
        if (seen.paged || tenths == 0) return false
        val by = tenths * strip().height / 10
        var left = abs(by)
        // Now and then pages load only once the scroll is over.
        val slow = if (tenths % 2 == 0) SlowPages(viewer.pageAdapter!!) else null
        while (left > 0) {
            val step = minOf(left, 40)
            strip().scrollBy(0, if (by > 0) step else -step)
            loading(::idle)
            left -= step
        }
        slow?.release()
        loading(::settle)
        return scrolled(by > 0)
    }

    /** Lets pages of the strip at rest load, by [wait]: a page filling the screen stays where it is while it still does. */
    private fun loading(wait: () -> Unit) {
        val strip = strip()
        val item = strip.getChildAt(0) ?: return wait()
        val position = strip.getChildAdapterPosition(item)
        val adapter = strip.adapter
        val count = adapter?.itemCount
        val top = item.top
        val filled = top <= 0 && item.bottom >= strip.height
        wait()
        if (!filled || strip.adapter !== adapter || adapter?.itemCount != count) return
        val now = strip.layoutManager!!.findViewByPosition(position) ?: throw Wrong("strip item $position left the screen as it loaded")
        need(now.top == top || top + now.height < strip.height) { "strip item $position moved from $top to ${now.top} as it loaded, ${now.height} high" }
    }

    /** The strip moved [on] or back: the model follows it to the page read, or into the next book laid in behind. */
    private fun scrolled(on: Boolean): Boolean {
        val before = seen
        rolled(on)
        // Pages loaded since the last move may lie otherwise now: one more tells which is read.
        if (!asRuled(observe(), before, on)) {
            strip().scrollBy(0, if (on) 1 else -1)
            settle()
            rolled(on)
            observe().let { need(asRuled(it, before, on)) { "scrolled ${if (on) "on" else "back"} from $before to $it at ${it.rows}" } }
        }
        val now = observe()
        model.page = now.read
        fun Cell.at() = book * 1000 + page
        if (on) need(now.cells.first().at() >= before.cells.first().at() && now.cells.last().at() >= before.cells.last().at()) { "scrolled on from $before to $now" }
        else need(now.cells.first().at() <= before.cells.first().at() && now.cells.last().at() <= before.cells.last().at()) { "scrolled back from $before to $now" }
        if (now.read != before.read) model.backs = 0
        model.asked = false
        return true
    }

    /** True when [now], scrolled to [on] or back from [before], is read at the page it must be. */
    private fun asRuled(now: Seen, before: Seen, on: Boolean): Boolean {
        // Back on pages of the book read past, the open one's first page stays the one read.
        val rule = now.ruled(on).let { if (it.book < now.book) model.shown().first() else it.page }
        return now.read == rule || now.cells == before.cells && now.rows == before.rows && now.read == before.read
    }

    /** The model follows the strip scrolled [on] or back into the next book, and the ones after it. */
    private fun rolled(on: Boolean) {
        if (openBook() > model.book) {
            model.carried = model.carried || model.wild() || case.shelf[openBook()].solid
            need(on && model.c.autoNext) { "scrolled ${if (on) "on" else "back"} into book ${openBook()}" }
            if (!model.landed) model.finished[model.book] = true
            model.place[model.book] = ReadingModel.END
            model.again[model.book] = false
            model.book++
            model.half = Half.WHOLE
            model.anew()
            model.backs = 0
            // Short books roll by one after the other.
            while (openBook() > model.book) {
                model.finished[model.book] = true
                model.place[model.book] = ReadingModel.END
                model.book++
            }
        }
    }

    /** Goes to [item] by [act]: exactly that item shows. */
    private fun jump(item: Int, act: (Int) -> Unit): Boolean {
        val want = seen.items[item]
        act(item)
        settle()
        model.page = want.first().page
        val s = observe()
        need(if (model.loose()) s.cells.any { it.page == model.page } else want.all { it in s.cells }) { "sent to $want, shows $s" }
        return true
    }

    private fun goTo(to: Int): Boolean {
        val number = to % (if (seen.screens) seen.items.size else model.shown().size)
        val page = if (seen.screens) seen.items[number].first() else Cell(model.book, model.shown()[number])
        shadowOf(viewer).clickMenuItem(R.id.menu_jump)
        idle()
        val dialog = latestDialogOf(viewer) as AlertDialog
        descendants(dialog.window!!.decorView).filterIsInstance<EditText>().first().setText((number + 1).toString())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settle()
        return went(page)
    }

    /** The reader was sent to [cell]: it is on screen. */
    private fun went(cell: Cell): Boolean {
        model.page = cell.page
        val s = observe()
        need(cell in s.cells || model.loose() && s.cells.any { it.page == standing(cell.page, s) }) { "sent to $cell, shows $s" }
        aimed = cell.page
        return true
    }

    private fun pickInGrid(to: Int): Boolean {
        val shown = model.shown()
        val index = to % shown.size
        viewer.findViewById<View>(R.id.btn_pages).performClick()
        val asked = shadowOf(viewer).nextStartedActivityForResult ?: throw Wrong("no Pages grid")
        need(asked.intent.getStringExtra(PagesActivity.EXTRA_PATH) == files[model.book].absolutePath) { "the grid is of another book" }
        need(asked.intent.getIntExtra(PagesActivity.EXTRA_PAGE, -1) == shown.indexOf(seen.read)) { "the grid opens elsewhere than page ${seen.read}" }
        controller.pause().stop()
        checkSaved()
        val picked = Intent().putExtra(PagesActivity.EXTRA_RESULT_PAGE, index).putExtra(PagesActivity.EXTRA_RESULT_BOOK, ids[model.book].hex)
        controller.restart().start()
        viewer.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, picked)
        controller.resume()
        settle()
        return went(at(shown[index]))
    }

    private fun bookmark(): Boolean = stay(still = true) {
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark)
        val marks = model.marks[model.book]
        if (!marks.add(seen.read)) marks.remove(seen.read)
    }

    private fun openBookmark(which: Int): Boolean {
        val marks = model.marks[model.book].toList()
        if (marks.isEmpty()) return false
        val at = which % marks.size
        val shown = model.shown()
        // One on a scanner tag page hidden now stands for the last page shown.
        val page = marks[at].takeIf { it in shown } ?: shown.last()
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark_list)
        idle()
        choose(at)
        settle()
        return went(at(page))
    }

    /** How page [page] shows when gone to: whole, or by its first half. */
    private fun at(page: Int): Cell = seen.items.flatten().firstOrNull { it.page == page } ?: Cell(model.book, page)

    /** Picks [item] in the strip of previews. */
    private fun preview(item: Int) {
        viewer.openSeekPanel()
        idle()
        val panel = viewer.findViewById<RecyclerView>(R.id.seek_panel)
        need(panel.adapter?.itemCount == seen.items.size) { "${panel.adapter?.itemCount} previews of ${seen.items.size} items" }
        panel.scrollToPosition(item)
        idleUntil("preview $item", step = { pass(20) }) { panel.findViewHolderForAdapterPosition(item) != null }
        panel.findViewHolderForAdapterPosition(item)!!.itemView.performClick()
    }

    /** Goes to folder [which] of the book from the chapter drawer. */
    private fun part(which: Int): Boolean {
        val parts = parts()
        if (parts.size < 2) return false
        shadowOf(viewer).clickMenuItem(R.id.menu_chapters)
        idle()
        val list = latestDialogOf(viewer).findViewById<RecyclerView>(R.id.chapters_list)!!
        list.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(4_000, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 400, 4_000)
        // Below the heading.
        list.findViewHolderForAdapterPosition(1 + which % parts.size)!!.itemView.performClick()
        settle()
        return went(at(parts[which % parts.size]))
    }

    /** Taps row [which] of the list dialog open. */
    private fun choose(which: Int) {
        val list = (latestDialogOf(viewer) as AlertDialog).listView
        shadowOf(list).performItemClick(which)
        idle()
    }

    private fun chapter(next: Boolean): Boolean {
        val target = model.book + if (next) 1 else -1
        val button = viewer.findViewById<View>(if (next) R.id.btn_next_chapter else R.id.btn_prev_chapter)
        need(button.isEnabled == target in files.indices) { "a chapter button leads nowhere" }
        if (!button.isEnabled) return false
        button.performClick()
        settle()
        need(openBook() == target) { "book ${openBook()} opened, not $target" }
        opens(target)
        return true
    }

    private fun hide(which: Int): Boolean {
        val shown = model.shown()
        // As they lie on the screen, left to right.
        val on = (if (seen.paged) seen.cells.map { it.page }.distinct() else listOf(seen.read)).let { if (seen.rtl) it.reversed() else it }
        val page = on[which % on.size]
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        idle()
        if (on.size > 1) choose(which % on.size)
        if (shown.size == 1) return stay {}
        return stay { model.hide(page) }
    }

    private fun hideElsewhere(which: Int): Boolean {
        val shown = model.shown()
        if (shown.size == 1 || model.counted(model.book).size == 1) return false
        return stay {
            controller.pause().stop()
            checkSaved()
            model.hide(shown[which % shown.size])
            library.setHiddenPages(ref(files[model.book]), model.hidden[model.book].toSet(), case.shelf[model.book].pages.size)
            controller.restart().start().resume()
        }
    }

    private fun unhideAll(): Boolean {
        if (model.hidden[model.book].isEmpty()) return false
        shadowOf(viewer).clickMenuItem(R.id.menu_unhide_pages)
        idle()
        (latestDialogOf(viewer) as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        return stay {
            model.hidden[model.book].clear()
            model.anew()
        }
    }

    /** Shows a page on screen alone, or with the next, by its menu; nothing where that is not offered. */
    private fun alone(which: Int): Boolean {
        val open = seen.cells.filter { it.book == model.book }.ifEmpty { return false }
        val page = open[which % open.size].page
        val action = pageAction(page, PageAction.SPREAD) ?: return false
        val alone = seen.items.first { cells -> cells.any { it.page == page } }.size == 1
        model.chosen[model.book] = true
        action.performClick()
        stay {}
        // Asked meanwhile, a book of tall pages may have become a strip.
        if (!observe().paged) return false
        val item = observe().items.first { cells -> cells.any { it.page == page } }.map { it.page }
        val next = seen.items.flatten().firstOrNull { it.page > page }?.page
        need(!alone || next != null) { "the last page is offered to pair" }
        if (alone) need(item == listOf(page, next)) { "paired with the next, page $page shows as $item" }
        else need(item == listOf(page)) { "shown alone, page $page shows as $item" }
        return false
    }

    /** The row [action] of page [page]'s menu, opened; null, with the menu closed again, where it has none. */
    private fun pageAction(page: Int, action: PageAction): View? {
        viewer.showPageActions(model.shown().indexOf(page))
        idle()
        val dialog = latestDialogOf(viewer)
        val rows = dialog.findViewById<ViewGroup>(R.id.page_actions_rows)
        return (0 until rows.childCount).map { rows.getChildAt(it) }.firstOrNull { it.tag == action }.also { if (it == null) dialog.dismiss() }
    }

    private fun pageInfo(which: Int): Boolean {
        val open = seen.cells.filter { it.book == model.book }.ifEmpty { return false }
        val page = open[which % open.size].page
        val row = pageAction(page, PageAction.PAGE_INFO) ?: throw Wrong("no Page info")
        val menu = latestDialogOf(viewer)
        row.performClick()
        idleUntil("Page info") { latestDialogOf(viewer) !== menu }
        val info = latestDialogOf(viewer)
        val text = info.findViewById<TextView>(android.R.id.message)!!.text.toString()
        val name = case.shelf[model.book].pages[page].name
        need(name in text) { "Page info of $name says $text" }
        info.dismiss()
        return stay(still = true) {}
    }

    /** Taps [id] in the reader settings sheet; false where it is disabled. */
    private fun sheet(id: Int): Boolean {
        val sheet = ReaderSheet(viewer)
        val on = sheet.view<View>(id).isEnabled
        if (on) sheet.tap(id)
        sheet.dialog.dismiss()
        return on
    }

    private fun direction(to: String): Boolean = stay {
        val id = when (to) {
            "ltr" -> R.id.btn_dir_ltr
            "rtl" -> R.id.btn_dir_rtl
            "ttb" -> R.id.btn_dir_ttb
            else -> R.id.btn_dir_auto
        }
        need(sheet(id)) { "direction $to is disabled" }
        val dir = to.takeIf { it != "auto" }
        if (model.own[model.book] != null) {
            model.own[model.book] = dir
        } else {
            model.folderDir = dir
        }
    }

    private fun scope(folder: Boolean): Boolean = stay {
        if (model.own[model.book] != null || !sheet(if (folder) R.id.btn_scope_folder else R.id.btn_scope_all)) return@stay
        if (!folder) model.frozen = null
        else if (model.frozen == null) model.frozen = model.c.copy(mode = if (model.paged()) model.c.mode else ReaderModes.CONTINUOUS)
    }

    private fun mode(to: String): Boolean = stay {
        val shown = if (model.paged()) ReaderModes.PAGED else ReaderModes.CONTINUOUS
        val on = sheet(if (to == ReaderModes.PAGED) R.id.btn_mode_paged else R.id.btn_mode_continuous)
        need(on || model.sideways()) { "$to is disabled" }
        if (on && to != shown) model.pick { copy(mode = to) }
    }

    private fun twoPages(to: String): Boolean = stay {
        val on = sheet(if (to == "on") R.id.btn_two_on else if (to == "off") R.id.btn_two_off else R.id.btn_two_landscape)
        need(on == model.sideways()) { "two pages is ${if (on) "on" else "off"} offer" }
        if (on) model.pick { copy(twoPage = to) }
    }

    private fun split(to: Boolean): Boolean = stay {
        if (sheet(if (to) R.id.btn_spreads_split else R.id.btn_spreads_merge)) model.pick { copy(split = to) }
    }

    private fun firstAlone(): Boolean = stay {
        val b = model.book
        if (sheet(R.id.sheet_first_alone)) model.firstAlone[b] = !(model.firstAlone[b] ?: model.c.firstAlone)
    }

    private fun reopen(step: Step.Reopen): Boolean {
        model.leave(seen)
        close()
        model.book = step.which % files.size
        model.half = Half.WHOLE
        model.page = model.opensAt(model.book)
        launch(model.book)
        settle()
        if (model.c.resume == "ask" && model.page != model.shown().first()) {
            need(answerResume(step.resume)) { "not asked where to open" }
            if (!step.resume) model.page = model.shown().first()
            aimed = model.page
        }
        return true
    }

    /** Answers the question where to open the book, when it is asked. */
    private fun answerResume(resume: Boolean): Boolean {
        val dialog = latestDialogOrNullOf(viewer) as? AlertDialog ?: return false
        if (!dialog.isShowing || dialog.findViewById<View>(R.id.resume_dont_ask) == null) return false
        dialog.getButton(if (resume) AlertDialog.BUTTON_POSITIVE else AlertDialog.BUTTON_NEGATIVE).performClick()
        settle()
        return true
    }

    private fun setting(step: Step.Setting): Boolean = stay(loose = !seen.paged && step.key in setOf("gap", "crop", "fit")) {
        if (step.away) controller.pause().stop()
        val before = model.c
        model.c = before.with(step.key, step.value)
        store(step.key)
        idle()
        if (step.away) controller.restart().start().resume()
        // Opened again without its tag pages, or with them.
        if (model.c.hideTags != before.hideTags) model.anew()
    }

    /** Leaves the reader for good. */
    private fun close() {
        viewer.finish()
        controller.pause().stop()
        checkSaved()
        controller.destroy()
        crash?.let { throw Wrong("crashed: ${it.stackTraceToString()}") }
    }

    /** The history holds the page on screen, or the last one at the end. */
    private fun checkSaved() {
        val item = library.historyFor(ids[model.book])
        checkSaved(item?.page, item?.total)
    }

    private fun checkSaved(page: Int?, total: Int?) {
        val shown = model.shown()
        val want = if (seen.last) shown.size - 1 else shown.indexOf(seen.read)
        need(page == want && total == shown.size) { "saved at $page of $total, not $want of ${shown.size}: $seen" }
    }

    private fun descendants(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()

    companion object {
        /** Encoded pages by size and color; the same ones come again in every case. */
        private val images = HashMap<List<Any>, ByteArray>()

        /** The pictures across the gutters, by seed, and how far one goes into a page. */
        private val pictures = HashMap<Long, IntArray>()
        private const val EDGE = 60

        /** How much redder the right half of a wide page is. */
        private const val TONE = 20
    }
}
