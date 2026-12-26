package minty.emanata.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import minty.emanata.BuildConfig
import minty.emanata.R
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.AiQueue
import minty.emanata.ai.AiTurns
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageEnhancer
import minty.emanata.net.Share
import minty.emanata.reader.Adjustments
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Box
import minty.emanata.reader.Cancellation
import minty.emanata.reader.DecodeException
import minty.emanata.reader.Decoders
import minty.emanata.reader.Filters
import minty.emanata.reader.Half
import minty.emanata.reader.Look
import minty.emanata.reader.PageDetail
import minty.emanata.reader.PageSource
import minty.emanata.reader.PairCrop
import minty.emanata.reader.ProcessedDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Scaling
import minty.emanata.reader.Target
import minty.emanata.reader.Urgency
import minty.emanata.util.AppDispatchers
import minty.emanata.util.ReadProbes
import minty.emanata.util.Traces
import minty.emanata.util.listed
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Renders [PageSource] pages into zoomable images.
 *
 * Two layouts share one adapter:
 *  - [Mode.PAGED]      a [androidx.viewpager2.widget.ViewPager2], one page (or a
 *                      two-page spread) at a time, swiped sideways or up;
 *  - [Mode.CONTINUOUS] one column read top to bottom, each item sized from its page's
 *                      aspect ratio with the page gap below it (none for webtoons).
 *
 * Decoding happens off the main thread, at most [decodeThreads] pages at a time.
 * Results live in a byte-budgeted cache, a page that is requested twice shares one
 * decode, a decode nobody is waiting for any more is dropped before it starts, and
 * the next [preload] pages are decoded ahead of time, and with [behind] the screen before the
 * one shown, the cache sized to hold them all ([fitCache]). A page whose decode yields a
 * smaller version first (a layered AVIF's first layer, [Decoders.standingIn]) shows it
 * scaled until the page takes over in place. With [autoCrop] blank borders
 * are trimmed. A page
 * that fails to decode shows an [ErrorPageDrawable] naming it and why, and is not
 * retried until the decode size changes; one that failed for lack of memory or a
 * read error is tried again the next time it is shown.
 *
 * A new fit, page gap or item size shows at once: each page keeps its bitmap, scaled
 * to the new size on the GPU (the zoom filter when enlarged), while the bitmap for the new
 * size is made in the background, from the page's full detail when a zoom already
 * holds it, and then takes over in place ([ZoomImageView.swapBitmap]). The shown pages'
 * bitmaps for other sizes stay cached while room allows, so going back to a recent size
 * is instant too.
 *
 * With an [enhancer], pages of a book with an AI chain go through it ([AiQueue]) once their
 * plain page shows: those of the item being read ([reading]), then, once the pages read ahead
 * have decoded, the next item's, one at a time, those kept on disk read back beside the
 * models ([readsKept]); each processed page takes the plain one's
 * place in the cache and in its image, at the same size, so it swaps in without a jump
 * ([ZoomImageView.swapBitmap]), and its zooms draw from the model's full-size output
 * ([DetailStore.offer]), made again for a zoom once let go of ([wantDetail]); a page made at
 * its reading size is itself enlarged until then ([enlargesPage]). Turning pages
 * faster than they are processed, the work skips ahead to pages the reader reaches once they
 * are done ([AiLead]), and holds off until a page is dwelt on ([AiHold]). Each item read tells
 * [onAiSample] whether AI kept up with it ([AiSample]).
 *
 * A [RecyclerView.Adapter] has a fixed item view type, so callers build a fresh
 * instance whenever the mode, spread, reading direction, [autoCrop], [linear]
 * (linear-light scaling) or the scaling of pages at rest ([pageScaling]) or zoomed
 * ([zoomScaling]) changes. Paged items follow [pageLayout] when one is given (the
 * spread engine's pairs, or pages split in halves), else pages pair by position with
 * [twoPage]. With [autoCrop], the two pages of a pair share one top and bottom crop and
 * show at one height ([PairCrop]), from what auto-crop found on each, kept in [bounds];
 * a page not measured yet is measured first; the halves of one picture ([PageLayout.joined])
 * keep their gutter edges. Paired pages meet at the gutter; the halves of one picture
 * show as one, zooming and panning together ([ZoomImageView.joinWith]).
 *
 * A page larger than one bitmap should hold at its size ([Target.bandsAt]) shows a smaller
 * stand-in, over which its image draws it in bands at its full size ([ZoomImageView.updateBands]),
 * rendered from its full detail; in a continuous column, around what the list shows.
 * In paged reading, [tallPages] show at fit width, from their top.
 *
 * A continuous column may hold more than one chapter ([append]), with
 * [dropTo]/[dropAfter] trimming chapters off either end; pages are addressed by
 * their absolute number in the strip, so the cache survives trims untouched. A page
 * scrolled up to that loads at another height than it was given grows upward, and
 * a new width keeps the list as far down the page at its top as it was.
 */
class PageAdapter(
    source: PageSource,
    internal val mode: Mode,
    private val onTap: (Float, Float) -> Unit,
    doubleTapZoom: Boolean,
    /** Where, as fractions of the list's area, a tap acts at once despite [doubleTapZoom] ([ZoomImageView.tapsAtOnce]). */
    private val tapsAtOnce: ((Float, Float) -> Boolean)? = null,
    private val twoPage: Boolean = false,
    private val rtl: Boolean = false,
    verticalDrag: ZoomImageView.VerticalDrag? = null,
    val autoCrop: Boolean = false,
    private val linear: Boolean = false,
    private val pageScaling: Scaling = Scaling.PLAIN,
    private val zoomScaling: Scaling = Scaling.PLAIN,
    private val preload: Int = 2,
    /** In paged reading, also decode the screen before the one shown, after those ahead, so a back turn is ready. */
    private val behind: Boolean = false,
    fling: Boolean = false,
    private val onLongPress: ((Int) -> Unit)? = null,
    pageLayout: PageLayout? = null,
    private val bounds: PageBounds = PageBounds(),
    private val onLoaded: ((Int) -> Unit)? = null,
    /** Processes pages by AI; null for none. */
    private val enhancer: PageEnhancer? = null
) : RecyclerView.Adapter<PageAdapter.PageHolder>() {

    enum class Mode { PAGED, CONTINUOUS }

    /** The share the book is on now, for what a page that failed says of it; null for one on none. */
    var share: () -> Share? = { null }

    /** Margin around each paged page, or the gap below each page of a continuous column. */
    var spacingPx: Int = 0
        set(value) {
            if (field != value) {
                field = value
                resize()
            }
        }

    var fitMode: ZoomImageView.FitMode = ZoomImageView.FitMode.SCREEN
        set(value) {
            if (field == value) return
            field = value
            resize()
        }

    /** Pages, by number in the strip, that paged reading shows at fit width whatever [fitMode] is. */
    var tallPages: Set<Int> = emptySet()
        set(value) {
            if (field == value) return
            // Before it shows any page, an adapter just takes them.
            val changed = mode == Mode.PAGED && fitMode != ZoomImageView.FitMode.WIDTH && recycler != null
            field = value
            if (changed) resize()
            landOnceTall()
        }

    /**
     * Items the screen turns to landscape for while they show ("Change orientation"), as the
     * reader decides; null when it turns for none. In a portrait layout ([home]), each page is
     * decoded at the size it shows at once the screen settled: those items at [home] turned a
     * quarter, the others at [home], so turning the screen and back re-decodes neither.
     */
    var turnsFor: ((Int) -> Boolean)? = null
        set(value) {
            field = value
            rekey()
        }

    /**
     * Items whose picture is drawn turned a quarter to fill the screen ("Rotate image"), as
     * the reader decides; null for none. Their pages are decoded for the item's size swapped.
     * Set to or from null, the pages are shown again at their new sizes ([rekey]); bound items
     * follow other changes of the answer with [refreshTurns].
     */
    var turnsImage: ((Int) -> Boolean)? = null
        set(value) {
            val changed = (field == null) != (value == null)
            field = value
            if (changed) rekey()
        }

    /**
     * The way a picture [turnsImage] names is turned: 1 clockwise (its top to the right), -1
     * counter-clockwise. Bound items follow with [refreshTurns]; their decode size stays.
     */
    var imageTurn = 1

    /** Holders bound in paged reading, which [refreshTurns] checks. */
    private val turnable = HashSet<PageHolder>()

    /**
     * Binds again the items bound at a turn [turnsImage] and [imageTurn] no longer give, as
     * when a page is found wide after its item bound.
     */
    fun refreshTurns() {
        if (recycler == null || released) return
        for (holder in turnable.toList()) {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION && holder.turner?.turn != turnOf(position)) notifyItemChanged(position, RESIZE)
        }
    }

    /** Quarter turns item [position]'s picture shows at ([TurnFrame.turn]). */
    private fun turnOf(position: Int): Int = if (turnsImage?.invoke(position) == true) imageTurn else 0

    /** The portrait item size the screen comes back to from a turn; null when none is known, or it is not portrait. */
    private var home: IntArray? = null

    /** True from when the screen turns for an item ([turned]) until it is laid out at its size again. */
    private var away = false

    /**
     * True while the screen is turned for an item [turnsFor] names, or turning to it; false once
     * it turns back, when [home] holds until the layout after, or [HOME_WAIT_MS] at most.
     */
    var turned = false
        set(value) {
            if (field == value) return
            // The size laid out until now is the one to come back to; no page may have asked for it yet.
            if (value && (recycler?.width ?: 0) > 0) learnSize()
            field = value
            if (value) {
                away = true
                mainHandler.removeCallbacks(backHome)
            } else {
                mainHandler.removeCallbacks(backHome)
                mainHandler.postDelayed(backHome, HOME_WAIT_MS)
            }
        }

    /** Takes the size laid out now as the one to show at, should the screen stay as it was after a turn. */
    private val backHome = Runnable {
        if (released || turned || !away) return@Runnable
        away = false
        val (w, h) = itemSize()
        val was = home
        home = if (w < h) intArrayOf(w, h) else null
        if (!was.contentEquals(home)) rekey()
    }

    /** Learns the item size [w] x [h] laid out: the [home] size unless the screen is away on a turn. */
    private fun laidOut(w: Int, h: Int) {
        if (turned) return
        if (away) {
            mainHandler.removeCallbacks(backHome)
            away = false
        }
        home = if (w < h) intArrayOf(w, h) else null
    }

    /** Takes in the item size now ([laidOut]), when it is another than last known. */
    private fun learnSize() {
        val (w, h) = itemSize()
        if (w != sizedW || h != sizedH) laidOut(w, h)
        sizedW = w
        sizedH = h
    }

    /**
     * The item size [part] is decoded for: swapped for a picture [turnsImage] names; as
     * [turnsFor] says once the screen settles; else the size now.
     */
    private fun sizeFor(part: PageLayout.Part): IntArray {
        val now = itemSize()
        if (turnOf(layout.itemOf(part)) != 0) return intArrayOf(now[1], now[0])
        val turns = turnsFor ?: return now
        val h = home ?: return now
        val across = intArrayOf(h[1], h[0])
        // Laid out at neither size (split screen, bars shown): as it is.
        if (!now.contentEquals(h) && !now.contentEquals(across)) return now
        return if (turns(layout.itemOf(part))) across else h
    }

    /** Shows the pages at the sizes [sizeFor] now gives, when the adapter shows any: after [turnsFor] answers otherwise. */
    fun rekey() {
        if (recycler != null && !released) resize()
    }

    /** A page of [tallPages] that shows from its bottom, as one turned back to; -1 for none. */
    private var fromBottom = NO_PAGE

    /**
     * The page [landTall] last asked to show from its bottom, a page not yet in [tallPages]:
     * one whose size is learned only as it loads lands at its bottom once found tall
     * ([landOnceTall]). -1 for none, and once the pager turns or a swipe starts.
     */
    private var bottomOnceTall = NO_PAGE

    /** Lands [bottomOnceTall] at its bottom, now that it is one of [tallPages]. */
    private fun landOnceTall() {
        val page = bottomOnceTall
        if (page == NO_PAGE || page !in tallPages) return
        bottomOnceTall = NO_PAGE
        fromBottom = page
        land(layout.itemOf(page) - layout.itemOf(strip.base), atBottom = true)
    }

    /**
     * Pages of [tallPages] to land on ([landTall]) from their bottom (true) or top once their
     * item is attached again: one kept aside off screen comes back as it was left, unbound.
     */
    private val landings = HashMap<Int, Boolean>()

    /** The fit page [page] shows at: [fitMode], or fit width for one of [tallPages] in paged reading. */
    private fun fitOf(page: Int): ZoomImageView.FitMode =
        if (mode == Mode.PAGED && page in tallPages) ZoomImageView.FitMode.WIDTH else fitMode

    /**
     * Shows every page at the size the layout now asks for, in place: decodes for an
     * old size are dropped, as are its cached bitmaps of pages not shown, and the items
     * rebind on their own holders ([RESIZE]), which keep their bitmaps until the new ones
     * arrive. Meanwhile [ZoomImageView] draws a kept bitmap enlarged through the zoom filter and
     * shrunk bilinear, which aliases less than the shader at source size. Timed by [timing].
     */
    private fun resize() {
        // The pages read are made again at their new size: nothing to judge AI by.
        sample?.excluded = true
        timing.begin()
        // Runs once the frame showing the stand-ins is drawn.
        Choreographer.getInstance().postFrameCallback { mainHandler.post { if (!released) timing.drawn() } }
        // Canceling can complete handlers inline, which edit [pending]: iterate a copy.
        for (entry in pending.values.toList()) {
            if (entry.key != keyFor(entry.key.part)) {
                entry.deferred.cancel()
                if (pending[entry.key] === entry) pending.remove(entry.key)
            }
        }
        // Old sizes of pages off screen make room for preloading at the new one.
        val shown = images.filter { it.drawable != null }.mapNotNullTo(HashSet()) { pageOf[it] }
        for (key in cache.snapshot().keys) {
            if (key.page !in shown && key != keyFor(key.part)) cache.remove(key)
        }
        if (mode == Mode.CONTINUOUS) keepPlace()
        notifyItemRangeChanged(0, itemCount, RESIZE)
    }

    /** Keeps the list as far down the page at its top, as a share of it, through the item heights about to change. */
    private fun keepPlace() {
        val list = recycler?.takeIf { !it.hasPendingAdapterUpdates() } ?: return keepSent()
        val lm = list.layoutManager as? LinearLayoutManager ?: return
        val sent = sentTo
        val position = sent?.get(0) ?: lm.findFirstVisibleItemPosition()
        val item = lm.findViewByPosition(position) ?: return keepSent()
        val page = strip.slots(position).first()
        val top = sent?.get(1) ?: item.top
        if (top >= 0 || item.height <= 0 || page == NO_PAGE) return keepSent()
        val height = longStripHeight(page)
        val moved = (top.toLong() * height / item.height).toInt()
        if (sent != null) sendTo(position, moved)
        else if (height != item.height) lm.scrollToPositionWithOffset(position, moved)
    }

    /**
     * The item a column was sent to ([sendTo]) and where its top belongs: held there while the heights
     * of the items around it are learned, until the column scrolls or is sent elsewhere; null for none.
     */
    private var sentTo: IntArray? = null

    /** Shows item [position] of a column with its [top] there, or as near as the column's end lets it. */
    fun sendTo(position: Int, top: Int = 0) {
        if (mode != Mode.CONTINUOUS) return
        sentTo = intArrayOf(position, top)
        keepSent()
    }

    /** Scrolls a column no further than it takes to show item [position], in view. */
    fun bringIn(position: Int) {
        if (mode != Mode.CONTINUOUS) return
        sentTo = null
        recycler?.scrollToPosition(position)
    }

    /** Puts the item the column was sent to back in its place, as heights around it change. */
    private fun keepSent() {
        val (position, top) = sentTo ?: return
        val list = recycler?.takeIf { !it.isComputingLayout } ?: return
        (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, top)
    }

    /** How long the last [resize] took to show, and to show exactly. */
    private val timing = ResizeTiming()

    /** The page filter, one of [Filters]. */
    var filter: String = Filters.NONE
        set(value) {
            if (field == value) return
            field = value
            applyLook()
        }

    var adjustments: Adjustments = Adjustments.NEUTRAL
        set(value) {
            if (field == value) return
            field = value
            applyLook()
        }

    private var look = Look.NONE

    /** Every image this adapter made that is still alive, shown or waiting in the recycler's caches. */
    private val images: MutableSet<ZoomImageView> = Collections.newSetFromMap(WeakHashMap())

    /** Double-tap zooms; set on every image at once ([ZoomImageView.doubleTapEnabled]). */
    var doubleTapZoom: Boolean = doubleTapZoom
        set(value) {
            field = value
            images.forEach { it.doubleTapEnabled = value }
        }

    /** A flung pan glides on; set on every image at once ([ZoomImageView.flingEnabled]). */
    var fling: Boolean = fling
        set(value) {
            field = value
            images.forEach { it.flingEnabled = value }
        }

    /** Receives vertical drags (brightness); null for none. Set on every image at once ([ZoomImageView.verticalDrag]). */
    var verticalDrag: ZoomImageView.VerticalDrag? = verticalDrag
        set(value) {
            field = value
            images.forEach { it.verticalDrag = value }
        }

    /** Shows the current [filter] and [adjustments] on every image at once, without binding again. */
    private fun applyLook() {
        look = Look.of(filter, adjustments)
        images.forEach { it.look = look }
        turnable.forEach(::fillAround)
    }

    /** The color laid under pages with see-through parts, 0 for none; set on every image at once ([ZoomImageView.backing]). */
    var backing: Int = 0
        set(value) {
            field = value
            images.forEach { it.backing = value }
        }

    /** In paged reading, fills the room around the pages with their own edges' colors ([PageSurround]). */
    var pageColors = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                for (holder in turnable) for (image in holder.images) {
                    val bitmap = (image.drawable as? BitmapDrawable)?.bitmap ?: continue
                    (image.detailSource as? SlotDetail)?.let { learnEdges(it.key, bitmap) }
                }
            } else {
                edges.clear()
            }
            turnable.forEach(::fillAround)
        }

    /** The edge colors of the pages decoded, by [detailKey]: found once each. */
    private val edges = HashMap<PageKey, PageSurround.Edges>()

    /** Pages whose [edges] are being found. */
    private val edging = HashSet<PageKey>()

    /** True while any page's edge colors are being found. */
    internal val findingEdges: Boolean get() = edging.isNotEmpty()

    /** Finds the edge colors of [key]'s page, off the main thread, from [bitmap], made for it, unless known; the items showing it then fill with them. */
    private fun learnEdges(key: PageKey, bitmap: Bitmap) {
        if (!pageColors || mode != Mode.PAGED || released) return
        val page = detailKey(key)
        if (page in edges || !edging.add(page)) return
        val chapter = strip.chapterOf(key.page)
        scope.launch {
            val found = try {
                withContext(AppDispatchers.io) { runCatching { edgesOf(chapter.value.source, key.page - chapter.first, key, bitmap) }.getOrNull() }
            } finally {
                edging -= page
            }
            if (found == null || !pageColors) return@launch
            edges[page] = found
            turnable.forEach(::fillAround)
        }
    }

    /**
     * The edge colors of page [index] of [source] as [key] shows it: [bitmap]'s, or, while that
     * is on the GPU, its small preview's, which is stored a moment after the decode; read back
     * from the GPU only when none comes.
     */
    private suspend fun edgesOf(source: PageSource, index: Int, key: PageKey, bitmap: Bitmap): PageSurround.Edges {
        if (!BitmapUtils.isHardware(bitmap)) return PageSurround.sample(bitmap)
        val shown = key.target.copy(box = key.target.box ?: bounds[key.page]?.box)
        for (wait in EDGE_WAITS_MS) {
            previewOf(source, index, quick = false)?.let { return PageSurround.sample(previewPart(it, shown)) }
            delay(wait)
        }
        val soft = BitmapUtils.readBack(bitmap)
        return try {
            PageSurround.sample(soft)
        } finally {
            soft.recycle()
        }
    }

    /** Fills the room around [holder]'s pages as [pageColors] says, with the [edges] found so far. */
    private fun fillAround(holder: PageHolder) {
        val surround = holder.surround ?: return
        surround.show(holder.images.indices.map { slot ->
            if (!pageColors || holder.shown[slot] == NO_PAGE) null else (holder.images[slot].detailSource as? SlotDetail)?.let { edges[detailKey(it.key)] }
        }, look)
        onAround?.invoke()
    }

    /** Told whenever the colors around a page may have changed. */
    var onAround: (() -> Unit)? = null

    internal class Pending(val key: PageKey, val standIn: CompletableDeferred<Bitmap?>) {
        lateinit var deferred: Deferred<Bitmap?>

        /** Slots waiting for it; the decode reads it to make a stand-in only for a page shown. */
        @Volatile
        var waiters = 0
        var prefetch = false

        /** True once the decode has a decoder ([decodeThreads]) and runs. */
        @Volatile
        var started = false

        /** True once the decode made a bitmap and put it in the cache; set before [deferred] completes. */
        @Volatile
        var decoded = false
    }

    /** A page decoded for one exact [target]; the same page at another size is another entry. */
    internal data class PageKey(val page: Int, val target: Target) {
        /** The part of the layout it shows. */
        val part: PageLayout.Part get() = PageLayout.Part(page, target.half)

        /** Which part this is, as [PageHolder.shown] keeps it. */
        val code: Int get() = codeOf(part)
    }

    private val scope = CoroutineScope(SupervisorJob() + AppDispatchers.main)
    private val gate = Semaphore(decodeThreads.coerceIn(1, MAX_DECODE_THREADS))

    /** Where [gate]'s decoders are taken, one at a time: decodes get them in the order they are asked for. */
    private val inOrder = AppDispatchers.io.limitedParallelism(1)

    /** Where a page's decode takes its decoder ([inOrder]); tests swap it. */
    internal var decodeQueue: CoroutineDispatcher = inOrder

    /** Where an auto-crop [measure] takes its decoder ([inOrder]); tests swap it. */
    internal var measureQueue: CoroutineDispatcher = inOrder

    /** Where an auto-crop [measure] decodes; tests swap it. */
    internal var measureIo: CoroutineDispatcher = AppDispatchers.io

    /** Where a processed detail is read back from disk ([readBack]); tests swap it. */
    internal var readBackIo: CoroutineDispatcher = AppDispatchers.io

    /** The heap limit the page cache is sized by ([cacheBytes], [fitCache]); tests set it. */
    internal var heapBytes: Long = Runtime.getRuntime().maxMemory()
        set(value) {
            field = value
            cache.resize(cacheBytes())
        }

    private val cache = object : LruCache<PageKey, Bitmap>(cacheBytes()) {
        override fun sizeOf(key: PageKey, value: Bitmap): Int = value.byteCount

        override fun entryRemoved(evicted: Boolean, key: PageKey, oldValue: Bitmap, newValue: Bitmap?) {
            if (!evicted) return
            outgrown.values.removeAll { it.get() == null }
            outgrown[key] = WeakReference(oldValue)
        }
    }

    /** The bitmaps [cache] had no room for, for as long as an image shows them ([bitmapOf]). */
    private val outgrown = ConcurrentHashMap<PageKey, WeakReference<Bitmap>>()

    /** [key]'s bitmap: cached, or while the cache has no room for it, as an image shows it. */
    private fun bitmapOf(key: PageKey): Bitmap? = cache.get(key) ?: outgrown[key]?.get()

    /** Lets go of [key]'s bitmap, one to be made anew. */
    private fun forgetBitmap(key: PageKey) {
        cache.remove(key)
        outgrown.remove(key)
    }

    /** True while no decode is under way ([pending] is empty). */
    private val idle = MutableStateFlow(true)

    /** The decodes under way, by page and size; [idle] follows whether there are any. */
    private val pending = object : HashMap<PageKey, Pending>() {
        override fun put(key: PageKey, value: Pending): Pending? = super.put(key, value).also { idle.value = false }

        override fun remove(key: PageKey): Pending? = super.remove(key).also { if (isEmpty()) idle.value = true }

        override fun clear() {
            super.clear()
            idle.value = true
        }
    }

    /** True while any decode has not finished and been put away. */
    internal val decoding: Boolean get() = pending.isNotEmpty()

    /** How many decodes have not completed yet; [decoding] also counts those not put away. */
    internal val running: Int get() = pending.values.count { it.deferred.isActive }

    /** How many pages auto-crop is measuring now; measures are not decodes ([running]). */
    internal val measures: Int get() = measuring.size

    /** Returns once no decode is under way ([decoding]): at once when none is, and once released. */
    internal suspend fun awaitIdle() {
        idle.first { it }
    }

    /**
     * The pages decoded from [source] this adapter holds, for one that replaces it ([adopt]);
     * none unless paged, where pages are numbered from the book's first.
     */
    internal fun decoded(source: PageSource): Map<PageKey, Bitmap> =
        if (released || mode != Mode.PAGED || strip.chapters.firstOrNull()?.value?.source !== source) emptyMap() else cache.snapshot()

    /** The pages of [decoded] whose bitmap is processed by AI, for one that replaces this adapter ([adopt]). */
    internal fun processedOf(decoded: Map<PageKey, Bitmap>): Set<PageKey> = processed.filterTo(HashSet()) { it in decoded }

    /** The pages of [decoded] whose processed bitmap a model made, and when each arrived ([made]), for one that replaces this adapter ([adopt]). */
    internal fun madeOf(decoded: Map<PageKey, Bitmap>): Map<PageKey, Long> = made.filterKeys { it in decoded }

    /**
     * Takes the [pages] an adapter of the same pages decoded, so those it showed show at once
     * here; those [processed] by AI count as such, so they are not processed again and go
     * back to plain should the AI chain change; those a model [made], as such.
     */
    internal fun adopt(pages: Map<PageKey, Bitmap>, processed: Set<PageKey> = emptySet(), made: Map<PageKey, Long> = emptyMap()) {
        for ((key, bitmap) in pages) {
            if (bitmap.isRecycled) continue
            cache.put(key, bitmap)
            if (key in processed) {
                this.processed += key
                made[key]?.let { this.made[key] = it }
            }
        }
    }

    /**
     * How an adapter shows a chapter, for one that replaces it, by its pages counted from its first:
     * the [aspects] a column gives them, and the [places] of those zoomed or scrolled within their view.
     */
    internal class Shown(val aspects: Map<Int, Float>, val places: Map<PageLayout.Part, ZoomImageView.Place>)

    /** How the chapter read from [source] shows here ([Shown]), with no [places] where its pages are to lie otherwise. */
    internal fun shownOf(source: PageSource, places: Boolean = true): Shown {
        val chapter = strip.chapters.find { it.value.source === source }
        if (released || chapter == null) return Shown(emptyMap(), emptyMap())
        val pages = chapter.first until chapter.first + chapter.count
        val lying = HashMap<PageLayout.Part, ZoomImageView.Place>()
        if (places) for (image in images) {
            if (!image.isAttachedToWindow) continue
            val part = (image.detailSource as? SlotDetail)?.key?.part?.takeIf { it.page in pages } ?: continue
            image.place()?.let { lying[part.copy(page = part.page - chapter.first)] = it }
        }
        val shapes = if (mode == Mode.CONTINUOUS) aspects.filterKeys { it in pages }.mapKeys { it.key - chapter.first } else emptyMap()
        return Shown(shapes, lying)
    }

    /** Shows its first chapter's pages as an adapter they showed in before did ([shownOf]); call before it shows any. */
    internal fun adopt(shown: Shown) {
        if (mode == Mode.CONTINUOUS) {
            aspects.putAll(shown.aspects)
            shown.aspects[0]?.let { learnedAspect = it }
        }
        places.putAll(shown.places)
    }

    /** Where pages show within their view once their bitmap is there ([adopt]). */
    private val places = HashMap<PageLayout.Part, ZoomImageView.Place>()

    /** True when a page on screen is zoomed in, or two fingers pinch it. */
    fun zoomed(): Boolean = images.any { it.isAttachedToWindow && (it.isZoomed || it.isPinched) }

    /**
     * True while item [position] shows nothing of a page it holds, not even why it failed:
     * the page is being measured, decoded or bound again, or the item is not bound yet.
     */
    fun blankAt(position: Int): Boolean {
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? PageHolder ?: return true
        return holder.images.any { (pageOf[it] ?: NO_PAGE) in 0 until end && it.drawable == null }
    }

    /**
     * What kept a page from showing at [target]; [name] is null when its source has no
     * page names. Only a [permanent] failure is shown again without another decode, and
     * only at the size it failed at.
     */
    private class Failure(val index: Int, val name: String?, val error: Throwable, val permanent: Boolean, val target: Target)

    private val failures = ConcurrentHashMap<Int, Failure>()

    /** The permanent failure of [key]'s page at its size, if any. */
    private fun permanentFailure(key: PageKey): Failure? =
        failures[key.page]?.takeIf { it.permanent && it.target == key.target }
    private val aspects = ConcurrentHashMap<Int, Float>()
    private var learnedAspect = 1.45f
    private var recycler: RecyclerView? = null
    private var fallbackW = 1080
    private var fallbackH = 1920

    /** Item size the bound pages were last sized for; a layout at another size rebinds them. */
    private var sizedW = 0
    private var sizedH = 0
    private var layoutListener: View.OnLayoutChangeListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val layout = pageLayout?.takeIf { mode == Mode.PAGED } ?: PageLayout(twoPage && mode == Mode.PAGED, rtl)
    private val spread = layout.spread

    /**
     * True for one page a screen with two-file spreads merged ([PageLayout.joined]): only
     * those items are two-slot rows; a page alone shows as in any one-page layout.
     */
    private val merged = spread && !twoPage

    override fun getItemViewType(position: Int): Int = when {
        !spread || (merged && strip.parts(position).count { it != null } <= 1) -> SINGLE
        strip.joined(position) -> JOINED
        else -> ROW
    }

    /** A chapter's source, open while its pages can be addressed or are decoding. */
    private class Segment(
        val source: PageSource,
        var loads: AtomicInteger = AtomicInteger(0),
        @Volatile var wanted: Boolean = true,
        val closed: AtomicBoolean = AtomicBoolean(false)
    )

    /**
     * The chapters currently in the strip, in reading order. A continuous reader with
     * "auto next chapter" on appends the following chapter, so scrolling
     * simply continues into it instead of stopping at the chapter's end. Chapters
     * already read past are trimmed away without renumbering the decoded-page cache.
     *
     * The strip owns its sources: a chapter stays open while its pages can still be
     * addressed by absolute index, and is closed once it is trimmed off the strip or
     * the adapter is released, whichever comes last. Closing a chapter the moment it
     * is scrolled past would race with decodes that are still in flight for it.
     */
    private val strip = PageStrip(Segment(source), source.pageCount, layout)
    private val end get() = strip.end
    private var released = false

    /**
     * An item's [images], by slot, in [container]; [joined] when they show one picture, laid
     * over each other. In paged reading [turner] holds the container, to turn it ([turnsImage]).
     */
    inner class PageHolder(val container: View, val images: List<ZoomImageView>, val joined: Boolean = false, val turner: TurnFrame? = null) :
        RecyclerView.ViewHolder(turner ?: container) {
        /** The decode each image is waiting for, and the coroutine waiting for it. */
        internal val decodes = arrayOfNulls<Pending>(images.size)
        val waiters = arrayOfNulls<Job>(images.size)

        /** The part each image shows ([codeOf]), at whatever size, or [NO_PAGE]. */
        val shown = IntArray(images.size) { NO_PAGE }

        /** True where an image shows its page's small preview ([previewOf]), until anything better. */
        val rough = BooleanArray(images.size)

        /** True for an item of a column scrolled up to, come in over the list's top, until its own top shows. */
        var fromAbove = false

        /** What fills the room around the pages in paged reading, with [pageColors]. */
        internal val surround = if (turner == null) null else PageSurround(container as ViewGroup, images, joined).also { container.background = it }
    }

    override fun getItemCount(): Int = strip.itemCount

    /** As a continuous column scrolls, lets its images render their bands around what shows, and notes the items whose top shows. */
    private val bandScroll = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (dy != 0) sentTo = null
            for (image in images) if (image.isAttachedToWindow) image.updateBands()
            for (i in 0 until recyclerView.childCount) {
                val item = recyclerView.getChildAt(i)
                if (item.top >= 0) (recyclerView.getChildViewHolder(item) as? PageHolder)?.fromAbove = false
            }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recycler = recyclerView
        if (mode == Mode.CONTINUOUS) recyclerView.addOnScrollListener(bandScroll)
        recyclerView.addOnScrollListener(aiScroll)
        recyclerView.context.getSystemService(ActivityManager::class.java)?.let { am ->
            detailBudget = DetailStore.budget(ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem)
        }
        val listener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, _, oldRight, _ ->
            val w = right - left
            val h = bottom - top
            // Items of a column bound in this very layout are sized for it already, those kept are not.
            val widened = mode == Mode.CONTINUOUS && oldRight > oldLeft && w != oldRight - oldLeft
            if (w > 0 && h > 0 && (w != sizedW || h != sizedH || widened)) {
                sizedW = w
                sizedH = h
                laidOut(w, h)
                // Pages are decoded for the item size: show them again at the new one,
                // outside this layout pass.
                mainHandler.post { if (!released) resize() }
            }
        }
        layoutListener = listener
        recyclerView.addOnLayoutChangeListener(listener)
        if (mode == Mode.CONTINUOUS) learnAspect()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        layoutListener?.let { recyclerView.removeOnLayoutChangeListener(it) }
        layoutListener = null
        recyclerView.removeOnScrollListener(bandScroll)
        recyclerView.removeOnScrollListener(aiScroll)
        if (recycler === recyclerView) recycler = null
    }

    /** `[width, height]` of every item: the recycler's size, which items match, or a guess before it is measured. */
    private fun itemSize(): IntArray {
        val rv = recycler
        val w = rv?.width?.takeIf { it > 0 } ?: fallbackW
        val h = rv?.height?.takeIf { it > 0 } ?: fallbackH
        return intArrayOf(w, h)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val context = parent.context
        if (parent.width > 0 && parent.height > 0) {
            fallbackW = parent.width
            fallbackH = parent.height
        }
        if (viewType == ROW) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                // Slots are screen order, already flipped for RTL: do not inherit the
                // pager's RTL direction, which would mirror the row a second time.
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val left = makeImage(context)
            val right = makeImage(context)
            row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            row.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            return PageHolder(row, listOf(left, right), turner = turnerOf(row))
        }
        if (viewType == JOINED) {
            // Both pages over the whole item: the left one lays out both and takes the gestures.
            val frame = FrameLayout(context).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val left = makeImage(context)
            val right = makeImage(context)
            val whole = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            frame.addView(right, whole)
            frame.addView(left, FrameLayout.LayoutParams(whole))
            left.joinWith(right)
            return PageHolder(frame, listOf(left, right), joined = true, turner = turnerOf(frame))
        }
        val container = GapFrame(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val image = makeImage(context)
        container.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return PageHolder(container, listOf(image), turner = turnerOf(container))
    }

    /** Holds a page's image with the page gap around or below it, and gives the image the touches on the gap: tap zones reach the screen's edge. */
    private class GapFrame(context: Context) : FrameLayout(context) {
        @SuppressLint("ClickableViewAccessibility") // The image tells its own clicks.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val image = getChildAt(0) ?: return super.onTouchEvent(event)
            val dx = -image.left.toFloat()
            val dy = -image.top.toFloat()
            event.offsetLocation(dx, dy)
            return image.dispatchTouchEvent(event).also { event.offsetLocation(-dx, -dy) }
        }
    }

    /** In paged reading, a [TurnFrame] holding [content] as the item; null otherwise. */
    private fun turnerOf(content: View): TurnFrame? {
        if (mode != Mode.PAGED) return null
        content.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        return TurnFrame(content.context).apply {
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(content)
        }
    }

    private fun makeImage(context: Context): ZoomImageView = ZoomImageView(context).apply {
        doubleTapEnabled = doubleTapZoom
        flingEnabled = fling
        startAtRight = rtl
        zoomScaling = this@PageAdapter.zoomScaling
        onTap = { x, y -> tapped(this, x, y) }
        this@PageAdapter.tapsAtOnce?.let { at -> tapsAtOnce = { x, y -> inList(this, x, y) { lx, ly -> at(lx, ly) } } }
        if (this@PageAdapter.onLongPress != null) onLongPress = { pressed(this) }
        verticalDrag = this@PageAdapter.verticalDrag
        look = this@PageAdapter.look
        backing = this@PageAdapter.backing
        if (mode == Mode.CONTINUOUS) viewport = { out -> listArea(this, out) }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        ViewCompat.setAccessibilityDelegate(this, PageAccess(this))
        images += this
    }

    /** Puts the list's area into [out] in [image]'s coordinates; false while it is not in the list. */
    private fun listArea(image: View, out: Rect): Boolean {
        val list = recycler ?: return false
        if (!image.isAttachedToWindow) return false
        out.set(0, 0, list.width, list.height)
        return try {
            list.offsetRectIntoDescendantCoords(image, out)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /**
     * Scrolls the page of [tallPages] item [position] shows alone by most of a screen,
     * [forward] or back, gliding; false when it shows none or is already at that end.
     */
    fun scrollTall(position: Int, forward: Boolean): Boolean {
        val image = tallImage(position) ?: return false
        return image.scrollPage(if (forward) TALL_STEP else -TALL_STEP)
    }

    /**
     * Shows the page of [tallPages] item [position] shows alone from its top, or from its
     * bottom when [atBottom] (turned back to), now if it is bound, else once it is. A page
     * not yet known tall lands at its bottom once it is ([bottomOnceTall]).
     */
    fun landTall(position: Int, atBottom: Boolean) {
        if (mode != Mode.PAGED) return
        val part = strip.parts(position).filterNotNull().singleOrNull()
        bottomOnceTall = if (atBottom && part != null && part.page !in tallPages) part.page else NO_PAGE
        fromBottom = if (atBottom && part != null && part.page in tallPages) part.page else NO_PAGE
        land(position, atBottom)
    }

    /**
     * Readies the items beside [position] as a swipe starts, as turning to them does: a page
     * of [tallPages] before it shows from its bottom, one after it from its top. Where the
     * swipe ends says which shows bound again ([turnedTo]).
     */
    fun swipingFrom(position: Int) {
        if (mode != Mode.PAGED) return
        bottomOnceTall = NO_PAGE
        land(position + 1, atBottom = false)
        land(position - 1, atBottom = true)
    }

    /**
     * The pager shows item [position] now, turned [back] to or on: its page of [tallPages],
     * bound again, shows from its bottom or its top, as it landed.
     */
    fun turnedTo(position: Int, back: Boolean) {
        if (mode != Mode.PAGED) return
        bottomOnceTall = NO_PAGE
        val part = strip.parts(position).filterNotNull().singleOrNull()
        fromBottom = if (back && part != null && part.page in tallPages) part.page else NO_PAGE
    }

    /** The pager came to rest: landings readied for a swipe that went elsewhere are dropped. */
    fun settled() = landings.clear()

    /** Shows the page of [tallPages] item [position] shows alone from its top or [atBottom]: now if it is attached, else once it is ([landings]). */
    private fun land(position: Int, atBottom: Boolean) {
        if (position !in 0 until itemCount) return
        val page = strip.parts(position).filterNotNull().singleOrNull()?.page?.takeIf { it in tallPages } ?: return
        val image = tallImage(position)
        if (image == null) {
            landings[page] = atBottom
            return
        }
        landings.remove(page)
        image.startAtBottom = atBottom
        image.fit()
    }

    /** An item attached again shows its pages processed since ([showProcessed]) and lands its tall page as [landings] says, before it shows. */
    override fun onViewAttachedToWindow(holder: PageHolder) {
        super.onViewAttachedToWindow(holder)
        holder.fromAbove = recycler?.let { it.childCount > 1 && it.getChildAt(0) === holder.itemView } == true
        showProcessed(holder)
        if (landings.isEmpty()) return
        for (image in holder.images) {
            if (image.visibility == View.GONE) continue
            val atBottom = landings.remove(pageOf[image] ?: continue) ?: continue
            image.startAtBottom = atBottom
            image.fit()
        }
    }

    /**
     * Shows the processed bitmap of each page [holder] shows plain: an item bound ahead and kept
     * off screen misses [enhanced], which reaches only the attached items, and comes back unbound.
     */
    private fun showProcessed(holder: PageHolder) {
        for (slot in holder.images.indices) {
            val image = holder.images[slot]
            if (image.visibility == View.GONE) continue
            val key = (image.detailSource as? SlotDetail)?.key ?: continue
            if (holder.shown[slot] != key.code || key !in processed) continue
            val bitmap = cache.get(key) ?: continue
            if ((image.drawable as? BitmapDrawable)?.bitmap !== bitmap) showBitmap(holder, slot, key, bitmap)
        }
    }

    /** The image of the page of [tallPages] item [position] shows alone, when it is bound. */
    private fun tallImage(position: Int): ZoomImageView? {
        if (mode != Mode.PAGED) return null
        val part = strip.parts(position).filterNotNull().singleOrNull() ?: return null
        if (part.page !in tallPages) return null
        val holder = recycler?.findViewHolderForAdapterPosition(position) as? PageHolder ?: return null
        return holder.images.firstOrNull { it.visibility != View.GONE && pageOf[it] == part.page }
    }

    /** The source of the chapter being read; others are laid in behind it, or above it while they still show. */
    internal var current: PageSource = source

    /** The page each image last showed, by its number in the strip. */
    private val pageOf = WeakHashMap<ZoomImageView, Int>()

    /**
     * Passes on a long-press of [image] as its page in the chapter being read ([current]);
     * -1 for a page of another chapter, or none.
     */
    private fun pressed(image: ZoomImageView) {
        onLongPress?.invoke(pageRead(image))
    }

    /** The page [image] shows, counted in the chapter being read ([current]); -1 for a page of another chapter, or none. */
    private fun pageRead(image: ZoomImageView): Int {
        val page = pageOf[image] ?: -1
        val read = strip.chapters.find { it.value.source === current }
        return if (read != null && page in read.first until read.first + read.count) page - read.first else -1
    }

    /** What accessibility services call the page [image] shows: its number, in a chapter beside the one being read after which that is; null for none. */
    private fun pageName(image: ZoomImageView): String? {
        val page = pageOf[image]?.takeIf { it >= 0 } ?: return null
        val chapter = strip.chapters.lastOrNull { page >= it.first } ?: return null
        val context = image.context
        val number = context.getString(R.string.page_number, page - chapter.first + 1)
        val read = strip.chapters.find { it.value.source === current }
        if (read == null || read === chapter) return number
        return listOf(context.getString(if (chapter.first > read.first) R.string.open_next_chapter else R.string.open_prev_chapter), number).listed(context)
    }

    /** Names a page's image ([pageName]) to accessibility services, with what its placeholder says when it could not be loaded, said at once to who is on it; their click is a tap in the middle, clear of the tap zones. */
    private inner class PageAccess(private val image: ZoomImageView) : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            val card = image.drawable as? ErrorPageDrawable
            pageName(image)?.let { info.contentDescription = listOfNotNull(it, card?.title, card?.reason).listed(image.context) }
            if (card != null && image.isAccessibilityFocused) info.liveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            info.isClickable = true
            info.addAction(AccessibilityActionCompat.ACTION_CLICK)
            if (onLongPress != null) info.addAction(AccessibilityActionCompat.ACTION_LONG_CLICK)
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            when (action) {
                AccessibilityNodeInfoCompat.ACTION_CLICK -> onTap(0.5f, 0.5f)
                AccessibilityNodeInfoCompat.ACTION_LONG_CLICK -> pressed(image)
                else -> return super.performAccessibilityAction(host, action, args)
            }
            return true
        }
    }

    private val tapAt = IntArray(2)
    private val listAt = IntArray(2)

    /**
     * Passes on a tap at ([x], [y]), fractions of [image], as fractions of the list's
     * area, so the zones span the screen even across a spread's two pages.
     */
    private fun tapped(image: ZoomImageView, x: Float, y: Float) = inList(image, x, y, onTap)

    /**
     * Calls [to] with ([x], [y]), fractions of [image], as fractions of the list's area: a
     * turned image's along the device's axes, so tap zones stay with the device.
     */
    private inline fun <T> inList(image: ZoomImageView, x: Float, y: Float, to: (Float, Float) -> T): T {
        val list = recycler
        if (list == null || list.width <= 0 || list.height <= 0) return to(x, y)
        // The image's own origin on screen, wherever a turn put it.
        image.getLocationOnScreen(tapAt)
        list.getLocationOnScreen(listAt)
        val ix = x * image.width
        val iy = y * image.height
        return to(
            (tapAt[0] - listAt[0] + TurnFrame.deviceX(image.turn, ix, iy)) / list.width,
            (tapAt[1] - listAt[1] + TurnFrame.deviceY(image.turn, ix, iy)) / list.height
        )
    }

    @SuppressLint("RecyclerView") // prefetchFrom keeps position as the read-ahead start; forget() moves it with removals.
    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        // Turned before it shows: a page slides in as it will stay.
        holder.turner?.let { turner ->
            turnable.add(holder)
            turner.turn = turnOf(position)
            for (image in holder.images) image.turn = turner.turn
        }
        // A one-page item of a merged layout has one image for its row's first slot.
        val parts = strip.parts(position).let { if (holder.images.size < it.size) arrayOf(it.firstOrNull { p -> p != null }) else it }
        for (slot in parts.indices) {
            val part = parts[slot]
            // A lone page of a spread takes the whole row.
            if (holder.images.size > 1) holder.images[slot].visibility = if (part == null) View.GONE else View.VISIBLE
            bindImage(holder, slot, part)
        }
        fillAround(holder)
        // The first pages shown go first: reading ahead waits until they are measured and decoded.
        if (!shownOnce && (holder.decodes.any { it != null && it.deferred.isActive } || parts.any { it != null && it.page in measuring })) {
            prefetchFrom = position
            preloadWaits = true
        } else {
            preloadWaits = false
            prefetchAfter(position)
        }
    }

    /**
     * Lays the pages of [next] in behind the ones already shown, so a strip reader
     * rolls from this chapter's last page straight into the next one. Refused in
     * paged mode, whose pages are laid out two at a time and never rolled over.
     * Main thread only.
     */
    fun append(next: PageSource): Boolean {
        if (released) return false
        val added = strip.append(Segment(next), next.pageCount) ?: return false
        notifyItemRangeInserted(added.first, added.count())
        return true
    }

    /**
     * Forgets every strip item before item [position] (a chapter that was read
     * past), leaving item 0 to show that page. Keeps the decoded-page cache valid
     * because pages are addressed by their absolute number, not by item index.
     * Main thread only.
     */
    fun dropTo(position: Int) = forget(strip.dropTo(position))

    /**
     * Undoes an append: throws away every chapter starting at item [position] (used
     * when "auto next chapter" is switched off again mid-chapter). Main thread only.
     */
    fun dropAfter(position: Int) = forget(strip.dropAfter(position))

    /**
     * Applies a trim, closing the chapters leaving the strip. A chapter stays open
     * while its pages can still be addressed by absolute index, so only the item
     * range changes while it is merely trimmed from the layout.
     */
    private fun forget(removal: PageStrip.Removal<Segment>?) {
        removal ?: return
        removal.chapters.forEach { retire(it) }
        prefetchFrom = removal.moved(prefetchFrom)
        readingAt = removal.moved(readingAt)
        sampleItem = removal.moved(sampleItem)
        sentTo = sentTo?.let { (item, top) -> removal.moved(item).takeIf { it >= 0 }?.let { intArrayOf(it, top) } }
        notifyItemRangeRemoved(removal.position, removal.count)
    }

    /** Releases a chapter once it is no longer wanted and no decodes are in flight. */
    private fun retire(seg: Segment) {
        seg.wanted = false
        if (seg.loads.get() == 0) closeOnce(seg)
    }

    private fun closeOnce(seg: Segment) {
        if (seg.closed.compareAndSet(false, true)) {
            runCatching { seg.source.close() }
        }
    }

    /** Decrements the load count; closes the source if no more wanted and no more loads. */
    private fun releaseLoad(seg: Segment) {
        if (seg.loads.decrementAndGet() == 0 && !seg.wanted) closeOnce(seg)
    }

    override fun onViewRecycled(holder: PageHolder) {
        super.onViewRecycled(holder)
        turnable.remove(holder)
        details.drop(detailKeys(holder))
        for (i in holder.images.indices) {
            stopWaiting(holder, i)
            clearImage(holder, i)
        }
        fillAround(holder)
    }

    /** An item scrolled off screen gives up its pages' full detail. */
    override fun onViewDetachedFromWindow(holder: PageHolder) {
        super.onViewDetachedFromWindow(holder)
        details.drop(detailKeys(holder))
    }

    // ------------------------------------------------------------------ detail

    /** Full-detail pages for the item being zoomed, and processed ones for the pages near the one read ([detailRank]). */
    private val details = DetailStore<PageKey>(scope, AppDispatchers.io).also {
        it.rank = ::detailRank
        it.coming = ::detailComing
    }

    /** Memory the full-detail pages may take; set from the device's RAM once attached. */
    private var detailBudget = DetailStore.MAX_BUDGET
        set(value) {
            field = value
            details.budget = value
            details.trim()
        }

    /**
     * How near [key]'s page is to the item read, for the processed details kept
     * ([DetailStore.rank]): the item read, the next, the one before, then the items after as far
     * as AI work may start ahead ([AiLead.MAX] + 1); none further.
     */
    private fun detailRank(key: PageKey): Int? {
        if (readingAt < 0) return null
        val d = strip.positionOf(key.part) - readingAt
        return when {
            d == 0 -> 0
            d == -1 -> 2
            d in 1..AiLead.MAX + 1 -> 2 * d - 1
            else -> null
        }
    }

    /** Pages shown processed whose processed detail is being made again for a zoom ([wantDetail]); read on the AI thread. */
    private val remakes: MutableSet<PageKey> = ConcurrentHashMap.newKeySet()

    /** Pages whose processed detail is being read back from disk for a zoom ([wantDetail]), off the AI thread. Main thread only. */
    private val readBacks = HashMap<PageKey, Job>()

    /**
     * Gets [key]'s processed detail again, the zoom falling back to the plain page's meanwhile
     * (to the page as shown where [enlargesPage] says),
     * when its page shows processed but its processed detail was let go of (or it was read back
     * from disk without one, or made at its reading size, which leaves none, or one too small for
     * a zoom that shows the page [width] px wide): read back from disk at once when kept there, off the AI thread,
     * else made again by the models ahead of the pages read ahead ([wantAi]); once per page
     * until it comes or the page leaves AI work's reach and is no longer [zoomedOnScreen].
     */
    private fun wantDetail(key: PageKey, width: Double = 0.0) {
        val e = enhancer ?: return
        if (released || key !in processed || key in remakes || key in readBacks) return
        if (details.made(detailKey(key))) {
            val holds = readWidth(detailKey(key))
            // A tile's sides are rounded to whole pixels.
            if (holds == 0 || width <= holds + 1) return
        }
        val page = aiPageOf(key)
        if (page != null && e.keepsDetail(page.source, page.index, key.target, page.width, page.height)) {
            readBack(e, key, page)
            return
        }
        remake(key)
    }

    /** How wide the processed detail held by [detailKey] is when made at its page's reading size ([ProcessedDetail.readWidth]); 0 for any other, or none. */
    private fun readWidth(detailKey: PageKey): Int = (details.madeFor(detailKey) as? ProcessedDetail)?.readWidth ?: 0

    /** Lets go of the processed detail held for [key]'s page if it was made at the reading size of another fit. */
    private fun dropOtherReading(key: PageKey) {
        val held = detailKey(key)
        if (readWidth(held) > 0 && madeFrom[held]?.key != key) details.dropMade(listOf(held))
    }

    /**
     * True when a zoom on [key]'s page enlarges the page as it shows: a model made it at its
     * reading size ([PageEnhancer.readsReduced]) and no processed detail of it is held. The plain
     * page's detail never shows over it, as it has the dots the model took away; so it stays
     * where the page is not made whole (refused, or failed).
     */
    private fun enlargesPage(key: PageKey): Boolean = !details.made(detailKey(key)) && madeReduced(key)

    /** True when [key]'s page shows as a model made it at its reading size ([PageEnhancer.readsReduced]). */
    private fun madeReduced(key: PageKey): Boolean {
        if (key !in processed) return false
        val e = enhancer ?: return false
        val page = aiPageOf(key) ?: return false
        return e.readsReduced(page.source, page.index, key.target, page.width, page.height)
    }

    /** True while a view on screen, or one a swipe brings in, shows [key]'s page zoomed in. */
    private fun zoomedOnScreen(key: PageKey): Boolean =
        images.any { it.isAttachedToWindow && it.isZoomed && (it.detailSource as? SlotDetail)?.key == key }

    /** Tells [enhancer] that [key]'s page was zoomed in: its book's zoom details are kept on disk from now on ([PageEnhancer.zoomed]). */
    private fun zoomedIn(key: PageKey) {
        val e = enhancer ?: return
        val chapter = strip.chapterOf(key.page)
        if (key.page >= chapter.first) e.zoomed(chapter.value.source, key.page - chapter.first)
    }

    /** Has the models make [key]'s processed detail again ([wantDetail]). */
    private fun remake(key: PageKey) {
        remakes += key
        ai?.forget(key)
        wantAi()
    }

    /** Reads [key]'s page and processed detail back from disk off the AI thread, so no page under way delays it; made again when that fails. */
    private fun readBack(e: PageEnhancer, key: PageKey, page: AiPage) {
        // Started once it is noted: a read that ends before the caller suspends goes on inline.
        val reading = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            val done = withContext(readBackIo) {
                runCatching { e.readBack(page.source, page.index, key.target, page.width, page.height, page.detailBytes) }.getOrNull()
            }
            if (readBacks[key] !== self) {
                done?.detail?.release()
                return@launch
            }
            readBacks -= key
            if (done != null) enhanced(key, done, page) else remake(key)
        }
        readBacks[key] = reading
        reading.start()
    }

    /** Stops reading processed details back ([readBack]), as when what made them changed: a zoom asks again. */
    private fun stopReadBacks() {
        readBacks.values.forEach { it.cancel() }
        readBacks.clear()
    }

    /** The pages [holder] shows at full detail, or could, by [detailKey]. */
    private fun detailKeys(holder: PageHolder): List<PageKey> =
        holder.images.mapNotNull { (it.detailSource as? SlotDetail)?.detailKey }

    /**
     * The full-detail pages [holder] keeps: its own, and those of every image drawing bands,
     * which a column may show two of at once.
     */
    private fun keptKeys(holder: PageHolder): List<PageKey> = detailKeys(holder) + bandKeys()

    /** The full-detail pages of every image drawing bands. */
    private fun bandKeys(): List<PageKey> =
        images.filter { it.isAttachedToWindow && it.hasBands }.mapNotNull { (it.detailSource as? SlotDetail)?.detailKey }

    /**
     * What [key]'s full detail is held by: its page and how it is cropped and scaled, not
     * its size or fit ([Target.detail]), so a zoom after a new fit finds it still loaded.
     */
    private fun detailKey(key: PageKey) =
        PageKey(
            key.page,
            Target(
                autoCrop = key.target.autoCrop, linear = key.target.linear, capPixels = key.target.capPixels, half = key.target.half,
                box = key.target.box, scaling = key.target.scaling
            )
        )

    /**
     * The detail of [key]'s page, shown in [holder], for its image's settled zooms, and for
     * its [bands] when its bitmap is a stand-in for a page larger than one bitmap.
     */
    private inner class SlotDetail(private val holder: PageHolder, val key: PageKey, override val bands: Boolean = false) :
        ZoomImageView.DetailSource {
        val detailKey = detailKey(key)

        override fun prepare() {
            if (released) return
            dropOtherReading(key)
            if (enlargesPage(key)) details.zoom(detailKey, keptKeys(holder)) else details.prepare(detailKey, keptKeys(holder), loader())
            wantDetail(key)
        }

        override fun render(region: Region, width: Int, height: Int, done: (Bitmap) -> Unit): (() -> Unit)? {
            if (released) return {}
            dropOtherReading(key)
            val job = if (enlargesPage(key)) {
                details.zoom(detailKey, keptKeys(holder))
                null
            } else {
                details.render(
                    detailKey, keptKeys(holder), loader(), { frozen(it.render(region, width, height, linear, zoomScaling)) }, zoom = true, done = done
                )
            }
            wantDetail(key, width / region.width)
            zoomedIn(key)
            return job?.let { { it.cancel() } }
        }

        override fun renderBand(region: Region, width: Int, height: Int, dropped: () -> Unit, done: (Bitmap?) -> Unit): () -> Unit {
            if (released) return {}
            val job = details.render(
                detailKey, keptKeys(holder), loader(), { frozen(it.render(region, width, height, linear, pageScaling)) },
                failed = { done(null) }, dropped = dropped, done = done
            )
            return { job.cancel() }
        }

        /**
         * Loads the page at full detail within its share of [detailBudget], split between the
         * pages shown and those kept beside them ([keptKeys]); a page drawn in [bands] may be
         * kept beside another's, so it takes half at most.
         */
        fun loader(): () -> PageDetail {
            val chapter = strip.chapterOf(key.page)
            val source = chapter.value.source
            val index = key.page - chapter.first
            val shown = holder.images.filter { it.visibility != View.GONE }
            val kept = (shown.mapNotNull { (it.detailSource as? SlotDetail)?.detailKey } + bandKeys() + detailKey).distinct().size
            val maxBytes = detailBudget / maxOf(shown.size, kept, if (bands) BANDED_SHARES else 1)
            return { source.loadDetail(index, key.target, maxBytes) }
        }
    }

    /** Frees the full-detail pages, once drawn where a zoom waits for one; zooms that settle later load them again. */
    fun trimMemory() = details.letGo()

    // ------------------------------------------------------------------ binding

    private fun bindImage(holder: PageHolder, slot: Int, part: PageLayout.Part?) {
        val image = holder.images[slot]
        stopWaiting(holder, slot)
        val pageIndex = part?.page ?: NO_PAGE
        pageOf[image] = pageIndex
        ReadProbes.current?.bound(image, if (part == null || pageIndex >= end) NO_PAGE else pageIndex)
        // A view used again starts a page from its top unless that page was turned back to.
        image.startAtBottom = pageIndex >= 0 && pageIndex == fromBottom
        if (part == null || pageIndex < 0 || pageIndex >= end) {
            clearImage(holder, slot)
            return
        }
        image.look = look
        prepareContainer(holder, pageIndex)

        val code = codeOf(part)
        val slotType = slotOf(part)
        val key = keyFor(part)
        if (key == null) {
            // The pair's shared crop waits for what auto-crop finds on both pages.
            measureItem(part)
            image.setFitGeometry(null, if (holder.joined) 0.5f else alignOf(slotType))
            if (holder.shown[slot] != code) {
                val standIn = cache.snapshot().entries.lastOrNull { it.key.code == code }
                if (standIn != null) applyBitmap(holder, slot, standIn.key, standIn.value, exact = false) else clearImage(holder, slot)
            }
            return
        }
        if (holder.joined) image.setFitGeometry(joinedBoxOf(key), 0.5f) else image.setFitGeometry(fitBoxOf(key, slotType), alignOf(slotType))
        val cached = cache.get(key)
        if (cached != null) {
            showBitmap(holder, slot, key, cached)
            return
        }
        permanentFailure(key)?.let {
            applyFailure(holder, slot, it)
            return
        }
        // The page at another size stands in, scaled to the new one, until that arrives.
        if (holder.shown[slot] == code) {
            takeFit(image, fitOf(pageIndex))
            ReadProbes.current?.shown(image, pageIndex, exact = false)
        } else {
            val standIn = cache.snapshot().entries.lastOrNull { it.key.code == code }
            if (standIn != null) applyBitmap(holder, slot, standIn.key, standIn.value, exact = false) else clearImage(holder, slot)
        }
        if (holder.shown[slot] == code) timing.standIn(image)
        // An output made at another fit's reading size may be too small for this one.
        dropOtherReading(key)
        if (holder.shown[slot] == code && details.loaded(detailKey(key))) {
            renderFromDetail(holder, slot, key)
            return
        }
        decodeInto(holder, slot, key)
    }

    /** Decodes [key]'s page and shows it in [slot], or why it failed. */
    private fun decodeInto(holder: PageHolder, slot: Int, key: PageKey) {
        // A quick preview read from the book races the page's own read and decode: worth it on
        // opening, or while the decode waits for a decoder; never beside a decode under way.
        val quick = !shownOnce || pending[key]?.let { !it.started } ?: (gate.availablePermits == 0)
        val entry = request(key, shown = true)
        holder.decodes[slot] = entry
        holder.waiters[slot] = scope.launch {
            // Its small preview, read beside the decodes and cut as the page shows, stands in until anything better does.
            if (holder.shown[slot] != key.code && previewShows(key.target)) launch {
                val chapter = strip.chapterOf(key.page)
                val preview = withContext(AppDispatchers.io) {
                    previewOf(chapter.value.source, key.page - chapter.first, quick)?.let { runCatching { previewPart(it, key.target) }.getOrNull() }
                } ?: return@launch
                if (entry.deferred.isActive && holder.shown[slot] != key.code) {
                    applyBitmap(holder, slot, key, preview, exact = false)
                    holder.rough[slot] = true
                }
            }
            // A smaller version of the page, when its decode yields one first, shows until it is done.
            launch {
                val standIn = entry.standIn.await() ?: return@launch
                if (!entry.deferred.isActive || holder.shown[slot] == key.code && !holder.rough[slot]) return@launch
                val image = holder.images[slot]
                if (image.isZoomed && holder.shown[slot] == key.code) {
                    image.swapBitmap(standIn, slotDetail(holder, key, standIn))
                    holder.rough[slot] = false
                } else {
                    applyBitmap(holder, slot, key, standIn, exact = false)
                }
            }
            val decoded = entry.deferred.await()
            if (decoded == null) {
                failures[key.page]?.let { applyFailure(holder, slot, it) }
                return@launch
            }
            // The page may be processed by now, its bitmap cached in place of the decoded one.
            val bitmap = cache.get(key) ?: decoded
            showBitmap(holder, slot, key, bitmap)
            updateLongStripAspect(holder, key.page, bitmap)
        }
    }

    /**
     * Makes [key]'s bitmap from the full detail held for the page shown in [slot], as a
     * settled zoom would, instead of decoding the page again; decodes it when that render
     * fails or the detail is dropped first. Once cached, AI work goes on as after a decode.
     */
    private fun renderFromDetail(holder: PageHolder, slot: Int, key: PageKey) {
        val shown = (holder.images[slot].drawable as? BitmapDrawable)?.bitmap
        if (shown == null) {
            decodeInto(holder, slot, key)
            return
        }
        val plan = key.target.plan(shown.width.toDouble(), shown.height.toDouble())
        val detail = SlotDetail(holder, key, key.target.bandsAt(shown.width.toDouble(), shown.height.toDouble()))
        // [failed] can run before [DetailStore.render] returns, the decode then waited on.
        var decoding = false
        val job = details.render(detail.detailKey, keptKeys(holder), detail.loader(), {
            frozen(it.render(WHOLE_PAGE, plan.width, plan.height, linear, pageScaling)) to (it is ProcessedDetail)
        }, failed = {
            decoding = true
            decodeInto(holder, slot, key)
        }) { (bitmap, made) ->
            holder.waiters[slot] = null
            cache.put(key, bitmap)
            // Made from a model's output: the page shows processed at its new size.
            if (made) processed += key
            if (holder.shown[slot] == key.code) showBitmap(holder, slot, key, bitmap)
            // Cached at its new size, as a page decoded: AI work goes on from it.
            wantAi()
        }
        if (!decoding) holder.waiters[slot] = job
    }

    /** Where [part] sits in its item: alone, or on the left or right of a pair. */
    private fun slotOf(part: PageLayout.Part): PageTargets.Slot {
        if (!spread) return PageTargets.Slot.ALONE
        val parts = layout.parts(layout.itemOf(part), end)
        return when {
            parts.count { it != null } <= 1 -> PageTargets.Slot.ALONE
            parts[0] == part -> PageTargets.Slot.LEFT
            else -> PageTargets.Slot.RIGHT
        }
    }

    /** Paired pages meet at the gutter; a page alone is centered. */
    private fun alignOf(slot: PageTargets.Slot): Float = when (slot) {
        PageTargets.Slot.LEFT -> 1f
        PageTargets.Slot.RIGHT -> 0f
        PageTargets.Slot.ALONE -> 0.5f
    }

    /** The box a paired page with a shared crop fits into at fit screen: its target, of the pair's one height. */
    private fun fitBoxOf(key: PageKey, slot: PageTargets.Slot): IntArray? {
        val t = key.target
        if (slot == PageTargets.Slot.ALONE || fitOf(key.page) != ZoomImageView.FitMode.SCREEN || t.box == null) return null
        return if (t.width > 0 && t.height > 0) intArrayOf(t.width, t.height) else null
    }

    /**
     * The box two pages shown as one ([ZoomImageView.joinWith]) fit into at fit screen: the
     * item's width (its height when the picture is turned) and the one height of [key]'s
     * pair, when it has one ([fitBoxOf]).
     */
    private fun joinedBoxOf(key: PageKey): IntArray? {
        val t = key.target
        if (fitOf(key.page) != ZoomImageView.FitMode.SCREEN || t.box == null || t.height <= 0) return null
        val across = if (turnOf(layout.itemOf(key.part)) != 0) 1 else 0
        return intArrayOf(itemSize()[across], t.height)
    }

    /**
     * The decode [part] needs now: its exact on-screen size for the current item size,
     * fit mode and place in a spread, so it is drawn at 1:1. With auto-crop, a paired page
     * takes the crop it shares with its partner ([PairCrop]) and, at fit screen, the pair's
     * one height; null until both pages are measured ([measureItem]).
     */
    private fun keyFor(part: PageLayout.Part): PageKey? {
        learnSize()
        val (w, h) = sizeFor(part)
        val slot = slotOf(part)
        val view = PageTargets.viewSize(mode, spread && !merged, w, h, spacingPx, slot)
        val fit = fitOf(part.page)
        var target = PageTargets.target(mode, fit, view[0], view[1], autoCrop, linear, pageScaling)
        if (part.half != Half.WHOLE) target = target.copy(half = part.half)
        if (slot == PageTargets.Slot.ALONE || !autoCrop || fit == ZoomImageView.FitMode.STRETCH) return PageKey(part.page, target)
        val parts = layout.parts(layout.itemOf(part), end)
        val left = parts[0] ?: return PageKey(part.page, target)
        val right = parts[1] ?: return PageKey(part.page, target)
        val foundLeft = bounds[left.page] ?: return null
        val foundRight = bounds[right.page] ?: return null
        // The halves of one picture keep their gutter edges whole.
        val (boxLeft, boxRight) = PairCrop.boxes(foundLeft.box, foundRight.box, spread = layout.joined(layout.itemOf(part)))
        if (fit == ZoomImageView.FitMode.SCREEN) {
            val la = foundLeft.aspect(boxLeft)
            val ra = foundRight.aspect(boxRight)
            if (la > 0 && ra > 0) target = target.copy(height = PageTargets.pairHeight(w, h, la, ra))
        }
        return PageKey(part.page, target.copy(box = if (slot == PageTargets.Slot.LEFT) boxLeft else boxRight))
    }

    /** Pages whose crop [measure] is finding. */
    private val measuring = HashSet<Int>()

    /** Measures the crop of each page of [part]'s item that has none yet. */
    private fun measureItem(part: PageLayout.Part) {
        for (p in layout.parts(layout.itemOf(part), end)) if (p != null && bounds[p.page] == null) measure(p.page)
    }

    /**
     * Finds what auto-crop takes off [page], with a decode sampled down to about
     * [MEASURE_PIXELS] and then to a tiny bitmap that is thrown away; then binds its item
     * again, or preloads it when it is ahead ([prefetchAfter]). A page with no blank
     * border, or one that does not decode, crops alone.
     */
    private fun measure(page: Int) {
        if (released || !measuring.add(page)) return
        val chapter = strip.chapterOf(page)
        val seg = chapter.value
        seg.loads.incrementAndGet()
        // Starts at once: it asks for a decoder in call order, and its finally runs even when a
        // release comes next.
        scope.launch {
            try {
                withContext(measureQueue) {
                    gate.withPermit {
                        withContext(measureIo) {
                            runCatching {
                                Decoders.measuring({ box, w, h -> bounds[page] = PageBounds.Found(box, w, h) }) {
                                    seg.source.loadPage(page - chapter.first, MEASURE).recycle()
                                }
                            }
                        }
                    }
                }
                // Queued on the main thread, so the item can be rebound: an IO part that ends before
                // this thread suspends goes on at once, inside the bind that asked, mid-layout.
                withContext(AppDispatchers.mainQueued) {}
            } finally {
                releaseLoad(seg)
                measuring.remove(page)
            }
            if (bounds[page] == null) bounds[page] = PageBounds.Found(Box.FULL, 0, 0)
            notifyItemChanged(layout.itemOf(PageLayout.Part(page)), RESIZE)
            // An item not bound yet waits for no bind: its pages are asked for here, unless the
            // first pages shown are still coming (their item binds again with this crop).
            if (!released && prefetchFrom >= 0 && !preloadWaits) prefetchAfter(prefetchFrom)
        }
    }

    /** Runs a decode of [key], keeping what its auto-crop finds for pairs to share. */
    private fun <T> learning(key: PageKey, decode: () -> T): T =
        if (mode == Mode.PAGED && key.target.autoCrop && key.target.box == null) {
            Decoders.measuring({ box, w, h -> bounds[key.page] = PageBounds.Found(box, w, h) }, decode)
        } else {
            decode()
        }

    /** Forgets the decode [slot] was waiting for; abandons it if nobody else wants it. */
    private fun stopWaiting(holder: PageHolder, slot: Int) {
        timing.done(holder.images[slot])
        holder.waiters[slot]?.cancel()
        holder.waiters[slot] = null
        val entry = holder.decodes[slot] ?: return
        holder.decodes[slot] = null
        entry.waiters--
        if (entry.waiters <= 0 && !entry.prefetch && entry.deferred.isActive) {
            entry.deferred.cancel()
            if (pending[entry.key] === entry) pending.remove(entry.key)
            // A page read ahead holds AI work ahead back only while it decodes; asked outside any layout pass.
            scope.launch(AppDispatchers.mainQueued) { wantAi() }
        }
    }

    /** Applies the per-mode container geometry: a column item's height with its gap below, or page spacing. */
    private fun prepareContainer(holder: PageHolder, pageIndex: Int) {
        if (mode == Mode.CONTINUOUS) {
            applyHeight(holder.container, longStripHeight(pageIndex))
            holder.container.setPadding(0, 0, 0, spacingPx)
        } else if (holder.container is FrameLayout && !holder.joined) {
            holder.container.setPadding(spacingPx, spacingPx, spacingPx, spacingPx)
        }
    }

    /**
     * Shows [bitmap], made for [key]: in place of the same page at another size, where
     * and as large as that one shows; otherwise fitted. A page a model made at its reading size
     * takes the plain page's zoom tile away with it: that has the dots the model took away.
     */
    private fun showBitmap(holder: PageHolder, slot: Int, key: PageKey, bitmap: Bitmap) {
        val image = holder.images[slot]
        val plainBefore = image.sharpensPage
        image.sharpensPage = key !in processed
        val fit = fitOf(key.page)
        when {
            holder.shown[slot] != key.code -> applyBitmap(holder, slot, key, bitmap, exact = true)
            (image.drawable as? BitmapDrawable)?.bitmap === bitmap -> takeFit(image, fit)
            else -> {
                // A cached bitmap can arrive at once, before the stand-in took the new fit.
                takeFit(image, fit)
                image.swapBitmap(bitmap, slotDetail(holder, key, bitmap), keepTile = !(plainBefore && madeReduced(key)))
            }
        }
        places.remove(key.part)
        ReadProbes.current?.shown(image, key.page, exact = true)
        timing.done(image)
        learnEdges(key, bitmap)
        fillAround(holder)
    }

    /** Fits the page [image] shows anew only for another [fit]: bound again at the same one, it keeps its zoom and place. */
    private fun takeFit(image: ZoomImageView, fit: ZoomImageView.FitMode) {
        if (image.fitMode != fit) image.setFitMode(fit)
    }

    /**
     * Shows [bitmap], decoded for [key], the page's final bitmap when [exact] rather than a
     * stand-in; settled zooms re-render it from the page's full detail.
     */
    private fun applyBitmap(holder: PageHolder, slot: Int, key: PageKey, bitmap: Bitmap, exact: Boolean) {
        val image = holder.images[slot]
        // A page a model made is never sharpened, zoomed in either.
        image.sharpensPage = key !in processed
        image.setImageBitmap(bitmap)
        image.setFitMode(fitOf(key.page))
        image.detailSource = slotDetail(holder, key, bitmap)
        places[key.part]?.let {
            image.startPlace = it
            image.fit()
        }
        holder.shown[slot] = key.code
        holder.rough[slot] = false
        learnEdges(key, bitmap)
        fillAround(holder)
        if (!exact) ReadProbes.current?.shown(image, key.page, exact = false)
    }

    /** The detail of [key]'s page shown as [bitmap]: drawn in bands when [bitmap] stands in for a page larger than one bitmap. */
    private fun slotDetail(holder: PageHolder, key: PageKey, bitmap: Bitmap) =
        SlotDetail(holder, key, key.target.bandsAt(bitmap.width.toDouble(), bitmap.height.toDouble()))

    private fun clearImage(holder: PageHolder, slot: Int) {
        val image = holder.images[slot]
        timing.done(image)
        image.detailSource = null
        image.setImageDrawable(null)
        holder.shown[slot] = NO_PAGE
        holder.rough[slot] = false
        ReadProbes.current?.shown(image, NO_PAGE, exact = false)
    }

    private fun applyFailure(holder: PageHolder, slot: Int, failure: Failure) {
        val image = holder.images[slot]
        timing.done(image)
        image.detailSource = null
        val res = image.resources
        val name = failure.name ?: res.getString(R.string.page_number, failure.index + 1)
        image.setImageDrawable(ErrorPageDrawable(image.context, res.getString(R.string.error_load), name, PageFailureText.of(image.context, failure.error, share())))
        // In a column it shows whole within its page's height: with nothing to pan, swipes stay the list's.
        image.setFitMode(if (mode == Mode.CONTINUOUS) ZoomImageView.FitMode.SCREEN else fitOf(pageOf[image] ?: NO_PAGE))
        holder.shown[slot] = NO_PAGE
        holder.rough[slot] = false
        fillAround(holder)
        tellAnew(image)
        ReadProbes.current?.shown(image, pageOf[image] ?: NO_PAGE, exact = true)
    }

    /** Tells accessibility services that [image] is described anew ([PageAccess]). */
    private fun tellAnew(image: ZoomImageView) {
        if (image.context.getSystemService(AccessibilityManager::class.java)?.isEnabled != true) return
        @Suppress("DEPRECATION")
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        event.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION
        image.sendAccessibilityEventUnchecked(event)
    }

    // ------------------------------------------------------------------ decoding

    /**
     * Page [index] of [source]'s small preview: the one kept from an earlier read, else with
     * [quick], where pages are read in any order ([PageSource.cheapSizes]), a quick one
     * ([PageSource.loadPreview]); null when none comes cheap. Blocking.
     */
    private fun previewOf(source: PageSource, index: Int, quick: Boolean): Bitmap? =
        runCatching { source.keptPreview(index) ?: if (quick && source.cheapSizes) source.loadPreview(index) else null }.getOrNull()

    /** The cache's least size: a sixth of the heap limit. */
    private fun cacheBytes(): Int =
        (heapBytes / 6L).coerceIn(MIN_CACHE_BYTES.toLong(), Int.MAX_VALUE.toLong()).toInt()

    /**
     * Page [index] of [source], shown as [pageIndex]; null after recording why in [failures].
     * Throws [CancellationException] when [canceled] stops the decode first.
     */
    private fun decode(
        source: PageSource,
        index: Int,
        pageIndex: Int,
        target: Target,
        canceled: () -> Boolean
    ): Bitmap? = try {
        // Only drawn and sized: the page may stay on the GPU.
        Cancellation.during(canceled) { Decoders.forScreen { source.loadPage(index, target) } }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to load page $index", t)
        val name = runCatching { source.pageName(index) }.getOrNull()
        failures[pageIndex] = Failure(index, name, t, isPermanent(t), target)
        null
    }

    /** Out-of-memory and read errors may pass on a later try; a page that does not decode will not. */
    private fun isPermanent(t: Throwable): Boolean = when (t) {
        is DecodeException -> !t.transient
        is IOException, is OutOfMemoryError -> false
        else -> true
    }

    /**
     * Starts (or joins) the background decode for [key]; for a page [shown], the slot waiting
     * is counted before the decode starts. Main thread only.
     */
    private fun request(key: PageKey, shown: Boolean): Pending {
        // Joins a decode still running, or one whose bitmap landed after the caller missed it
        // in the cache; a failed or canceled decode runs again.
        pending[key]?.takeIf { it.deferred.isActive || (it.decoded && !it.deferred.isCancelled) }?.let {
            if (shown) it.waiters++
            return it
        }
        val pageIndex = key.page
        val chapter = strip.chapterOf(pageIndex)
        val seg = chapter.value
        // Keep the chapter open while its page is being decoded, even if the strip
        // rolls on past it in the meantime.
        seg.loads.incrementAndGet()
        val entry = Pending(key, CompletableDeferred())
        if (shown) entry.waiters++
        val standIn = entry.standIn
        val queued = Traces.queued { "page $pageIndex queued" }
        // Decoders are taken in the order pages are asked for; each decode then runs on the IO pool.
        val deferred = scope.async(decodeQueue) {
            gate.withPermit {
                withContext(AppDispatchers.io) {
                    entry.started = true
                    queued.end()
                    val job = coroutineContext.job
                    val bitmap = Traces.section({ "page $pageIndex ${key.target.width}x${key.target.height}" }) {
                        learning(key) {
                            Decoders.standingIn({ standIn.complete(frozen(it)) }, { entry.waiters > 0 }) {
                                // A page read ahead resamples on the later budget until it is shown.
                                Urgency.during({ entry.waiters > 0 }) {
                                    decode(seg.source, pageIndex - chapter.first, pageIndex, key.target) { job.isCancelled }
                                }
                            }
                        }?.let { frozen(it) }
                    }
                    if (bitmap != null && bitmap.width > 0) {
                        cache.put(key, bitmap)
                        aspects[pageIndex] = bitmap.height.toFloat() / bitmap.width.toFloat()
                        entry.decoded = true
                    }
                    bitmap
                }
            }
        }
        deferred.invokeOnCompletion {
            queued.end()
            standIn.complete(null)
            releaseLoad(seg)
        }
        entry.deferred = deferred
        pending[key] = entry
        deferred.invokeOnCompletion { error ->
            // Runs on the decoder thread, or inline here when the decode already ended: queued on
            // the main thread, after the bind asking for it has asked for the rest of its item.
            scope.launch(AppDispatchers.mainQueued) {
                if (pending[key] === entry) pending.remove(key)
                if (BuildConfig.TRACES && error != null) Log.d(AHEAD_TAG, "page $pageIndex decode stopped")
                if (error == null) {
                    // A page read ahead slides in with its surround.
                    cache.get(key)?.let { learnEdges(key, it) }
                    onLoaded?.invoke(pageIndex)
                    ReadProbes.current?.decoded(pageIndex)
                    // A page decoded afresh shows plain: it is processed again.
                    processed -= key
                    made -= key
                    skips -= key
                    ai?.forget(key)
                    keptAi?.forget(key)
                    readyTurns()
                }
                if (error == null && entry.waiters > 0) shownOnce = true
                if (preloadWaits && !released && pending.values.none { it.waiters > 0 && it.deferred.isActive } && !firstMeasuring()) {
                    preloadWaits = false
                    prefetchAfter(prefetchFrom)
                }
                // After reading ahead is asked for: the page read's models wait for the next screen's decode.
                if (error == null) wantAi()
            }
        }
        return entry
    }

    /** The item [prefetchAfter] last preloaded after, or -1. */
    private var prefetchFrom = -1

    /** True while reading ahead of [prefetchFrom] waits for the first pages shown to decode. */
    private var preloadWaits = false

    /** True once a page shown has decoded; from then on reading ahead runs beside the pages shown. */
    private var shownOnce = false

    /** True while auto-crop measures a page of item [prefetchFrom], the one reading ahead waits behind. */
    private fun firstMeasuring(): Boolean =
        prefetchFrom in 0 until itemCount && strip.parts(prefetchFrom).any { it != null && it.page in measuring }

    /** True while the cache holds the screen behind beside those shown and ahead ([fitCache]). */
    private var behindFits = false

    /** Bytes of the bitmap a column shows a page [width] x [height] by: a stand-in's where that is drawn in bands ([Target.banded]). */
    private fun bytesOf(width: Int, height: Int): Long {
        val pixels = width.toLong() * height
        return 4 * if (pixels > Target.BAND_ABOVE_PIXELS || height > Target.MAX_OUTPUT_SIDE) Target.BASE_PIXELS else pixels
    }

    /**
     * Sizes the cache in paged reading for the pages read at once ([cacheFor]), so reading
     * ahead and behind never evicts a page about to show; the screen behind is decoded only
     * where the cache can grow to hold it too ([behindFits]). In a column it grows to hold the
     * items laid out, that at [position], the pages read ahead of it and a spare, each as tall as known.
     */
    private fun fitCache(position: Int) {
        val size = itemSize()
        if (mode == Mode.CONTINUOUS) {
            val items = recycler?.let { list -> (0 until list.childCount).mapTo(HashSet()) { list.getChildAdapterPosition(list.getChildAt(it)) } } ?: HashSet()
            items += position..position + partsAhead(position).size
            val pages = items.filter { it in 0 until itemCount }.map { bytesOf(size[0], longStripHeight(strip.slots(it).first())) }
            val bytes = (pages.sum() + (pages.maxOrNull() ?: 0L)).coerceAtMost(heapBytes / MAX_CACHE_SHARE).coerceIn(cacheBytes().toLong(), Int.MAX_VALUE.toLong())
            if (bytes.toInt() != cache.maxSize()) cache.resize(bytes.toInt())
            return
        }
        val screen = size[0].toLong() * size[1] * 4
        val perScreen = if (twoPage) 2 else 1
        val base = cacheBytes().toLong()
        val cap = heapBytes / MAX_CACHE_SHARE
        val bytes = cacheFor(base, cap, screen, perScreen, preload, behind)
        if (bytes.toInt() != cache.maxSize()) cache.resize(bytes.toInt())
        behindFits = behind && cacheFor(0, Long.MAX_VALUE, screen, perScreen, preload, behind = true) <= bytes
    }

    /**
     * Decodes the [preload] parts on the items after [position] into the cache, then with
     * [behind] those of the item before it.
     */
    private fun prefetchAfter(position: Int) {
        prefetchFrom = position
        fitCache(position)
        for (part in partsAhead(position)) {
            val key = keyFor(part)
            if (key == null) {
                measureItem(part)
                continue
            }
            prefetch(key)
        }
        if (behindFits && position > 0) {
            for (part in strip.parts(position - 1)) {
                if (part == null) continue
                // A page not measured yet waits for a turn back: measuring decodes too.
                keyFor(part)?.let { prefetch(it) }
            }
        }
    }

    /** The [preload] parts on the items after [position], in reading order. */
    private fun partsAhead(position: Int): List<PageLayout.Part> {
        val parts = ArrayList<PageLayout.Part>()
        val ahead = if (mode == Mode.CONTINUOUS) minOf(preload, MAX_STRIP_PRELOAD) else preload
        var item = position + 1
        while (parts.size < ahead && item < itemCount) {
            for (part in strip.parts(item)) if (part != null && parts.size < ahead) parts += part
            item++
        }
        return parts
    }

    /** True while a page read ahead of [position] is being measured or decoded. */
    private fun decodingAhead(position: Int): Boolean = partsAhead(position).any(::decoding)

    /** True while the item after [position], the next screen, has a page being measured or decoded. */
    private fun decodingNext(position: Int): Boolean =
        position + 1 < itemCount && strip.parts(position + 1).any { it != null && it.page < end && decoding(it) }

    /** True while [part] is being measured for its crop or decoded. */
    private fun decoding(part: PageLayout.Part): Boolean =
        part.page in measuring || keyFor(part)?.let { pending[it]?.deferred?.isActive } == true

    /** Decodes [key] into the cache unless it is there, on its way, or known to fail. */
    private fun prefetch(key: PageKey) {
        if (cache.get(key) != null || pending[key] != null || permanentFailure(key) != null) return
        request(key, shown = false).prefetch = true
    }

    // ------------------------------------------------------------------ image processing

    /**
     * What processing a page needs that only the main thread may read: its chapter's source, its
     * index there, its plain page's size, and the memory its processed detail may take: its
     * item's share of [detailBudget], as a plain detail's ([SlotDetail.loader]).
     */
    private class AiPage(val source: PageSource, val index: Int, val width: Int, val height: Int, val detailBytes: Long)

    /** The reader's pace of turns, which AI work keeps ahead of ([AiLead]). */
    private val pace = TurnPace()

    /** Asks for AI work again once the reader has stayed on a page past its pace or a hold ([AiHold]). */
    private val rethinkAi = Runnable { wantAi() }

    private val aiPages = ConcurrentHashMap<PageKey, AiPage>()

    /** The AI work queue, made once a page of a book with an AI chain shows. */
    private var ai: AiQueue<PageKey>? = null

    /** Hears when models start or stop working on this adapter's pages, not on pages read back from disk ([AiQueue.working]). Main thread. */
    var onAiBusy: ((Boolean) -> Unit)? = null

    private fun queueOf(e: PageEnhancer): AiQueue<PageKey> = ai ?: AiQueue<PageKey>(scope, e.worker, { key, canceled, models ->
        val p = aiPages[key] ?: return@AiQueue AiOutcome.Skipped(Fallback.UNNEEDED)
        e.enhance(
            p.source, p.index, key.target, p.width, p.height, held = { motion.moving }, models = models,
            making = { bytes -> scope.launch { makeRoom(key, bytes) } }, detailBytes = p.detailBytes, remake = key in remakes, canceled = canceled
        )
    }, ::enhanced, busy = { onAiBusy?.invoke(it) }, skipped = { key, why ->
        skips[key] = why
        // A skipped remake no longer goes first: the page read ahead it stopped runs again.
        if (key in remakes) wantAi()
    }, later = {
        // Put off for battery saver or a download, not for the chain's speed: the item read tells nothing.
        if (e.heldBack()) sample?.excluded = true
    }).also {
        ai = it
        if (aiPaused) it.pause()
    }

    /** Reads pages kept on disk back, apart from [ai]: they wait for no model opening and no other page's tiles. Made with the first such page. */
    private var keptAi: AiQueue<PageKey>? = null

    private fun keptOf(e: PageEnhancer): AiQueue<PageKey> = keptAi ?: AiQueue<PageKey>(scope, e.keptWorker, { key, canceled, _ ->
        aiPages[key]?.let { e.readKept(it.source, it.index, key.target, it.width, it.height, it.detailBytes, canceled) }
            ?: AiOutcome.Skipped(Fallback.UNNEEDED)
    }, ::enhanced, skipped = { _, _ ->
        // Not kept after all, or it does not read: the models make it.
        wantAi()
    }).also {
        keptAi = it
        if (aiPaused) it.pause()
    }

    /** Counts [wantAi]'s calls: one made within another has the last word. */
    private var aiAsks = 0

    /** A page whose output is being made: its processed detail will take about [bytes]. */
    private class Making(val key: PageKey, val bytes: Long)

    /** The page whose output was last said to be made; under way still only as [detailComing] says. Main thread only. */
    private var making: Making? = null

    /** The processed detail being made ([DetailStore.coming]): that of the page models work on, while it is wanted. */
    private fun detailComing(): DetailStore.Coming<PageKey>? =
        making?.takeIf { it.key == ai?.modeled && aiPages.containsKey(it.key) }?.let { DetailStore.Coming(detailKey(it.key), it.bytes) }

    /** As [key]'s output is being made: lets go of the processed details its own, of about [bytes], will take the place of, here and at each turn until it is done. */
    private fun makeRoom(key: PageKey, bytes: Long) {
        if (released) return
        making = Making(key, bytes)
        details.trim()
        madeFrom.keys.retainAll { details.made(it) }
    }

    /** The reader's touches and scrolling, which AI work waits out between tiles, a whole book's too ([AiTurns]). */
    private val motion = ReaderMotion()
    private val moving: () -> Boolean = motion.let { m -> { m.moving } }

    init {
        AiTurns.shared.watch(moving)
    }

    /** Follows the reader's touches, so AI work waits while it is touched; call with every touch event its window gets. */
    fun touched(action: Int) = motion.touched(action)

    private val aiScroll = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            motion.scrolled(newState)
            if (newState == RecyclerView.SCROLL_STATE_IDLE) readyTurns()
        }
    }

    // ------------------------------------------------------------------ readying turns

    /** Hands a page's bitmap to the GPU before it is drawn ([readyTurns]); tests swap it. */
    internal var upload: (Bitmap) -> Unit = Bitmap::prepareToDraw

    /** True while [readyTurns] is queued. */
    private var readying = false

    /**
     * Readies a turn from the item read, either way, once the list rests: the GPU takes the
     * pages of the items beside it, which the turn's frame would otherwise wait for, and views
     * are made for the first turns. A page the GPU still holds costs nothing.
     */
    private fun readyTurns() {
        if (mode != Mode.PAGED || readying || released) return
        readying = true
        mainHandler.post {
            readying = false
            // A list still scrolling asks again as it stops, a reader out of sight as it returns.
            if (!released && !aiPaused && recycler?.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                uploadBeside()
                makeSpare()
            }
        }
    }

    /** Spare views made so far ([makeSpare]). */
    private var spares = 0

    /**
     * Makes one view ahead for the list's pool, [SPARE_VIEWS] in all: as many as the first turns
     * would make, before the list has views to use again.
     */
    private fun makeSpare() {
        val list = recycler ?: return
        val next = readingAt + 1
        if (spares >= SPARE_VIEWS || readingAt < 0 || next >= itemCount) return
        spares++
        list.recycledViewPool.putRecycledView(createViewHolder(list, getItemViewType(next)))
    }

    /** [upload]s the cached pages of the item after the one read, then of the one before. */
    private fun uploadBeside() {
        if (readingAt < 0) return
        for (item in intArrayOf(readingAt + 1, readingAt - 1)) {
            if (item !in 0 until itemCount) continue
            for (part in strip.parts(item)) {
                val bitmap = part?.takeIf { it.page < end }?.let(::keyFor)?.let(cache::get) ?: continue
                if (!bitmap.isRecycled && !BitmapUtils.isHardware(bitmap)) Traces.section({ "page ${part.page} to GPU" }) { upload(bitmap) }
            }
        }
    }

    /** True while the reader is out of sight ([pauseAi]). */
    private var aiPaused = false

    /** Stops AI work, the page under way dropped, while the reader is out of sight. */
    fun pauseAi() {
        aiPaused = true
        sample?.excluded = true
        ai?.pause()
        keptAi?.pause()
        if (BuildConfig.TRACES) Log.d(AHEAD_TAG, "paused")
    }

    /** Goes on with AI work from [pauseAi], from the page read. */
    fun resumeAi() {
        aiPaused = false
        ai?.resume()
        keptAi?.resume()
        readyTurns()
        if (BuildConfig.TRACES) Log.d(AHEAD_TAG, "resumed")
    }

    /** The item read now, whose pages go through AI first; [NO_PAGE] before [reading] says. */
    private var readingAt = NO_PAGE

    /** Pages whose cached bitmap is the processed one. Main thread only. */
    private val processed = HashSet<PageKey>()

    /** A processed detail's page as its models were given it: [key] and [page]. */
    private class Made(val key: PageKey, val page: AiPage)

    /** Where each processed detail held came from, by [detailKey], judged by [aiReplanned]. Main thread only. */
    private val madeFrom = HashMap<PageKey, Made>()

    /** Pages shown processed whose bitmap a model made, not read back from disk, and when each arrived ([SystemClock.uptimeMillis]). Main thread only. */
    private val made = HashMap<PageKey, Long>()

    /** Why AI skipped each page it skipped ([AiOutcome.Skipped]). Main thread only. */
    private val skips = HashMap<PageKey, Fallback>()

    /** Hears each item read that tells whether AI keeps up with the reader ([AiSample]): its chain ([PageEnhancer.chainKey]) and whether it finished. */
    var onAiSample: ((chain: String, finished: Boolean) -> Unit)? = null

    /** Hears the chain ([PageEnhancer.chainKey]) of each item read whose book runs one, sample or not. */
    var onAiChain: ((chain: String) -> Unit)? = null

    /** The item read as a sample of whether AI keeps up, while it may be one: item [sampleItem], whose first page is [sampleFirst]. */
    private var sample: AiSample? = null
    private var sampleItem = NO_PAGE
    private var sampleFirst = NO_PAGE

    /** The first pages of the items that made a sample: an item read again tells nothing new. */
    private val sampled = HashSet<Int>()

    /** Processes item [position]'s pages, then the next item's, as each shows plain ([enhancer]). Call as the reader moves. */
    fun reading(position: Int) {
        if (readingAt == position) return
        endSample()
        readingAt = position
        pace.turned(position)
        enhancer?.let { e ->
            strip.parts(position).firstOrNull { it != null && it.page < end }?.let { p ->
                val chapter = strip.chapterOf(p.page)
                e.reading(chapter.value.source, p.page - chapter.first)
            }
        }
        startSample(position)
        wantAi()
        readyTurns()
    }

    /** The first page of item [item]; null for none. */
    private fun firstPageOf(item: Int): Int? =
        if (item < 0 || item >= itemCount) null else strip.parts(item).firstOrNull { it != null && it.page < end }?.page

    /**
     * Tells [onAiChain] the chain of item [item], read from now, and takes the item as a sample of
     * whether AI keeps up ([onAiSample]), unless it made one before or its book runs no chain.
     */
    private fun startSample(item: Int) {
        val e = enhancer ?: return
        val first = firstPageOf(item) ?: return
        val chain = e.chainKey(strip.chapterOf(first).value.source) ?: return
        onAiChain?.invoke(chain)
        if (onAiSample == null || first in sampled) return
        sample = AiSample(chain, SystemClock.uptimeMillis(), pace.follows).also { it.excluded = aiPaused }
        sampleItem = item
        sampleFirst = first
    }

    /** Judges the item [sample] is of as the reader leaves it ([AiSample.end]) and tells [onAiSample]. */
    private fun endSample() {
        val s = sample ?: return
        sample = null
        val e = enhancer ?: return
        // The strip trimmed meanwhile: its items moved.
        if (firstPageOf(sampleItem) != sampleFirst) return
        // Still put off for battery saver or a download, as when the queue waits out a back-off begun before the item.
        if (aiPaused || e.heldBack()) s.excluded = true
        val shownAt = runsShownAt(e, sampleItem) ?: return
        val finished = s.end(SystemClock.uptimeMillis(), shownAt) ?: return
        sampled += sampleFirst
        onAiSample?.invoke(s.chain, finished)
    }

    /**
     * For each page of item [item] that needed a model run, when its processed version showed (null:
     * not yet); null while a page of it is not decoded. Needing none: a page its chain does not
     * process, read back from disk, kept on disk, skipped (but for its time), or no model runs at its size.
     */
    private fun runsShownAt(e: PageEnhancer, item: Int): List<Long?>? {
        val shown = ArrayList<Long?>()
        for (part in strip.parts(item)) {
            if (part == null || part.page >= end) continue
            val chapter = strip.chapterOf(part.page)
            val source = chapter.value.source
            if (!e.enhances(source)) continue
            val key = keyFor(part) ?: return null
            val at = made[key]
            if (at != null) {
                shown += at
                continue
            }
            if (key in processed) continue
            val bitmap = bitmapOf(key) ?: return null
            // A stand-in for a page drawn in bands is never processed.
            if (key.target.bandsAt(bitmap.width.toDouble(), bitmap.height.toDouble())) continue
            when (skips[key]) {
                null -> if (e.runs(source, key.page - chapter.first, key.target, bitmap.width, bitmap.height) == false) continue
                Fallback.TIMEOUT -> Unit
                else -> continue
            }
            shown += null
        }
        return shown
    }

    /**
     * Shows every page plain again and processes it anew: after a book's AI chain changed.
     * Each image keeps its bitmap until the new one arrives.
     */
    fun aiChanged() {
        if (enhancer == null || released) return
        processed.forEach(::forgetBitmap)
        processed.clear()
        made.clear()
        skips.clear()
        // Items read before go through the new chain: read again, they are samples of it.
        sample?.excluded = true
        sampled.clear()
        remakes.clear()
        stopReadBacks()
        details.dropMade()
        madeFrom.clear()
        ai?.reset()
        keptAi?.reset()
        notifyItemRangeChanged(0, itemCount, RESIZE)
        // Pages cached plain go through the new chain at once; those that were processed once decoded again.
        wantAi()
    }

    /**
     * Processes anew only the pages [replanned] picks, given each page's source, index, target
     * and size as shown: those shown processed show plain again and let go of their processed
     * details, those done, skipped or under way are worked on again; the rest, the page under
     * way included, are left as they are, processed details too. A processed detail is also let
     * go of when [replanned] picks its page at the target and size its models were given
     * ([madeFrom]), cached or not, or when those are not known.
     * After the shape of a book's pages changed.
     */
    fun aiReplanned(replanned: (source: PageSource, index: Int, target: Target, width: Int, height: Int) -> Boolean) {
        if (enhancer == null || released) return
        fun picked(key: PageKey): Boolean {
            if (key != keyFor(key.part)) return false
            val bitmap = bitmapOf(key) ?: return false
            val chapter = strip.chapterOf(key.page)
            // A page of a chapter trimmed from the strip is none of the chapters left.
            if (key.page < chapter.first) return false
            // Judged at the size AI was given it, else at the size cached.
            val page = aiPages[key]
            return replanned(chapter.value.source, key.page - chapter.first, key.target, page?.width ?: bitmap.width, page?.height ?: bitmap.height)
        }
        val dropped = processed.filter(::picked)
        // Asked while the processed bitmaps are still cached, as their pages were judged by their size.
        ai?.again(::picked)
        keptAi?.again(::picked)
        skips.keys.removeAll(::picked)
        dropped.forEach(::forgetBitmap)
        processed -= dropped.toSet()
        made -= dropped.toSet()
        if (dropped.isNotEmpty()) sample?.excluded = true
        // Their processed details came from the models read before, as did those made from a page now
        // read otherwise: a page read back from disk brings none to replace them. The others stay.
        val stale = details.keys.filter { k ->
            details.made(k) && madeFrom[k]?.let { replanned(it.page.source, it.page.index, it.key.target, it.page.width, it.page.height) } != false
        }
        details.dropMade(dropped.map(::detailKey) + stale)
        // A detail on its way from disk may be one of those.
        stopReadBacks()
        if (dropped.isNotEmpty()) notifyItemRangeChanged(0, itemCount, RESIZE)
        wantAi()
    }

    /** Ends a wait for AI ([AiOutcome.Later]): a model downloaded, battery saver turned off. */
    fun aiWake() {
        ai?.wake()
    }

    /**
     * Asks for AI work on the pages of the item [reading] and the next one that show plain in
     * the cache; none until every page of the item read is there (or failed), so the page
     * read goes first and AI work never competes with its decode. While the reader turns
     * faster than a page is processed ([AiLead]), the work starts at the first item it reaches
     * once a page is done instead; of the items before, only pages kept on disk are read back
     * (at once), and the page under way goes on. While the reader flips through pages nothing new
     * is worked on until the item read has stayed up a while ([AiHold]) but pages kept on disk of
     * it and the next item, and the page under way while the reader has not passed it.
     * Otherwise the item read's pages wait while the next screen decodes ([aiRead]), and pages
     * past it while the pages read ahead decode ([aiAhead]). Of the pages asked for, those kept
     * on disk go to [keptAi] ([readsKept]), the others to the models' queue.
     * A page zoomed on screen keeps its remake asked for while another item is read, to run once
     * it is read again; in a column, where it stays in view beside the item read, also once
     * nothing else is left to do.
     */
    private fun wantAi() {
        val e = enhancer ?: return
        if (released || readingAt < 0) return
        val asks = ++aiAsks
        mainHandler.removeCallbacks(rethinkAi)
        val read = aiCandidates(e, readingAt)
        val keys = ArrayList<PageKey>()
        if (read != null) {
            val pageMs = readSource()?.let { e.pageMs(it) } ?: 0L
            val hold = AiHold.of(pageMs, pace.gapsMs, pace.dwellMs)
            val lead = AiLead.of(pageMs, pace.paceMs, pace.dwellMs)
            if (hold > 0) {
                for (key in read + aiCandidates(e, readingAt + 1).orEmpty()) {
                    if (readsBack(e, key)) keys += key
                }
                // The skip-ahead starts work at most AiLead.MAX + 1 items past the item before this one.
                val ahead = (readingAt..readingAt + AiLead.MAX).flatMap { aiCandidates(e, it).orEmpty() }
                ai?.current?.let { if (it in ahead && it !in keys) keys += it }
                mainHandler.postDelayed(rethinkAi, hold)
            } else if (lead == 0) {
                val first = aiRead(e, read)
                keys += first
                // Nothing past the item read while a page of it waits: a decode can end between the two
                // checks, and a next spread can reach past the read-ahead.
                keys += aiAhead(e, readingAt + 1..readingAt + 1, wait = first.size < read.size)
            } else {
                val passed = read + (readingAt + 1 until readingAt + lead).flatMap { aiCandidates(e, it).orEmpty() }
                for (key in passed) {
                    if (readsBack(e, key)) keys += key
                }
                keys += aiAhead(e, readingAt + lead..readingAt + lead + 1)
                // The page under way is not wasted while the reader may still see it.
                ai?.current?.let { if (it in passed && it !in keys) keys += it }
                pace.paceMs?.let { mainHandler.postDelayed(rethinkAi, (it - pace.dwellMs).coerceAtLeast(0) + RETHINK_MS) }
            }
        }
        // A zoomed page's processed detail made again goes first; the page read ahead under way stops for it, to run again after.
        // A remake skipped waits like any skipped page (AiQueue.tried), the zoom keeping what it shows.
        // None for a page whose decode's end is not handled yet: that end has it processed again.
        if (read != null && remakes.isNotEmpty()) {
            val urgent = (read + aiCandidates(e, readingAt + 1).orEmpty()).filter { it in remakes && it !in pending && ai?.tried(it) != true }
            if (urgent.isNotEmpty()) {
                keys.removeAll(urgent.toSet())
                ai?.current?.let { if (it !in urgent && strip.positionOf(it.part) != readingAt) keys.remove(it) }
                keys.addAll(0, urgent)
            }
        }
        // As above, none whose page is being decoded anew: it is processed again first.
        val beside = remakes.filter { it !in keys && it !in pending && zoomedOnScreen(it) }
        if (mode == Mode.CONTINUOUS && read != null && beside.isNotEmpty() &&
            (keys + read + aiCandidates(e, readingAt + 1).orEmpty()).all { ai?.tried(it) == true }
        ) {
            keys += beside.flatMap { aiCandidates(e, strip.positionOf(it.part)).orEmpty() }.filter { it in beside }.distinct()
        }
        // Before want: a page done at once is delivered within it, and the wantAi it calls keeps its own pages.
        val wanted = keys.toSet()
        aiPages.keys.retainAll(wanted)
        // One skipped is let go of, so its next zoom tries it again.
        remakes.retainAll(wanted + beside.filter { ai?.tried(it) != true })
        // The processed details of pages now far from the item read are let go of.
        details.trim()
        madeFrom.keys.retainAll { details.made(it) }
        val back = keys.filter { readsKept(e, it) }
        // Until the item read's kept pages show, or turn out not to read, the models start on none past it.
        val readBack = back.any { it in read.orEmpty() }
        val make = keys.filter { it !in back && (!readBack || it in read.orEmpty() || it == ai?.current) }
        if (back.isNotEmpty() || keptAi != null) keptOf(e).want(back)
        // A page read back within want has asked again, for what is left now.
        if (asks != aiAsks) return
        if (make.isNotEmpty() || ai != null) queueOf(e).want(make)
        if (BuildConfig.TRACES) traceAhead(e, keys)
    }

    /** What [traceAhead] logged last. */
    private var aheadLogged: String? = null

    /**
     * Logs (debug and bench builds) why the next screen is or is not worked on, when that
     * changes: the pages wanted, the next screen's pages cached or not, the read-ahead
     * decodes and auto-crop measures it waits on, and the queue's state.
     */
    private fun traceAhead(e: PageEnhancer, keys: List<PageKey>) {
        // Read without touching the cache's order.
        val cached = cache.snapshot().keys
        val next = strip.parts(readingAt + 1).filterNotNull().filter { it.page < end }.map { part ->
            val key = keyFor(part)
            val state = when {
                key == null -> "unkeyed"
                key in processed -> "processed"
                key == keptAi?.current -> "reading back"
                key in cached -> "cached"
                pending[key] != null -> "decoding"
                else -> "absent"
            }
            "${part.page}:$state"
        }
        val ahead = partsAhead(readingAt).filter(::decoding).map { it.page }
        val held = AiHold.of(readSource()?.let { e.pageMs(it) } ?: 0L, pace.gapsMs, pace.dwellMs) > 0
        val queue = ai?.describe(keys) { it.page } ?: "no queue"
        val line = "read $readingAt wants ${keys.map { it.page }} next $next ahead decoding $ahead measuring ${measuring.sorted()} " +
            "paused=$aiPaused held=$held $queue"
        if (line == aheadLogged) return
        aheadLogged = line
        Log.d(AHEAD_TAG, line)
    }

    /**
     * The pages [read] of the item read to process: those kept on disk at once, the others once
     * the next screen has decoded ([decodingNext]), so its decode goes before the item read's
     * models; the page under way goes on. A page of [read] cached but whose decode's end is not
     * handled yet waits too: that end asks for reading ahead, then for AI work again.
     */
    private fun aiRead(e: PageEnhancer, read: List<PageKey>): List<PageKey> {
        if (read.none { it in pending } && !decodingNext(readingAt)) return read
        return read.filter { it == ai?.current || readsBack(e, it) }
    }

    /**
     * True when [key]'s page, noted in [aiPages], is kept on disk and may be read back now: not
     * while a decode of it has ended but is not handled yet, as handling it has the page read back
     * again, nor once it was tried in vain.
     */
    private fun readsBack(e: PageEnhancer, key: PageKey): Boolean =
        key !in pending && keptAi?.tried(key) != true && aiPages[key]?.let { e.stored(it.source, it.index, key.target, it.width, it.height) } == true

    /**
     * True when [key]'s page goes to [keptAi] rather than to the models: it reads back
     * ([readsBack]), or is being read; not one models work on by now, nor one they make again for a zoom.
     */
    private fun readsKept(e: PageEnhancer, key: PageKey): Boolean =
        key !in remakes && key != ai?.modeled && (key == keptAi?.current || readsBack(e, key))

    /**
     * The pages of [items], past the item read, to process: none with [wait] or while a page read
     * ahead of it decodes ([decodingAhead]), as decoding ahead goes before AI work ahead; the pages
     * under way go on. None either while a decode of theirs has ended but is not handled yet, as
     * in [aiRead]: handling it has the page processed again.
     */
    private fun aiAhead(e: PageEnhancer, items: IntRange, wait: Boolean = false): List<PageKey> {
        val keys = items.flatMap { aiCandidates(e, it).orEmpty() }
        if (!wait && keys.none { it in pending } && !decodingAhead(readingAt)) return keys
        return keys.filter { it == ai?.current || it == keptAi?.current }
    }

    /** The source of the item read. */
    private fun readSource(): PageSource? =
        strip.parts(readingAt).firstOrNull { it != null && it.page < end }?.let { strip.chapterOf(it.page).value.source }

    /**
     * The pages of item [item] that show plain in the cache and may be processed, noted in
     * [aiPages]; null while one of the item read is not there yet (nor failed).
     */
    private fun aiCandidates(e: PageEnhancer, item: Int): List<PageKey>? {
        if (item < 0 || item >= itemCount) return emptyList()
        val keys = ArrayList<PageKey>()
        for (part in strip.parts(item)) {
            if (part == null || part.page >= end) continue
            val chapter = strip.chapterOf(part.page)
            val source = chapter.value.source
            if (!e.enhances(source)) continue
            val key = keyFor(part)
            // A page shown processed already needs nothing, but its processed detail when a zoom wants it.
            if (key != null && key in processed && key !in remakes) continue
            val bitmap = key?.let(::bitmapOf)
            if (key == null || bitmap == null) {
                if (item == readingAt && (key == null || permanentFailure(key) == null)) return null
                continue
            }
            // A stand-in for a page drawn in bands is never processed.
            if (key.target.bandsAt(bitmap.width.toDouble(), bitmap.height.toDouble())) continue
            aiPages.putIfAbsent(key, AiPage(source, key.page - chapter.first, bitmap.width, bitmap.height, detailShare(item)))
            keys += key
        }
        return keys
    }

    /** The memory a processed detail of a page of item [item] may take: the item's share of [detailBudget]. */
    private fun detailShare(item: Int): Long = detailBudget / strip.parts(item).count { it != null && it.page < end }.coerceAtLeast(1)

    /** What AI work is given for [key]'s page ([aiCandidates]), from its bitmap cached when not noted; null when it is not cached. */
    private fun aiPageOf(key: PageKey): AiPage? {
        aiPages[key]?.let { return it }
        val bitmap = bitmapOf(key) ?: return null
        val chapter = strip.chapterOf(key.page)
        if (key.page < chapter.first) return null
        return AiPage(chapter.value.source, key.page - chapter.first, bitmap.width, bitmap.height, detailShare(strip.positionOf(key.part)))
    }

    /**
     * Shows [done]'s page in place of [key]'s plain one, in the cache and wherever it shows at
     * that size; its processed detail serves zooms from now on, kept while near ([detailRank]).
     */
    private fun enhanced(key: PageKey, done: AiOutcome.Done, page: AiPage? = aiPages[key]) {
        if (released || key != keyFor(key.part)) {
            done.detail?.release()
            return
        }
        val bitmap = frozen(done.bitmap)
        cache.put(key, bitmap)
        // A page shown processed before (made again for a zoom) keeps how and when it first showed.
        if (key !in processed) {
            if (done.stored) made -= key else made[key] = SystemClock.uptimeMillis()
        }
        processed += key
        remakes -= key
        done.detail?.let {
            val detailKey = detailKey(key)
            details.offer(detailKey, it)
            if (page != null) madeFrom[detailKey] = Made(key, page) else madeFrom -= detailKey
        }
        ReadProbes.current?.enhanced(key.page, done.ms, done.stored)
        recycler?.let { list ->
            for (i in 0 until list.childCount) {
                val holder = list.getChildViewHolder(list.getChildAt(i)) as? PageHolder ?: continue
                for (slot in holder.images.indices) {
                    if (holder.shown[slot] != key.code || (holder.images[slot].detailSource as? SlotDetail)?.key != key) continue
                    showBitmap(holder, slot, key, bitmap)
                }
            }
        }
        readyTurns()
        // Where to go on depends on how long the reader has stayed since.
        wantAi()
    }

    // ------------------------------------------------------------------ continuous

    /** Learns each page's real aspect ratio once its bitmap arrives, for a continuous column. */
    private fun updateLongStripAspect(holder: PageHolder, pageIndex: Int, bitmap: Bitmap) {
        if (mode != Mode.CONTINUOUS || bitmap.width <= 0) return
        if (pageIndex == 0) learnedAspect = bitmap.height.toFloat() / bitmap.width.toFloat()
        val height = longStripHeight(pageIndex)
        if (sentTo == null) keepEnd(holder, height)
        if (applyHeight(holder.container, height)) keepSent()
    }

    /**
     * Before [holder]'s item takes [height]: one scrolled up to ([PageHolder.fromAbove]) keeps its end where
     * it is, so the pages below it, being read, stay put; filling the list, it keeps its top, or once too short
     * to fill it from there, ends at the list's end. One reached from the page before keeps its top, so none of it is skipped.
     */
    private fun keepEnd(holder: PageHolder, height: Int) {
        val list = recycler ?: return
        val item = holder.itemView
        val position = holder.bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION || !item.isAttachedToWindow || item.height == height) return
        if (!holder.fromAbove || item.top >= 0 || item.bottom <= 0) return
        if (item.bottom >= list.height && item.top + height >= list.height) return
        (list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, item.bottom.coerceAtMost(list.height) - height)
    }

    /** Gives [container] [height]; true when it had another. */
    private fun applyHeight(container: View, height: Int): Boolean {
        val lp = container.layoutParams ?: RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)
        if (lp.height == height) return false
        lp.height = height
        container.layoutParams = lp
        return true
    }

    private fun longStripHeight(page: Int): Int {
        val width = itemSize()[0]
        return PageTargets.stripHeight(width, aspects[page] ?: learnedAspect, spacingPx)
    }

    private fun learnAspect() {
        val seg = strip.chapters.firstOrNull()?.value ?: return
        // Reading the page size touches the archive, so hold the chapter open
        // while the query is in flight.
        seg.loads.incrementAndGet()
        scope.launch {
            val size = withContext(AppDispatchers.io) {
                runCatching { seg.source.pageSize(0) }.getOrNull()
            }
            releaseLoad(seg)
            if (size != null && size[0] > 0) {
                learnedAspect = size[1].toFloat() / size[0].toFloat()
                aspects.putIfAbsent(0, learnedAspect)
                // On their own holders, which starts decodes under way over, only where a zoom is to stay.
                notifyItemRangeChanged(0, itemCount, if (zoomed()) RESIZE else null)
                keepSent()
            }
        }
    }

    /**
     * Stops all work. With [closeSources] false the chapters stay open for the
     * adapter that replaces this one, as when a layout change rebuilds it.
     */
    fun release(closeSources: Boolean = true) {
        released = true
        AiTurns.shared.unwatch(moving)
        mainHandler.removeCallbacks(rethinkAi)
        ai?.release()
        keptAi?.release()
        sample = null
        aiPages.clear()
        madeFrom.clear()
        details.clear()
        scope.cancel()
        pending.clear()
        cache.evictAll()
        outgrown.clear()
        failures.clear()
        val chapters = strip.clear()
        // Every chapter's handle is released here rather than earlier, so a decode
        // still in flight cannot meet a closed archive.
        if (closeSources) chapters.forEach { retire(it) }
    }

    companion object {
        private const val TAG = "PageAdapter"

        /** The log tag of [traceAhead]'s lines. */
        private const val AHEAD_TAG = "AiAhead"
        private const val NO_PAGE = PageLayout.NONE

        /** Margin past the reader's pace before AI work is asked for again ([rethinkAi]). */
        private const val RETHINK_MS = 50L

        /** Item view types: one page, a two-slot row, or two pages shown as one picture. */
        private const val SINGLE = 0
        private const val ROW = 1
        private const val JOINED = 2
        private const val MAX_DECODE_THREADS = 8

        /** Views made ahead ([makeSpare]): the next page's, and one for each of the two pages passed a list keeps bound. */
        private const val SPARE_VIEWS = 3

        /** Pages decoded at once by an adapter made from now on. */
        @Volatile
        var decodeThreads: Int = 2

        /** False turns off the screen behind for readers opened from now on (bench A/Bs). */
        @Volatile
        var screenBehind: Boolean = true
        private const val MIN_CACHE_BYTES = 24 * 1024 * 1024

        /** The page cache grows to at most this share of the heap limit: half ([fitCache]). */
        private const val MAX_CACHE_SHARE = 2L

        /**
         * Cache bytes holding the pages read at once, [perScreen] pages to a screen of
         * [screenBytes]: a screen shown, [preload] pages ahead, with [behind] a screen behind,
         * and one page spare (a page at another size, a stand-in); never under [base], nor over
         * [cap] unless [base] is.
         */
        internal fun cacheFor(base: Long, cap: Long, screenBytes: Long, perScreen: Int, preload: Int, behind: Boolean): Long {
            val per = perScreen.coerceAtLeast(1)
            val pages = per + preload.coerceAtLeast(0) + (if (behind) per else 0) + 1
            val need = pages * (screenBytes / per)
            return need.coerceAtMost(cap).coerceAtLeast(base).coerceAtMost(Int.MAX_VALUE.toLong())
        }

        private const val MAX_STRIP_PRELOAD = 2

        /** How long [PageAdapter.home] holds after the screen turns back, should no layout at it follow. */
        private const val HOME_WAIT_MS = 1_500L

        /** How long to wait after each look for a page's stored preview before the next ([edgesOf]). */
        private val EDGE_WAITS_MS = longArrayOf(50, 200, 600)

        /** Share of a screen a tall page scrolls by at a time ([scrollTall]). */
        const val TALL_STEP = 0.9f

        /** Rebinds an item on its own holder, which keeps its bitmaps meanwhile. */
        private val RESIZE = Any()
        private val WHOLE_PAGE = Region(0.0, 0.0, 1.0, 1.0)

        /**
         * Pixels a decode that only measures a page's crop works on, sampled down by a power
         * of two: about half the size each way for most pages.
         */
        private const val MEASURE_PIXELS = 4_000_000L

        /** Pages drawn in bands whose detail a column may keep at once: one ending, the next starting. */
        private const val BANDED_SHARES = 2

        /** A decode that only measures a page's crop. */
        private val MEASURE = Target(16, 16, autoCrop = true, capPixels = MEASURE_PIXELS)

        /** True when a whole page's preview can show as [target] shows the page: not while auto-crop is still to find its box. */
        internal fun previewShows(target: Target): Boolean = !target.autoCrop || target.box != null

        /** [preview], a whole page made small, cut to what [target] shows of it ([Target.area]): its box, then its half. */
        internal fun previewPart(preview: Bitmap, target: Target): Bitmap {
            if (target.box == null && target.half == Half.WHOLE) return preview
            val a = target.area(preview.width, preview.height)
            return Bitmap.createBitmap(preview, a[0], a[1], a[2] - a[0], a[3] - a[1])
        }

        /** [part] as one number: its page and half. */
        internal fun codeOf(part: PageLayout.Part): Int = part.page * 3 + part.half.ordinal

        /**
         * [bitmap] as an immutable bitmap, copied if it is mutable (which it then recycles):
         * the GPU keeps an immutable bitmap's texture between frames, where a mutable one
         * drawn through a [PageShader] is uploaded again for every frame. A sharpened one stays
         * so ([BitmapUtils.isSharpened]).
         */
        internal fun frozen(bitmap: Bitmap): Bitmap {
            if (!BitmapUtils.freezesShown() || !bitmap.isMutable) return bitmap
            val copy = Traces.section("freeze copy") { bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false) } ?: return bitmap
            BitmapUtils.copied(bitmap, copy)
            bitmap.recycle()
            return copy
        }
    }
}
